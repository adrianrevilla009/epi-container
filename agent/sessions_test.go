package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/pkg/sftp"
	"golang.org/x/crypto/ssh"
)

type buffer struct {
	mu   sync.Mutex
	data bytes.Buffer
}

func (b *buffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.data.Write(p)
}

func (b *buffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.data.String()
}

func waitFor(t *testing.T, output *buffer, text string) {
	t.Helper()
	for deadline := time.Now().Add(10 * time.Second); !strings.Contains(output.String(), text); {
		if time.Now().After(deadline) {
			t.Fatalf("no %q in %q", text, output.String())
		}
		time.Sleep(10 * time.Millisecond)
	}
}

func frame(kind byte, payload []byte) []byte {
	return append(binary.BigEndian.AppendUint16([]byte{kind}, uint16(len(payload))), payload...)
}

func TestATerminalGoesOnWithoutAClient(t *testing.T) {
	server := httptest.NewServer(newHandler(t.TempDir()))
	defer server.Close()
	address := strings.TrimPrefix(server.URL, "http://")

	connect := func() (io.WriteCloser, *buffer, chan error) {
		reader, writer := io.Pipe()
		output, ended := &buffer{}, make(chan error, 1)
		go func() { ended <- attach(address, "main", reader, output) }()
		return writer, output, ended
	}

	keys, output, ended := connect()
	_, _ = keys.Write(frame(frameResize, []byte{0, 100, 0, 30}))
	_, _ = keys.Write(frame(frameData, []byte("stty size; sleep 1; echo done-$((6*7))\n")))
	waitFor(t, output, "30 100")
	_ = keys.Close()
	<-ended

	time.Sleep(1500 * time.Millisecond)
	keys, output, ended = connect()
	waitFor(t, output, "done-42")

	response, err := http.Get(server.URL + "/v1/activity")
	if err != nil {
		t.Fatal(err)
	}
	var found activity
	_ = json.NewDecoder(response.Body).Decode(&found)
	if len(found.Terminals) != 1 || found.Terminals[0] != "main" || found.IdleSeconds > 5 {
		t.Fatalf("unexpected activity: %+v", found)
	}

	// The connection ends when the shell does.
	_, _ = keys.Write(frame(frameData, []byte("exit\n")))
	select {
	case err := <-ended:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("the connection did not end")
	}
}

func TestATerminalNameIsChecked(t *testing.T) {
	server := httptest.NewServer(newHandler(t.TempDir()))
	defer server.Close()
	err := attach(strings.TrimPrefix(server.URL, "http://"), "a%20b", strings.NewReader(""), io.Discard)
	if err == nil {
		t.Fatal("it was accepted")
	}
}

func sshClient(t *testing.T, workspace string) *ssh.Client {
	t.Helper()
	// A real connection, because a pipe without a buffer can stall the handshake.
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	go func() {
		connection, err := listener.Accept()
		if err == nil {
			_ = serveSSH(workspace, connection, connection)
		}
	}()
	client, err := ssh.Dial("tcp", listener.Addr().String(),
		&ssh.ClientConfig{User: "epi", HostKeyCallback: ssh.InsecureIgnoreHostKey()})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = client.Close() })
	return client
}

func TestSSH(t *testing.T) {
	workspace := t.TempDir()
	client := sshClient(t, workspace)

	run := func(command string, input string) (string, error) {
		session, err := client.NewSession()
		if err != nil {
			t.Fatal(err)
		}
		defer session.Close()
		session.Stdin = strings.NewReader(input)
		output, err := session.CombinedOutput(command)
		return string(output), err
	}

	if output, err := run("pwd; cat; echo $USER >&2", "typed\n"); err != nil || output != workspace+"\ntyped\nepi\n" {
		t.Fatalf("%q %v", output, err)
	}
	_, err := run("exit 7", "")
	if exit, ok := err.(*ssh.ExitError); !ok || exit.ExitStatus() != 7 {
		t.Fatal("wrong status:", err)
	}
	// A program that stays behind must not hold the session open.
	started := time.Now()
	if _, err := run("sleep 30 & echo left", ""); err != nil || time.Since(started) > 10*time.Second {
		t.Fatal("it waited for the background program:", err)
	}

	session, err := client.NewSession()
	if err != nil {
		t.Fatal(err)
	}
	if err := session.RequestPty("xterm", 40, 90, ssh.TerminalModes{}); err != nil {
		t.Fatal(err)
	}
	output := &buffer{}
	session.Stdout = output
	keys, _ := session.StdinPipe()
	if err := session.Shell(); err != nil {
		t.Fatal(err)
	}
	_, _ = io.WriteString(keys, "stty size\n")
	waitFor(t, output, "40 90")
	_, _ = io.WriteString(keys, "exit 0\n")
	if err := session.Wait(); err != nil {
		t.Fatal(err)
	}

	files, err := sftp.NewClient(client)
	if err != nil {
		t.Fatal(err)
	}
	defer files.Close()
	file, err := files.Create("from-sftp")
	if err != nil {
		t.Fatal(err)
	}
	_, _ = file.Write([]byte("content"))
	_ = file.Close()
	if output, err := run("cat from-sftp", ""); err != nil || output != "content" {
		t.Fatalf("%q %v", output, err)
	}

	inside := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, "from inside")
	}))
	defer inside.Close()
	forwarded := &http.Client{Transport: &http.Transport{Dial: client.Dial}}
	response, err := forwarded.Get(inside.URL)
	if err != nil {
		t.Fatal(err)
	}
	if body, _ := io.ReadAll(response.Body); string(body) != "from inside" {
		t.Fatalf("%q", body)
	}
	forwarded.CloseIdleConnections()
}

func TestTerminalsAndSSHOverWebSockets(t *testing.T) {
	server := httptest.NewServer(newHandler(t.TempDir()))
	defer server.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	open := func(path string) net.Conn {
		socket, _, err := websocket.Dial(ctx, server.URL+path, nil)
		if err != nil {
			t.Fatal(err)
		}
		return websocket.NetConn(ctx, socket, websocket.MessageBinary)
	}
	until := func(from io.Reader, wanted string) {
		var shown []byte
		buffer := make([]byte, 4096)
		for !bytes.Contains(shown, []byte(wanted)) {
			n, err := from.Read(buffer)
			if err != nil {
				t.Fatalf("no %q in %q: %v", wanted, shown, err)
			}
			shown = append(shown, buffer[:n]...)
		}
	}

	terminal := open("/v1/connect/terminals/main")
	defer terminal.Close()
	line := []byte("echo out-$((40+2))\n")
	if _, err := terminal.Write(append([]byte{frameData, 0, byte(len(line))}, line...)); err != nil {
		t.Fatal(err)
	}
	until(terminal, "out-42")

	ssh := open("/v1/connect/ssh")
	defer ssh.Close()
	until(ssh, "SSH-2.0-")
}
