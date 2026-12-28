package main

import (
	"archive/tar"
	"bufio"
	"bytes"
	"compress/gzip"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func start(t *testing.T) (string, string) {
	t.Helper()
	workspace := t.TempDir()
	server := httptest.NewServer(newHandler(workspace))
	t.Cleanup(server.Close)
	return server.URL, workspace
}

func post(t *testing.T, url string, body any) *http.Response {
	t.Helper()
	encoded, _ := json.Marshal(body)
	response, err := http.Post(url, "application/json", bytes.NewReader(encoded))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { response.Body.Close() })
	return response
}

func run(t *testing.T, url string, request execRequest) (string, execEvent) {
	t.Helper()
	response := post(t, url+"/v1/exec", request)
	if response.StatusCode != http.StatusOK {
		t.Fatalf("status %d", response.StatusCode)
	}
	var output strings.Builder
	lines := bufio.NewScanner(response.Body)
	for lines.Scan() {
		var event execEvent
		if err := json.Unmarshal(lines.Bytes(), &event); err != nil {
			t.Fatal(err)
		}
		if event.Type == "exit" {
			return output.String(), event
		}
		output.Write(event.Data)
	}
	t.Fatal("no exit event")
	return "", execEvent{}
}

func sh(script string, timeout int) execRequest {
	return execRequest{Command: []string{"sh", "-c", script}, TimeoutSeconds: timeout}
}

func archiveOf(t *testing.T, headers ...tar.Header) []byte {
	t.Helper()
	var buffer bytes.Buffer
	compressed := gzip.NewWriter(&buffer)
	archive := tar.NewWriter(compressed)
	for _, header := range headers {
		content := []byte("content")
		if header.Typeflag == tar.TypeReg {
			header.Size = int64(len(content))
		}
		if err := archive.WriteHeader(&header); err != nil {
			t.Fatal(err)
		}
		if header.Typeflag == tar.TypeReg {
			_, _ = archive.Write(content)
		}
	}
	archive.Close()
	compressed.Close()
	return buffer.Bytes()
}

func TestExecReportsOutputEnvironmentAndExitCode(t *testing.T) {
	url, _ := start(t)
	request := sh(`echo "$NAME"; echo oops >&2; exit 7`, 10)
	request.Env = map[string]string{"NAME": "epi"}
	output, exit := run(t, url, request)
	if !strings.Contains(output, "epi\n") || !strings.Contains(output, "oops\n") || exit.Code != 7 {
		t.Fatalf("output %q, exit %+v", output, exit)
	}
}

func TestExecReportsAMissingProgram(t *testing.T) {
	url, _ := start(t)
	output, exit := run(t, url, execRequest{Command: []string{"no-such-program"}, TimeoutSeconds: 5})
	if exit.Code != 127 || output == "" {
		t.Fatalf("output %q, exit %+v", output, exit)
	}
}

func TestExecTimeoutEndsChildProcessesToo(t *testing.T) {
	url, workspace := start(t)
	begin := time.Now()
	_, exit := run(t, url, sh(`(sleep 3; touch survived) & sleep 60`, 1))
	if !exit.TimedOut || exit.Code != 124 || time.Since(begin) > 5*time.Second {
		t.Fatalf("exit %+v after %s", exit, time.Since(begin))
	}
	time.Sleep(3 * time.Second)
	if _, err := os.Stat(filepath.Join(workspace, "survived")); err == nil {
		t.Fatal("a child process outlived the timeout")
	}
}

func TestExecDoesNotWaitForeverForBackgroundProcesses(t *testing.T) {
	url, _ := start(t)
	begin := time.Now()
	_, exit := run(t, url, sh(`sleep 60 & echo started`, 30))
	if exit.Code != 0 || exit.TimedOut || time.Since(begin) > 15*time.Second {
		t.Fatalf("exit %+v after %s", exit, time.Since(begin))
	}
}

