package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"os"
	"os/exec"
	"strconv"
	"sync"
	"syscall"
	"time"

	"github.com/creack/pty"
	"github.com/pkg/sftp"
	"golang.org/x/crypto/ssh"
)

// serveSSH speaks SSH on stdin and stdout, so that tools such as VS Code can work in the container
// without a port that anyone could reach. Whoever can write to stdin has already been let in by the
// backend, so SSH asks for nothing, and the host key is a new one each time.
func serveSSH(workspace string, stdin io.ReadCloser, stdout io.WriteCloser) error {
	_, private, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	signer, err := ssh.NewSignerFromKey(private)
	if err != nil {
		return err
	}
	config := &ssh.ServerConfig{NoClientAuth: true}
	config.AddHostKey(signer)

	connection, channels, requests, err := ssh.NewServerConn(&stdioConn{stdin, stdout}, config)
	if err != nil {
		return err
	}
	defer connection.Close()
	go ssh.DiscardRequests(requests) // keepalives are answered; remote forwarding is refused

	var sessions sync.WaitGroup
	defer sessions.Wait()
	for incoming := range channels {
		switch incoming.ChannelType() {
		case "session":
			channel, requests, err := incoming.Accept()
			if err != nil {
				continue
			}
			sessions.Add(1)
			go func() {
				defer sessions.Done()
				serveSession(workspace, channel, requests)
			}()
		case "direct-tcpip": // port forwarding, which VS Code needs
			go forward(incoming)
		default:
			_ = incoming.Reject(ssh.UnknownChannelType, "not supported")
		}
	}
	return nil
}

func forward(incoming ssh.NewChannel) {
	var target struct {
		Host       string
		Port       uint32
		OriginHost string
		OriginPort uint32
	}
	if err := ssh.Unmarshal(incoming.ExtraData(), &target); err != nil {
		_ = incoming.Reject(ssh.ConnectionFailed, "invalid request")
		return
	}
	connection, err := net.DialTimeout("tcp", net.JoinHostPort(target.Host, strconv.Itoa(int(target.Port))), 10*time.Second)
	if err != nil {
		_ = incoming.Reject(ssh.ConnectionFailed, err.Error())
		return
	}
	channel, requests, err := incoming.Accept()
	if err != nil {
		_ = connection.Close()
		return
	}
	go ssh.DiscardRequests(requests)
	go func() {
		_, _ = io.Copy(connection, channel)
		_ = connection.(*net.TCPConn).CloseWrite()
	}()
	_, _ = io.Copy(channel, connection)
	_ = channel.Close()
	_ = connection.Close()
}

type session struct {
	workspace string
	channel   ssh.Channel
	env       []string
	size      pty.Winsize
	wantsPty  bool
	term      string

	started bool
	file    *os.File
	group   int
}

func serveSession(workspace string, channel ssh.Channel, requests <-chan *ssh.Request) {
	s := &session{workspace: workspace, channel: channel, env: userEnvironment()}
	var done sync.WaitGroup
	for request := range requests {
		ok := s.handle(request, &done)
		if request.WantReply {
			_ = request.Reply(ok, nil)
		}
	}
	// The client is gone or has closed the session.
	if s.group != 0 {
		_ = syscall.Kill(-s.group, syscall.SIGHUP)
	}
	done.Wait()
	_ = channel.Close()
}

