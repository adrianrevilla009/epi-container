package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"os"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

// A person can look at a web app that runs in the container. The backend sends the browser's requests
// here one after the other over a connection, and this passes them on to the app's port. So the backend
// only has to understand the answers of Go's HTTP server, and not those of any app.

// ownPorts are the agent's own, which are not for looking at.
var ownPorts = []int{7070, 7071}

func previewPort(text string) (int, error) {
	port, err := strconv.Atoi(text)
	if err != nil || port < 1 || port > 65535 || slices.Contains(ownPorts, port) {
		return 0, errors.New("this port can't be previewed")
	}
	return port, nil
}

// servePreview answers the requests that arrive on in, until it ends.
func servePreview(port int, in io.ReadCloser, out io.WriteCloser) {
	// Go's server needs deadlines to hand over a WebSocket, which stdin does not have and a pipe does.
	inside, outside := net.Pipe()
	over := make(chan struct{})
	server := &http.Server{Handler: previewHandler(port), ErrorLog: log.New(io.Discard, "", 0)}
	go func() { _ = server.Serve(&oneConnection{connection: inside, over: over}) }()
	go func() {
		_, _ = io.Copy(outside, in)
		_ = outside.Close()
	}()
	_, _ = io.Copy(out, outside) // until the server closes the connection
	close(over)
	_ = outside.Close()
	_ = in.Close()
	_ = out.Close()
}

// oneConnection is a listener for a server that gets a single connection.
type oneConnection struct {
	connection net.Conn
	once       sync.Once
	over       chan struct{}
}

func (l *oneConnection) Accept() (net.Conn, error) {
	var first net.Conn
	l.once.Do(func() { first = l.connection })
	if first != nil {
		return first, nil
	}
	<-l.over
	return nil, net.ErrClosed
}

func (l *oneConnection) Close() error   { return nil }
func (l *oneConnection) Addr() net.Addr { return l.connection.LocalAddr() }

func previewHandler(port int) http.Handler {
	number := strconv.Itoa(port)
	return &httputil.ReverseProxy{
		Rewrite: func(r *httputil.ProxyRequest) {
			r.Out.URL.Scheme, r.Out.URL.Host = "http", "localhost:"+number
			r.Out.URL.RawQuery = r.In.URL.RawQuery // as it is, also what Go would not accept
			// The browser's own address stays the Host, so that redirects and checks of the origin are right.
			r.Out.Host = r.In.Host
		},
		Transport: &http.Transport{
			DisableCompression: true, // the answer is passed on as it is
			DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
				dialer := net.Dialer{Timeout: 10 * time.Second}
				// Some programs listen on only one of the two.
				connection, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort("127.0.0.1", number))
				if err != nil {
					connection, err = dialer.DialContext(ctx, "tcp", net.JoinHostPort("::1", number))
				}
				return connection, err
			},
		},
		FlushInterval: -1, // for answers that never end
		ErrorLog:      log.New(io.Discard, "", 0),
		ErrorHandler: func(w http.ResponseWriter, _ *http.Request, _ error) {
			http.Error(w, fmt.Sprintf("No web app answers on port %d of this workspace. Is it running?", port),
				http.StatusBadGateway)
		},
	}
}

func connectPreview(w http.ResponseWriter, r *http.Request) {
	port, err := previewPort(r.PathValue("port"))
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	connection, err := accept(w, r)
	if err != nil {
		return // the client has its answer
	}
	servePreview(port, connection, connection)
}

// portsHandler says on which ports programs listen that a preview can reach.
func portsHandler(w http.ResponseWriter, _ *http.Request) {
	ports := []int{}
	for _, file := range []string{"/proc/net/tcp", "/proc/net/tcp6"} {
		table, err := os.ReadFile(file)
		if err == nil { // without IPv6 there is only one
			ports = append(ports, listening(string(table))...)
		}
	}
	slices.Sort(ports)
	_ = json.NewEncoder(w).Encode(map[string][]int{"ports": slices.Compact(ports)})
}

// Addresses as the kernel's table has them, whose 32-bit parts are little-endian on all that Epi runs on.
// Others are not reachable as localhost, such as that of Docker's own name server.
var reachable = []string{
	"00000000", "0100007F", // 0.0.0.0 and 127.0.0.1
	"00000000000000000000000000000000", "00000000000000000000000001000000", // :: and ::1
	"0000000000000000FFFF00000100007F", // 127.0.0.1 as Java writes it
}

func listening(table string) []int {
	const listen = "0A"
	var ports []int
	for _, line := range strings.Split(table, "\n") {
		fields := strings.Fields(line)
		if len(fields) < 4 || fields[3] != listen {
			continue
		}
		address, hex, _ := strings.Cut(fields[1], ":")
		port, err := strconv.ParseUint(hex, 16, 16)
		if err == nil && slices.Contains(reachable, address) && !slices.Contains(ownPorts, int(port)) {
			ports = append(ports, int(port))
		}
	}
	return ports
}
