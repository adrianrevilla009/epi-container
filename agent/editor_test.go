package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
)

// edit asks for an action and gives back its answer as JSON with sorted keys.
func edit(t *testing.T, url, action string, request editorRequest) string {
	t.Helper()
	response := post(t, url+"/v1/editor/"+action, request)
	if response.StatusCode != http.StatusOK {
		t.Fatalf("%s: status %d", action, response.StatusCode)
	}
	var answer any
	if err := json.NewDecoder(response.Body).Decode(&answer); err != nil {
		t.Fatal(err)
	}
	encoded, _ := json.Marshal(answer)
	return string(encoded)
}

func expect(t *testing.T, got, want string) {
	t.Helper()
	if got != want {
		t.Errorf("got  %s\nwant %s", got, want)
	}
}

func put(t *testing.T, workspace, name, content string) {
	t.Helper()
	file := filepath.Join(workspace, name)
	if err := os.MkdirAll(filepath.Dir(file), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(file, []byte(content), 0o644); err != nil {
		t.Fatal(err)
	}
}

func onDisk(t *testing.T, workspace, name string) string {
	t.Helper()
	content, err := os.ReadFile(filepath.Join(workspace, name))
	if err != nil {
		t.Fatal(err)
	}
	return string(content)
}

func TestEditorNeverWritesOverAnotherVersion(t *testing.T) {
	url, workspace := start(t)
	put(t, workspace, "run.sh", "a longer first version\n")
	_ = os.Chmod(filepath.Join(workspace, "run.sh"), 0o755)
	first := version([]byte("a longer first version\n"))
	expect(t, edit(t, url, "read", editorRequest{Path: "run.sh"}),
		`{"text":"a longer first version\n","version":"`+first+`"}`)

	second := version([]byte("ñ\r\n"))
	expect(t, edit(t, url, "write", editorRequest{Path: "run.sh", Text: "ñ\r\n", Version: first}), `{"version":"`+second+`"}`)
	expect(t, onDisk(t, workspace, "run.sh"), "ñ\r\n")
	if info, _ := os.Stat(filepath.Join(workspace, "run.sh")); info.Mode().Perm() != 0o755 {
		t.Errorf("its permissions are now %v", info.Mode())
	}
	expect(t, edit(t, url, "write", editorRequest{Path: "run.sh", Text: "mine", Version: first}), `{"conflict":true}`)
	expect(t, edit(t, url, "write", editorRequest{Path: "run.sh", Text: "mine"}), `{"conflict":true}`)
	expect(t, onDisk(t, workspace, "run.sh"), "ñ\r\n")

	_ = os.Remove(filepath.Join(workspace, "run.sh"))
	expect(t, edit(t, url, "write", editorRequest{Path: "run.sh", Text: "mine", Version: second}), `{"conflict":true}`)
	edit(t, url, "write", editorRequest{Path: "again/run.sh", Text: "mine"})
	expect(t, onDisk(t, workspace, "again/run.sh"), "mine")
}

func TestEditorManagesFiles(t *testing.T) {
	url, workspace := start(t)
	expect(t, edit(t, url, "create", editorRequest{Path: "src/b.txt"}), `{"done":true}`)
	expect(t, edit(t, url, "create", editorRequest{Path: "src/a", Folder: true}), `{"done":true}`)
	expect(t, edit(t, url, "create", editorRequest{Path: "top.txt"}), `{"done":true}`)
	exists := `{"problem":"There is something with this name already"}`
	expect(t, edit(t, url, "create", editorRequest{Path: "src/b.txt"}), exists)
	put(t, workspace, ".git/config", "")
	expect(t, edit(t, url, "look", editorRequest{Folders: []string{"", "src", "gone"}, Files: []string{"top.txt", "gone.txt", "src"}}),
		`{"folders":{"":{"entries":[{"folder":true,"name":"src"},{"folder":false,"name":"top.txt"}],"more":false},`+
			`"src":{"entries":[{"folder":true,"name":"a"},{"folder":false,"name":"b.txt"}],"more":false}},`+
			`"versions":{"src":"unreadable","top.txt":"`+version(nil)+`"}}`)
	expect(t, edit(t, url, "move", editorRequest{Path: "src/b.txt", To: "top.txt"}), exists)
	expect(t, edit(t, url, "move", editorRequest{Path: "src", To: "lib/main"}), `{"done":true}`)
	expect(t, edit(t, url, "list", editorRequest{}), `{"files":["lib/main/b.txt","top.txt"],"more":false}`)
	expect(t, edit(t, url, "delete", editorRequest{Path: "lib"}), `{"done":true}`)
	expect(t, edit(t, url, "delete", editorRequest{Path: "lib"}), `{"problem":"It does not exist any more"}`)
	expect(t, edit(t, url, "list", editorRequest{}), `{"files":["top.txt"],"more":false}`)
	if response := post(t, url+"/v1/editor/else", editorRequest{}); response.StatusCode != http.StatusNotFound {
		t.Errorf("an unknown action: %d", response.StatusCode)
	}
}

func TestEditorStaysInTheProjectFolder(t *testing.T) {
	url, workspace := start(t)
	outside := t.TempDir()
	put(t, outside, "secret", "outside")
	_ = os.Symlink(outside, filepath.Join(workspace, "link"))
	_ = os.Symlink("inside.txt", filepath.Join(workspace, "good-link"))
	put(t, workspace, "inside.txt", "inside")
	up := "../" + filepath.Base(outside) + "/secret"
	for _, name := range []string{"", ".", "a/..", "/etc/passwd", up, "link/secret"} {
		for _, action := range []string{"read", "write", "create", "delete", "committed"} {
			if name == "link/secret" && action == "committed" {
				continue // git answers, which does not follow links
			}
			answer := edit(t, url, action, editorRequest{Path: name})
			if !strings.Contains(answer, "problem") {
				t.Errorf("%s %q: %s", action, name, answer)
			}
		}
		if answer := edit(t, url, "move", editorRequest{Path: "inside.txt", To: name}); !strings.Contains(answer, "problem") {
			t.Errorf("move to %q: %s", name, answer)
		}
	}
	expect(t, onDisk(t, outside, "secret"), "outside")
	if answer := edit(t, url, "read", editorRequest{Path: "good-link"}); !strings.Contains(answer, `"text":"inside"`) {
		t.Error(answer)
	}
	// Deleting a link leaves what it leads to.
	edit(t, url, "delete", editorRequest{Path: "link"})
	expect(t, onDisk(t, outside, "secret"), "outside")
}

func TestEditorRefusesWhatIsNotText(t *testing.T) {
	url, workspace := start(t)
	put(t, workspace, "image", "\x89PNG\x00")
	put(t, workspace, "latin", "\xf1")
	put(t, workspace, "large", strings.Repeat("a", largestText+1))
	_ = syscall.Mkfifo(filepath.Join(workspace, "pipe"), 0o644)
	for name, want := range map[string]string{"image": "not text", "latin": "not text", "large": "too large", "pipe": "not a file"} {
		if answer := edit(t, url, "read", editorRequest{Path: name}); !strings.Contains(answer, want) {
			t.Errorf("%s: %s", name, answer)
		}
	}
}

func TestEditorSearches(t *testing.T) {
	url, workspace := start(t)
	put(t, workspace, "a.txt", "one\n  😀 Two (2) two\n")
	put(t, workspace, "b.min.js", strings.Repeat("x", 5000)+"TWO (2)"+strings.Repeat("y", 5000))
	put(t, workspace, "image", "two (2)\x00")
	put(t, workspace, "node_modules/c.txt", "two (2)")
	expect(t, edit(t, url, "search", editorRequest{Text: "two (2)"}),
		`{"matches":[{"column":6,"length":7,"line":2,"path":"a.txt","text":"😀 Two (2) two"},`+
			`{"column":5001,"length":7,"line":1,"path":"b.min.js","text":"`+strings.Repeat("x", 50)+"TWO (2)"+strings.Repeat("y", 143)+`"}],"more":false}`)
	expect(t, edit(t, url, "search", editorRequest{Text: " "}), `{"problem":"Enter a text to search for, on one line"}`)
	put(t, workspace, "many.txt", strings.Repeat("again\n", 600))
	if answer := edit(t, url, "search", editorRequest{Text: "again"}); strings.Count(answer, `"line"`) != mostMatches || !strings.HasSuffix(answer, `"more":true}`) {
		t.Errorf("%d matches", strings.Count(answer, `"line"`))
	}
}

func gitIn(t *testing.T, folder string, arguments ...string) {
	t.Helper()
	cmd := exec.Command("git", append([]string{"-c", "user.name=T", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false"}, arguments...)...)
	cmd.Dir = folder
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("git %v: %v %s", arguments, err, out)
	}
}

func TestEditorShowsTheChangesOfEachRepository(t *testing.T) {
	url, workspace := start(t)
	expect(t, edit(t, url, "changes", editorRequest{}), `{"repositories":[]}`)
	inner := filepath.Join(workspace, "projects/demo")
	put(t, workspace, ".gitignore", "projects/\n*.log\n")
	put(t, workspace, "kept", "before\n")
	put(t, inner, "gone", "gone")
	put(t, inner, "ñ b", "inner before")
	for _, folder := range []string{workspace, inner} {
		gitIn(t, folder, "init", "-qb", "main")
		gitIn(t, folder, "add", ".")
		gitIn(t, folder, "commit", "-qm", "First")
	}
	put(t, workspace, "kept", "after\n")
	put(t, workspace, "new/file", "")
	put(t, workspace, "out.log", "")
	_ = os.Remove(filepath.Join(inner, "gone"))
	put(t, inner, "ñ b", "inner after")
	gitIn(t, inner, "rm", "-q", "--cached", "ñ b") // git then names it twice
	repo := `{"branch":"main","changes":[%s],"more":false,"path":"%s"}`
	expect(t, edit(t, url, "changes", editorRequest{}), `{"repositories":[`+
		fmt.Sprintf(repo, `{"kind":"changed","path":"kept"},{"kind":"added","path":"new/file"}`, "")+","+
		fmt.Sprintf(repo, `{"kind":"deleted","path":"projects/demo/gone"},{"kind":"changed","path":"projects/demo/ñ b"}`, "projects/demo")+`]}`)

	for name, want := range map[string]string{"kept": "before\n", "new/file": "", "projects/demo/gone": "gone", "projects/demo/ñ b": "inner before"} {
		encoded, _ := json.Marshal(want)
		expect(t, edit(t, url, "committed", editorRequest{Path: name}), `{"text":`+string(encoded)+`,"version":"`+version([]byte(want))+`"}`)
	}
	expect(t, edit(t, url, "list", editorRequest{}),
		`{"files":[".gitignore","kept","new/file","projects/demo/ñ b"],"more":false}`)

	empty := filepath.Join(workspace, "projects/empty")
	put(t, empty, "first", "")
	gitIn(t, empty, "init", "-qb", "start")
	started := `{"branch":"start","changes":[{"kind":"added","path":"projects/empty/first"}],"more":false,"path":"projects/empty"}]}`
	if answer := edit(t, url, "changes", editorRequest{}); !strings.HasSuffix(answer, started) {
		t.Error(answer)
	}
	expect(t, edit(t, url, "committed", editorRequest{Path: "projects/empty/first"}), `{"text":"","version":"`+version(nil)+`"}`)
}
