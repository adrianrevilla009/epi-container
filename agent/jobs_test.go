package main

import (
	"bufio"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func request(t *testing.T, method, url, body string) *http.Response {
	t.Helper()
	request, err := http.NewRequest(method, url, strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { response.Body.Close() })
	return response
}

func TestJobGoesOnWithoutItsClient(t *testing.T) {
	directory := t.TempDir()
	server := httptest.NewServer(newHandler(directory))
	defer server.Close()
	job := server.URL + "/v1/jobs/a"
	// Writes more than the buffer holds, so it also has to wait for a reader.
	script := `echo x >> starts; echo first; head -c 9000000 /dev/zero; echo last >&2; exit 4`
	body, _ := json.Marshal(execRequest{Command: []string{"sh", "-c", script}, TimeoutSeconds: 60})
	for range 2 {
		if status := request(t, "PUT", job, string(body)).StatusCode; status != http.StatusNoContent {
			t.Fatal("status", status)
		}
	}

	next, bytes := 0, 0
	var last execEvent
	for last.Type != "exit" {
		answer := request(t, "GET", job+"?from="+strconv.Itoa(next), "")
		if answer.StatusCode != http.StatusOK {
			t.Fatal("status", answer.StatusCode, "at", next)
		}
		lines := bufio.NewReader(answer.Body)
		// Loses the connection after some events, and asks again for the rest.
		for range 5 {
			line, err := lines.ReadBytes('\n')
			if err != nil {
				break
			}
			last = execEvent{}
			if err := json.Unmarshal(line, &last); err != nil {
				t.Fatal(err)
			}
			next++
			bytes += len(last.Data)
		}
		answer.Body.Close()
	}
	if want := len("first\n") + 9000000 + len("last\n"); bytes != want || last.Code != 4 {
		t.Errorf("got %d bytes and code %d, want %d and 4", bytes, last.Code, want)
	}
	if starts, _ := os.ReadFile(filepath.Join(directory, "starts")); string(starts) != "x\n" {
		t.Errorf("it started more than once: %q", starts)
	}
	if status := request(t, "GET", server.URL+"/v1/jobs/other?from=0", "").StatusCode; status != http.StatusNotFound {
		t.Error("status", status)
	}
}

func TestLateSetup(t *testing.T) {
	files := t.TempDir()
	server := httptest.NewServer(&lateSetup{files: files, next: newHandler(t.TempDir())})
	defer server.Close()
	t.Setenv("EPI_TEST_COLOUR", "") // removes it again after the test

	expect := func(method, path, body string, want int) {
		t.Helper()
		if status := request(t, method, server.URL+path, body).StatusCode; status != want {
			t.Errorf("%s %s: status %d, want %d", method, path, status, want)
		}
	}
	command := `{"command":["true"],"timeout_seconds":5}`
	expect("GET", "/v1/health", "", 200)
	expect("POST", readyHook, "", 200)
	expect("POST", "/v1/exec", command, 409)
	expect("PUT", "/v1/setup", `{"files":{"../x":"aGk="}}`, 400)
	expect("PUT", "/v1/setup", `{"env":{"EPI_TEST_COLOUR":"blue"},"files":{"note":"aGk=","a/b/run.sh":"IyEvYmluL3No"}}`, 204)
	expect("PUT", "/v1/setup", `{}`, 409)
	expect("POST", "/v1/exec", command, 200)
	if note, _ := os.ReadFile(filepath.Join(files, "note")); string(note) != "hi" || os.Getenv("EPI_TEST_COLOUR") != "blue" {
		t.Error("the setup is not complete")
	}
	for name, want := range map[string]os.FileMode{"note": 0o444, "a/b/run.sh": 0o555} {
		if file, err := os.Stat(filepath.Join(files, name)); err != nil || file.Mode().Perm() != want {
			t.Error(name, file, err)
		}
	}
}
