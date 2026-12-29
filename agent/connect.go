package main

import (
	"context"
	"io"
	"net"
	"net/http"

	"github.com/coder/websocket"
)

// Where the backend can't start a program in the container, but can reach the agent, such as in a
// MicroVM, the "ssh", "attach" and "preview" commands are WebSockets. AWS's address of a MicroVM passes on
// WebSockets and no other upgraded connection.

// accept makes a stream of bytes out of the request.
func accept(w http.ResponseWriter, r *http.Request) (net.Conn, error) {
	socket, err := websocket.Accept(w, r, nil) // refuses pages of other sites
	if err != nil {
		return nil, err
	}
	return websocket.NetConn(context.Background(), socket, websocket.MessageBinary), nil
}

func connectSSH(workspace string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		connection, err := accept(w, r)
		if err != nil {
			return // the client has its answer
		}
		defer connection.Close()
		_ = serveSSH(workspace, connection, connection)
	}
}

// socket shows a terminal to a client, like attach, and takes the same frames.
func (all *terminals) socket(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if !terminalName.MatchString(name) {
		http.Error(w, "invalid request", http.StatusBadRequest)
		return
	}
	t, err := all.open(name)
	if err != nil {
		http.Error(w, err.Error(), http.StatusConflict)
		return
	}
	connection, err := accept(w, r)
	if err != nil {
		return
	}
	defer connection.Close()
	all.connect(t, io.Reader(connection), connection)
}