func upload(t *testing.T, url string, archive []byte) int {
	t.Helper()
	request, _ := http.NewRequest(http.MethodPut, url+"/v1/files", bytes.NewReader(archive))
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	response.Body.Close()
	return response.StatusCode
}

func TestUploadKeepsTheExecutableBit(t *testing.T) {
	url, workspace := start(t)
	status := upload(t, url, archiveOf(t, tar.Header{Name: "bin/tool", Typeflag: tar.TypeReg, Mode: 0o755}))
	info, err := os.Stat(filepath.Join(workspace, "bin/tool"))
	if status != http.StatusNoContent || err != nil || info.Mode()&0o100 == 0 {
		t.Fatalf("status %d, info %v, err %v", status, info, err)
	}
}

func TestUploadCannotLeaveTheWorkspace(t *testing.T) {
	outside := t.TempDir()
	attacks := map[string][]tar.Header{
		"parent path": {{Name: "../evil", Typeflag: tar.TypeReg, Mode: 0o644}},
		"through a link": {
			{Name: "link", Typeflag: tar.TypeSymlink, Linkname: outside},
			{Name: "link/evil", Typeflag: tar.TypeReg, Mode: 0o644},
		},
	}
	for name, headers := range attacks {
		t.Run(name, func(t *testing.T) {
			url, workspace := start(t)
			if status := upload(t, url, archiveOf(t, headers...)); status != http.StatusBadRequest {
				t.Fatalf("status %d", status)
			}
			for _, dir := range []string{outside, filepath.Dir(workspace)} {
				if _, err := os.Stat(filepath.Join(dir, "evil")); err == nil {
					t.Fatal("a file was written outside the workspace")
				}
			}
		})
	}
}

func TestCollectReturnsFilesAndSkipsLinksAndMissingPaths(t *testing.T) {
	url, workspace := start(t)
	_ = os.Mkdir(filepath.Join(workspace, "report"), 0o755)
	_ = os.WriteFile(filepath.Join(workspace, "report/a.txt"), []byte("a"), 0o644)
	_ = os.Symlink("/etc/passwd", filepath.Join(workspace, "report/link"))

	response := post(t, url+"/v1/collect", collectRequest{Paths: []string{"report/", "missing"}, MaxBytes: 100})
	compressed, err := gzip.NewReader(response.Body)
	if err != nil {
		t.Fatal(err)
	}
	archive := tar.NewReader(compressed)
	header, err := archive.Next()
	if err != nil || header.Name != "report/a.txt" {
		t.Fatalf("header %+v, err %v", header, err)
	}
	if _, err := archive.Next(); err != io.EOF {
		t.Fatalf("expected one file, got err %v", err)
	}
}

func TestCollectRefusesTooMuchAndOutsidePaths(t *testing.T) {
	url, workspace := start(t)
	_ = os.WriteFile(filepath.Join(workspace, "big"), make([]byte, 200), 0o644)
	for _, request := range []collectRequest{
		{Paths: []string{"big"}, MaxBytes: 100},
		{Paths: []string{"../"}, MaxBytes: 100},
	} {
		if response := post(t, url+"/v1/collect", request); response.StatusCode != http.StatusUnprocessableEntity {
			t.Fatalf("%v: status %d", request.Paths, response.StatusCode)
		}
	}
}

func TestCallPassesTheAnswerAndErrorsThrough(t *testing.T) {
	url, _ := start(t)
	var stdout, stderr bytes.Buffer
	if code := call([]string{"-url", url, "GET", "/v1/health"}, nil, &stdout, &stderr); code != 0 || !strings.Contains(stdout.String(), "ok") {
		t.Fatalf("code %d, stdout %q", code, stdout.String())
	}
	body := `{"nonsense":1}`
	// The reader has more data than announced, like a stdin that never closes.
	code := call([]string{"-url", url, "-body-length", "14", "POST", "/v1/exec"}, strings.NewReader(body+"extra"), &stdout, &stderr)
	if code != exitHTTPError || !strings.Contains(stderr.String(), "invalid request") {
		t.Fatalf("code %d, stderr %q", code, stderr.String())
	}
}