func (s *session) handle(request *ssh.Request, done *sync.WaitGroup) bool {
	switch request.Type {
	case "env":
		var variable struct{ Name, Value string }
		if ssh.Unmarshal(request.Payload, &variable) != nil {
			return false
		}
		s.env = append(s.env, variable.Name+"="+variable.Value)
	case "pty-req":
		var terminal struct {
			Term                      string
			Cols, Rows, Width, Height uint32
			Modes                     string
		}
		if ssh.Unmarshal(request.Payload, &terminal) != nil {
			return false
		}
		s.wantsPty, s.term = true, terminal.Term
		s.size = pty.Winsize{Cols: uint16(terminal.Cols), Rows: uint16(terminal.Rows)}
	case "window-change":
		if len(request.Payload) < 8 {
			return false
		}
		s.size = pty.Winsize{Cols: uint16(binary.BigEndian.Uint32(request.Payload)),
			Rows: uint16(binary.BigEndian.Uint32(request.Payload[4:]))}
		if s.file != nil {
			_ = pty.Setsize(s.file, &s.size)
		}
	case "shell", "exec":
		if s.started {
			return false
		}
		command := exec.Command(shell(), "-i") // not a login shell, whose profile would reset PATH
		if request.Type == "exec" {
			var run struct{ Command string }
			if ssh.Unmarshal(request.Payload, &run) != nil {
				return false
			}
			command = exec.Command(shell(), "-c", run.Command)
		}
		command.Dir = s.workspace
		command.Env = s.env
		s.started = true
		if err := s.start(command, done); err != nil {
			_, _ = io.WriteString(s.channel.Stderr(), err.Error()+"\n")
			s.exit(127)
		}
	case "subsystem":
		var subsystem struct{ Name string }
		if s.started || ssh.Unmarshal(request.Payload, &subsystem) != nil || subsystem.Name != "sftp" {
			return false
		}
		s.started = true
		done.Add(1)
		go func() {
			defer done.Done()
			server, err := sftp.NewServer(s.channel, sftp.WithServerWorkingDirectory(s.workspace))
			if err == nil {
				if err = server.Serve(); errors.Is(err, io.EOF) {
					err = nil
				}
				_ = server.Close()
			}
			if err != nil {
				s.exit(1)
				return
			}
			s.exit(0)
		}()
	default:
		return false
	}
	return true
}

func (s *session) start(command *exec.Cmd, done *sync.WaitGroup) error {
	if s.wantsPty {
		command.Env = append(command.Env, "TERM="+s.term)
		file, err := pty.StartWithSize(command, &s.size)
		if err != nil {
			return err
		}
		s.file, s.group = file, command.Process.Pid
		done.Add(1)
		go func() {
			defer done.Done()
			go func() { _, _ = io.Copy(file, s.channel) }()
			_, _ = io.Copy(s.channel, file)
			err := command.Wait()
			_ = file.Close()
			s.exit(status(command, err))
		}()
		return nil
	}
	command.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	command.Stdout = s.channel
	command.Stderr = s.channel.Stderr()
	// Programs that the command leaves behind may hold its output open.
	command.WaitDelay = outputGrace
	input, err := command.StdinPipe()
	if err != nil {
		return err
	}
	if err := command.Start(); err != nil {
		return err
	}
	s.group = command.Process.Pid
	go func() {
		_, _ = io.Copy(input, s.channel)
		_ = input.Close()
	}()
	done.Add(1)
	go func() {
		defer done.Done()
		err := command.Wait()
		s.exit(status(command, err))
	}()
	return nil
}

func status(command *exec.Cmd, err error) int {
	if err == nil || errors.Is(err, exec.ErrWaitDelay) {
		return 0
	}
	return exitCode(command, err)
}

// exit tells the client how the program ended, and closes the session.
func (s *session) exit(code int) {
	_ = s.channel.CloseWrite()
	_, _ = s.channel.SendRequest("exit-status", false, binary.BigEndian.AppendUint32(nil, uint32(code)))
	_ = s.channel.Close()
}

// stdioConn makes stdin and stdout look like a connection.
type stdioConn struct {
	io.ReadCloser
	out io.WriteCloser
}

func (c *stdioConn) Write(data []byte) (int, error)   { return c.out.Write(data) }
func (c *stdioConn) Close() error                     { return errors.Join(c.ReadCloser.Close(), c.out.Close()) }
func (c *stdioConn) LocalAddr() net.Addr              { return stdioAddr{} }
func (c *stdioConn) RemoteAddr() net.Addr             { return stdioAddr{} }
func (c *stdioConn) SetDeadline(time.Time) error      { return nil }
func (c *stdioConn) SetReadDeadline(time.Time) error  { return nil }
func (c *stdioConn) SetWriteDeadline(time.Time) error { return nil }

type stdioAddr struct{}

func (stdioAddr) Network() string { return "stdio" }
func (stdioAddr) String() string  { return "stdio" }
