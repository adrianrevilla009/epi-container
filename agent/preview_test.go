package main

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
)

func portOf(t *testing.T, server *httptest.Server) int {
	t.Helper()
	return server.Listener.Addr().(*net.TCPAddr).Port
}

func TestPreviewPassesRequestsOnOneAfterTheOther(t *testing.T) {
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		w.Header().Set("Seen", r.Method+" "+r.Host+" "+r.RequestURI)
		_, _ = w.Write(append([]byte("got "), body...))
	}))
	defer app.Close()
	client, inside := net.Pipe()
	defer client.Close()
	_ = client.SetDeadline(time.Now().Add(10 * time.Second))
	ended := make(chan struct{})
	go func() {
		servePreview(portOf(t, app), inside, inside)
		close(ended)
	}()

	answers := bufio.NewReader(client)
	for _, path := range []string{"/one?a[]=1;b=%zz", "/two%2Fthree"} {
		_, _ = io.WriteString(client, "POST "+path+" HTTP/1.1\r\nHost: 1-demo.localhost:7600\r\nContent-Length: 4\r\n\r\nbody")
		answer, err := http.ReadResponse(answers, nil)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(answer.Body)
		if string(body) != "got body" || answer.Header.Get("Seen") != "POST 1-demo.localhost:7600 "+path {
			t.Errorf("%s: %q, %q", path, body, answer.Header.Get("Seen"))
		}
	}
	_ = client.Close()
	select {
	case <-ended:
	case <-time.After(5 * time.Second):
		t.Error("it goes on without a client")
	}
}

func TestPreviewSaysThatNothingAnswers(t *testing.T) {
	app := httptest.NewServer(nil)
	port := portOf(t, app)
	app.Close()
	answer := httptest.NewRecorder()
	previewHandler(port).ServeHTTP(answer, httptest.NewRequest("GET", "/", nil))
	if answer.Code != http.StatusBadGateway || !strings.Contains(answer.Body.String(), strconv.Itoa(port)) {
		t.Errorf("%d %s", answer.Code, answer.Body)
	}
}

// Like in a MicroVM: a WebSocket of the app, through the connection of the backend, which is one too.
func TestPreviewOfAWebSocketOverAWebSocket(t *testing.T) {
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		socket, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		kind, text, _ := socket.Read(r.Context())
		_ = socket.Write(r.Context(), kind, append([]byte("echo "), text...))
		_ = socket.Close(websocket.StatusNormalClosure, "")
	}))
	defer app.Close()
	agent := httptest.NewServer(newHandler(t.TempDir()))
	defer agent.Close()
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	client := &http.Client{Transport: &http.Transport{DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
		outer, _, err := websocket.Dial(ctx, agent.URL+"/v1/connect/preview/"+strconv.Itoa(portOf(t, app)), nil)
		if err != nil {
			return nil, err
		}
		return websocket.NetConn(context.Background(), outer, websocket.MessageBinary), nil
	}}}
	inner, _, err := websocket.Dial(ctx, "http://1-demo.localhost/", &websocket.DialOptions{HTTPClient: client})
	if err != nil {
		t.Fatal(err)
	}
	_ = inner.Write(ctx, websocket.MessageText, []byte("hello"))
	if _, text, err := inner.Read(ctx); err != nil || string(text) != "echo hello" {
		t.Errorf("%q, %v", text, err)
	}
	for _, port := range []string{"7070", "7071", "0", "x"} {
		if answer := request(t, "GET", agent.URL+"/v1/connect/preview/"+port, ""); answer.StatusCode != http.StatusBadRequest {
			t.Errorf("port %s: %d", port, answer.StatusCode)
		}
	}
}

func TestPortsAreThoseThatAPreviewReaches(t *testing.T) {
	app := httptest.NewServer(nil)
	defer app.Close()
	agent := httptest.NewServer(newHandler(t.TempDir()))
	defer agent.Close()
	var found struct{ Ports []int }
	if err := json.NewDecoder(request(t, "GET", agent.URL+"/v1/ports", "").Body).Decode(&found); err != nil {
		t.Fatal(err)
	}
	if !slices.Contains(found.Ports, portOf(t, app)) {
		t.Errorf("%d is not in %v", portOf(t, app), found.Ports)
	}
	table := `  sl  local_address rem_address   st tx_queue
   0: 0100007F:1F90 00000000:0000 0A 00000000
   1: 0B00007F:A001 00000000:0000 0A 00000000
   2: 0100007F:1B9E 00000000:0000 0A 00000000
   3: 0100007F:1F91 0100007F:9999 01 00000000
   4: 0000000000000000FFFF00000100007F:0BB8 00000000000000000000000000000000:0000 0A 00000000`
	if ports := listening(table); !slices.Equal(ports, []int{8080, 3000}) {
		t.Errorf("%v", ports)
	}
}
