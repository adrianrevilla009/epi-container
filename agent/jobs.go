package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strconv"
	"sync"
	"time"
)

const (
	// A command that writes more than this has to wait until its client has read some.
	jobBuffer = 4 << 20
	jobPage   = 1 << 20
	// A request for output ends after this long even if there is none, so that no
	// connection is ever silent for longer.
	jobWait = 15 * time.Second
)

// job is a command that goes on when the connection to its client breaks, as
// happens when a cloud pauses the whole machine. The client asks for the output
// in pages. Asking for event n confirms that it has everything before n.
type job struct {
	mu      sync.Mutex
	changed chan struct{} // closed and replaced at every change
	events  [][]byte
	first   int // the number of events[0]
	size    int
	done    bool
}

func (j *job) signal() {
	close(j.changed)
	j.changed = make(chan struct{})
}

func (j *job) add(event execEvent) error {
	line, err := json.Marshal(event)
	if err != nil {
		return err
	}
	line = append(line, '\n')
	j.mu.Lock()
	defer j.mu.Unlock()
	for event.Type != "exit" && j.size > jobBuffer {
		changed := j.changed
		j.mu.Unlock()
		<-changed
		j.mu.Lock()
	}
	j.events = append(j.events, line)
	j.size += len(line)
	j.done = event.Type == "exit"
	j.signal()
	return nil
}

// from returns what there is from event n on, up to a page. If there is nothing
// yet, it returns a channel that is closed when to ask again.
func (j *job) from(n int) (page []byte, ok bool, wait <-chan struct{}) {
	j.mu.Lock()
	defer j.mu.Unlock()
	if n < j.first || n > j.first+len(j.events) {
		return nil, false, nil
	}
	if n > j.first {
		for _, line := range j.events[:n-j.first] {
			j.size -= len(line)
		}
		j.events = j.events[n-j.first:]
		j.first = n
		j.signal()
	}
	for _, line := range j.events {
		if len(page) > 0 && len(page)+len(line) > jobPage {
			break
		}
		page = append(page, line...)
	}
	if len(page) == 0 && !j.done {
		return nil, true, j.changed
	}
	return page, true, nil
}

func (j *job) isDone() bool {
	j.mu.Lock()
	defer j.mu.Unlock()
	return j.done
}

type jobs struct {
	mu   sync.Mutex
	byID map[string]*job
}

// start runs a command under an id that the client chose, so that asking twice starts it once.
func (all *jobs) start(workspace string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		var request execRequest
		if !decode(w, r, &request) || !request.valid(w) {
			return
		}
		all.mu.Lock()
		defer all.mu.Unlock()
		if all.byID[r.PathValue("id")] == nil {
			for id, old := range all.byID {
				if old.isDone() { // its client has the result, or it would not start another
					delete(all.byID, id)
				}
			}
			started := &job{changed: make(chan struct{})}
			all.byID[r.PathValue("id")] = started
			go runCommand(context.Background(), workspace, request, started.add)
		}
		w.WriteHeader(http.StatusNoContent)
	}
}

// output answers with the events from a number on, as soon as there are any.
func (all *jobs) output(w http.ResponseWriter, r *http.Request) {
	all.mu.Lock()
	job := all.byID[r.PathValue("id")]
	all.mu.Unlock()
	n, err := strconv.Atoi(r.URL.Query().Get("from"))
	if job == nil || err != nil {
		http.Error(w, "there is no such command", http.StatusNotFound)
		return
	}
	timeout := time.After(jobWait)
	for {
		page, ok, wait := job.from(n)
		if !ok {
			http.Error(w, "there is no such output", http.StatusNotFound)
			return
		}
		if wait != nil {
			select {
			case <-wait:
				continue
			case <-r.Context().Done():
				return
			case <-timeout:
			}
		}
		w.Header().Set("Content-Type", "application/x-ndjson")
		_, _ = w.Write(page)
		return
	}
}
