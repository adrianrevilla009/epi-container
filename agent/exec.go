package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"os/exec"
	"sync"
	"syscall"
	"time"
)

const (
	killGrace = 5 * time.Second
	// How long to keep reading output after the command itself has ended, in
	// case it left background processes that still hold its output open.
	outputGrace = 2 * time.Second
)

type execRequest struct {
	Command        []string          `json:"command"`
	Env            map[string]string `json:"env"`
	TimeoutSeconds int               `json:"timeout_seconds"`
}

// execEvent is one line of the answer. Data is base64 in JSON.
type execEvent struct {
	Type     string `json:"type"` // stdout, stderr or exit
	Data     []byte `json:"data,omitempty"`
	Code     int    `json:"code"`
	TimedOut bool   `json:"timed_out,omitempty"`
}

type eventWriter struct {
	mu      sync.Mutex
	encoder *json.Encoder
	flush   func()
}

func (e *eventWriter) send(event execEvent) error {
	e.mu.Lock()
	defer e.mu.Unlock()
	if err := e.encoder.Encode(event); err != nil {
		return err
	}
	e.flush()
	return nil
}

type streamWriter struct {
	send func(execEvent) error
	name string
}

func (s streamWriter) Write(data []byte) (int, error) {
	if err := s.send(execEvent{Type: s.name, Data: data}); err != nil {
		return 0, err
	}
	return len(data), nil
}

func (request execRequest) valid(w http.ResponseWriter) bool {
	if len(request.Command) == 0 || request.TimeoutSeconds <= 0 {
		http.Error(w, "command and a positive timeout_seconds are required", http.StatusBadRequest)
		return false
	}
	return true
}

func execHandler(workspace string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		var request execRequest
		if !decode(w, r, &request) || !request.valid(w) {
			return
		}
		w.Header().Set("Content-Type", "application/x-ndjson")
		flusher := http.NewResponseController(w)
		events := &eventWriter{encoder: json.NewEncoder(w), flush: func() { _ = flusher.Flush() }}
		runCommand(r.Context(), workspace, request, events.send)
	}
}

// runCommand carries out a command and reports what happens. The last event says how it ended.
func runCommand(parent context.Context, workspace string, request execRequest, send func(execEvent) error) {
	ctx, cancel := context.WithTimeout(parent, time.Duration(request.TimeoutSeconds)*time.Second)
	defer cancel()

	cmd := exec.CommandContext(ctx, request.Command[0], request.Command[1:]...)
	cmd.Dir = workspace
	cmd.Env = os.Environ()
	for name, value := range request.Env {
		cmd.Env = append(cmd.Env, name+"="+value)
	}
	cmd.Stdout = streamWriter{send, "stdout"}
	cmd.Stderr = streamWriter{send, "stderr"}
	cmd.WaitDelay = killGrace + outputGrace
	// A group of its own, so that a timeout also ends what the command started.
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		group := -cmd.Process.Pid
		time.AfterFunc(killGrace, func() { _ = syscall.Kill(group, syscall.SIGKILL) })
		return syscall.Kill(group, syscall.SIGTERM)
	}

	exit := execEvent{Type: "exit"}
	if err := cmd.Run(); err != nil && !errors.Is(err, exec.ErrWaitDelay) {
		exit.Code = exitCode(cmd, err)
		if cmd.ProcessState == nil {
			_ = send(execEvent{Type: "stderr", Data: []byte(err.Error() + "\n")})
		}
	}
	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		exit.TimedOut = true
		exit.Code = 124
	}
	_ = send(exit)
}

func exitCode(cmd *exec.Cmd, err error) int {
	if cmd.ProcessState == nil {
		return 127 // never started
	}
	if status, ok := cmd.ProcessState.Sys().(syscall.WaitStatus); ok && status.Signaled() {
		return 128 + int(status.Signal())
	}
	if code := cmd.ProcessState.ExitCode(); code != 0 {
		return code
	}
	return 1
}
