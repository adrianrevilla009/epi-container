package main

import (
	"bytes"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"time"
)

const filesDirectory = "/epi/files"

// maxSetup leaves room for all the skills that Epi offers.
const maxSetup = 32 << 20

type setupRequest struct {
	Env                map[string]string `json:"env"`
	Files              map[string][]byte `json:"files"` // base64 in JSON
	MaxLifetimeSeconds int               `json:"max_lifetime_seconds"`
}

// lateSetup is for clouds that start the agent once, keep a copy of the whole
// running machine, and make every container from that copy. What belongs to one
// run can then only come after the start, and nothing else works before.
type lateSetup struct {
	mu    sync.Mutex
	done  bool
	files string
	next  http.Handler
}

func (s *lateSetup) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	switch r.Method + " " + r.URL.Path {
	case "PUT /v1/setup":
		s.setUp(w, r)
		return
	case "GET /v1/health", "POST " + readyHook:
		s.next.ServeHTTP(w, r)
		return
	}
	s.mu.Lock()
	done := s.done
	s.mu.Unlock()
	if !done {
		http.Error(w, "the container is not set up yet", http.StatusConflict)
		return
	}
	s.next.ServeHTTP(w, r)
}

func (s *lateSetup) setUp(w http.ResponseWriter, r *http.Request) {
	var request setupRequest
	if !decodeUpTo(maxSetup, w, r, &request) {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.done {
		http.Error(w, "the container is set up already", http.StatusConflict)
		return
	}
	for name, content := range request.Files {
		if !filepath.IsLocal(name) {
			http.Error(w, "invalid file name", http.StatusBadRequest)
			return
		}
		if err := writeReadOnly(filepath.Join(s.files, name), content); err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
	}
	for name, value := range request.Env {
		if err := os.Setenv(name, value); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
	}
	endAfter(time.Duration(request.MaxLifetimeSeconds) * time.Second)
	if err := startRelay(); err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	s.done = true
	log.Print("set up")
	w.WriteHeader(http.StatusNoContent)
}

// writeReadOnly makes the folders above the file too. A script can be carried out.
func writeReadOnly(name string, content []byte) error {
	if err := os.MkdirAll(filepath.Dir(name), 0o755); err != nil {
		return err
	}
	mode := os.FileMode(0o444)
	if bytes.HasPrefix(content, []byte("#!")) {
		mode = 0o555
	}
	return os.WriteFile(name, content, mode)
}
