package main

import (
	"bufio"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"regexp"
	"sort"
	"sync"
	"syscall"
	"time"

	"github.com/creack/pty"
)

// Terminals belong to the agent and not to a connection, so that what runs in one, such as an
// AI agent, goes on when nobody is looking. Who connects sees what happened before.

const (
	terminalUpgrade = "epi-terminal"
	// How much of a terminal's past is shown to someone who connects.
	scrollback   = 256 << 10
	maxTerminals = 20
	// A client that is this far behind is disconnected, and can connect again.
	clientBacklog = 256

	frameData   = 0
	frameResize = 1
)

var terminalName = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_-]{0,31}$`)

type terminal struct {
	name  string
	file  *os.File // the master side of the pseudo terminal
	group int

	mu      sync.Mutex
	past    []byte
	clients map[chan []byte]bool
	ended   bool
}

type terminals struct {
	workspace string

	mu     sync.Mutex
	byName map[string]*terminal
	active time.Time // the last time that anything was typed or printed
}

func newTerminals(workspace string) *terminals {
	return &terminals{workspace: workspace, byName: map[string]*terminal{}, active: time.Now()}
}

func (all *terminals) used() {
	all.mu.Lock()
	defer all.mu.Unlock()
	all.active = time.Now()
}

// shell is what a person expects in a new terminal.
func shell() string {
	for _, path := range []string{os.Getenv("SHELL"), "/bin/bash"} {
		if path != "" {
			if info, err := os.Stat(path); err == nil && !info.IsDir() {
				return path
			}
		}
	}
	return "/bin/sh"
}

// userEnvironment is what every terminal and SSH session starts with.
func userEnvironment() []string {
	return append(os.Environ(), "USER=epi", "LOGNAME=epi", "SHELL="+shell())
}

// open returns the terminal of that name, and starts it if there is none.
func (all *terminals) open(name string) (*terminal, error) {
	all.mu.Lock()
	defer all.mu.Unlock()
	if found := all.byName[name]; found != nil {
		return found, nil
	}
	if len(all.byName) >= maxTerminals {
		return nil, errors.New("there are too many terminals; end one with \"exit\"")
	}
	cmd := exec.Command(shell(), "-i") // not a login shell, whose profile would reset PATH
	cmd.Dir = all.workspace
	cmd.Env = append(userEnvironment(), "TERM=xterm-256color")
	file, err := pty.StartWithSize(cmd, &pty.Winsize{Cols: 80, Rows: 24})
	if err != nil {
		return nil, err
	}
	opened := &terminal{name: name, file: file, group: cmd.Process.Pid, clients: map[chan []byte]bool{}}
	all.byName[name] = opened
	go all.read(opened, cmd)
	return opened, nil
}

func (all *terminals) read(t *terminal, cmd *exec.Cmd) {
	buffer := make([]byte, 32<<10)
	for {
		n, err := t.file.Read(buffer)
		if n > 0 {
			all.used()
			t.add(append([]byte(nil), buffer[:n]...))
		}
		if err != nil {
			break // the shell ended
		}
	}
	_ = cmd.Wait()
	all.mu.Lock()
	delete(all.byName, t.name)
	all.mu.Unlock()
	t.end()
	_ = t.file.Close()
}

func (t *terminal) add(data []byte) {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.past = append(t.past, data...)
	if len(t.past) > scrollback {
		t.past = append([]byte(nil), t.past[len(t.past)-scrollback:]...)
	}
	for client := range t.clients {
		select {
		case client <- data:
		default:
			delete(t.clients, client)
			close(client)
		}
	}
}

func (t *terminal) end() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.ended = true
	for client := range t.clients {
		delete(t.clients, client)
		close(client)
	}
}

func (t *terminal) join() (past []byte, output chan []byte) {
	t.mu.Lock()
	defer t.mu.Unlock()
	output = make(chan []byte, clientBacklog)
	if t.ended {
		close(output)
	} else {
		t.clients[output] = true
	}
	return append([]byte(nil), t.past...), output
}

func (t *terminal) leave(output chan []byte) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.clients[output] {
		delete(t.clients, output)
		close(output)
	}
}

// connect shows a terminal to a client and takes its frames, until either side ends.
func (all *terminals) connect(t *terminal, in io.Reader, out io.WriteCloser) {
	past, output := t.join()
	defer t.leave(output)
	go func() {
		defer out.Close()
		if _, err := out.Write(past); err != nil {
			return
		}
		for data := range output {
			if _, err := out.Write(data); err != nil {
				return
			}
		}
	}()
	for {
		kind, payload, err := readFrame(in)
		if err != nil {
			return
		}
		switch {
		case kind == frameData:
			all.used()
			if _, err := t.file.Write(payload); err != nil {
				return
			}
		case kind == frameResize && len(payload) == 4:
			_ = pty.Setsize(t.file, &pty.Winsize{
				Cols: binary.BigEndian.Uint16(payload), Rows: binary.BigEndian.Uint16(payload[2:])})
		}
	}
}

// A frame is its kind, the length of its content in two bytes, and the content.
func readFrame(in io.Reader) (byte, []byte, error) {
	var header [3]byte
	if _, err := io.ReadFull(in, header[:]); err != nil {
		return 0, nil, err
	}
	payload := make([]byte, binary.BigEndian.Uint16(header[1:]))
	_, err := io.ReadFull(in, payload)
	return header[0], payload, err
}

// attach turns the request's connection into the terminal's.
func (all *terminals) attach(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !terminalName.MatchString(name) || r.Header.Get("Upgrade") != terminalUpgrade {
		http.Error(w, "invalid request", http.StatusBadRequest)
		return
	}
	t, err := all.open(name)
	if err != nil {
		http.Error(w, err.Error(), http.StatusConflict)
		return
	}
	connection, buffered, err := http.NewResponseController(w).Hijack()
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	defer connection.Close()
	_ = connection.SetDeadline(time.Time{})
	if _, err := io.WriteString(connection,
		"HTTP/1.1 101 Switching Protocols\r\nUpgrade: "+terminalUpgrade+"\r\nConnection: Upgrade\r\n\r\n"); err != nil {
		return
	}
	all.connect(t, buffered.Reader, connection)
}

type activity struct {
	IdleSeconds int      `json:"idle_seconds"`
	Terminals   []string `json:"terminals"`
}

// activity says how long ago anything happened in a terminal, and which are open.
func (all *terminals) activity(w http.ResponseWriter, _ *http.Request) {
	all.mu.Lock()
	answer := activity{IdleSeconds: int(time.Since(all.active).Seconds()), Terminals: []string{}}
	for name := range all.byName {
		answer.Terminals = append(answer.Terminals, name)
	}
	all.mu.Unlock()
	sort.Strings(answer.Terminals)
	_ = json.NewEncoder(w).Encode(answer)
}

func (all *terminals) close(w http.ResponseWriter, r *http.Request) {
	all.mu.Lock()
	t := all.byName[r.PathValue("name")]
	all.mu.Unlock()
	if t != nil {
		_ = syscall.Kill(-t.group, syscall.SIGHUP)
	}
	w.WriteHeader(http.StatusNoContent)
}

// attach is the "attach" command: it connects stdin and stdout to a terminal of the agent in this
// container, for places that reach it through "docker exec".
func attach(address, name string, stdin io.Reader, stdout io.Writer) error {
	connection, err := net.Dial("tcp", address)
	if err != nil {
		return err
	}
	defer connection.Close()
	request, err := http.NewRequest("POST", "http://"+address+"/v1/terminals/"+name+"/attach", nil)
	if err != nil {
		return err
	}
	request.Header.Set("Connection", "Upgrade")
	request.Header.Set("Upgrade", terminalUpgrade)
	if err := request.Write(connection); err != nil {
		return err
	}
	answer := bufio.NewReader(connection)
	response, err := http.ReadResponse(answer, request)
	if err != nil {
		return err
	}
	if response.StatusCode != http.StatusSwitchingProtocols {
		message, _ := io.ReadAll(io.LimitReader(response.Body, 4096))
		return errors.New(string(message))
	}
	go func() {
		_, _ = io.Copy(connection, stdin)
		_ = connection.(*net.TCPConn).CloseWrite()
	}()
	_, err = io.Copy(stdout, answer)
	return err
}
