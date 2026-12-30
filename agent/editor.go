package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"io/fs"
	"net/http"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"syscall"
	"time"
	"unicode/utf16"
	"unicode/utf8"
)

// What the app's editor needs. It sees the project folder and nothing else: os.Root keeps every path inside.
// Files can change at any time, because an AI may work on them too. So the editor says which version of a
// file it changed, and nothing is written over another one.

const (
	largestText    = 2 << 20 // of a file that can be edited
	largestSearch  = 1 << 20 // of a file that is searched
	largestRequest = 16 << 20
	mostEntries    = 5000 // of one folder
	mostFiles      = 20_000
	mostMatches    = 500
	mostChanges    = 1000
	mostRepos      = 30
	repoDepth      = 4 // how many folders deep a repository can be
	longestLine    = 200
	editorTimeout  = 20 * time.Second
)

// problem is a refusal whose text is for the person.
type problem string

func (p problem) Error() string { return string(p) }

type editorRequest struct {
	Path    string   `json:"path"`
	To      string   `json:"to"`      // the new path, for "move"
	Folder  bool     `json:"folder"`  // for "create"
	Text    string   `json:"text"`    // of the file for "write", and what to find for "search"
	Version string   `json:"version"` // the one that was changed, for "write"
	Files   []string `json:"files"`   // for "look"
	Folders []string `json:"folders"` // for "look"
}

type editor struct {
	workspace string
	root      *os.Root
	request   editorRequest
	ctx       context.Context
}

var editorActions = map[string]func(*editor) (any, error){
	"look": (*editor).look, "read": (*editor).read, "committed": (*editor).committed, "write": (*editor).write,
	"create": (*editor).create, "move": (*editor).move, "delete": (*editor).remove, "list": (*editor).list,
	"search": (*editor).search, "changes": (*editor).changes,
}

// editorHandler answers with 200 also if it refuses, because not every way to the agent keeps other answers whole.
func editorHandler(workspace string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		action := editorActions[r.PathValue("action")]
		if action == nil {
			http.NotFound(w, r)
			return
		}
		var request editorRequest
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, largestRequest)).Decode(&request); err != nil {
			http.Error(w, "invalid request: "+err.Error(), http.StatusBadRequest)
			return
		}
		root, err := os.OpenRoot(workspace)
		if err != nil {
			http.Error(w, err.Error(), http.StatusConflict)
			return
		}
		defer root.Close()
		ctx, cancel := context.WithTimeout(r.Context(), editorTimeout)
		defer cancel()
		answer, err := action(&editor{workspace, root, request, ctx})
		if err != nil {
			answer = map[string]string{"problem": explain(err)}
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(answer)
	}
}

func explain(err error) string {
	switch {
	case errors.Is(err, fs.ErrNotExist):
		return "It does not exist any more"
	case errors.Is(err, fs.ErrExist):
		return "There is something with this name already"
	case errors.Is(err, fs.ErrPermission):
		return "The workspace's user is not allowed to do this"
	}
	if strings.Contains(err.Error(), "path escapes") { // os has no name for this error
		return "This link leads out of the project folder"
	}
	return err.Error()
}

// local checks a path of the request. The project folder itself is only for listing.
func local(name string) (string, error) {
	clean := path.Clean(name)
	if name == "" || clean == "." || !filepath.IsLocal(clean) || strings.ContainsRune(name, 0) {
		return "", problem("This is not a path in the project folder")
	}
	return clean, nil
}

type entry struct {
	Name   string `json:"name"`
	Folder bool   `json:"folder"`
}

type folder struct {
	Entries []entry `json:"entries"`
	More    bool    `json:"more"` // there are too many to show
}

// look says what is in some folders now, and which version some files have. What is missing is left out.
func (e *editor) look() (any, error) {
	folders, versions := map[string]folder{}, map[string]string{}
	for _, name := range e.request.Folders {
		if found, err := e.folder(name); err == nil {
			folders[name] = found
		}
	}
	for _, name := range e.request.Files {
		content, err := e.content(name, largestText)
		if err == nil {
			versions[name] = version(content)
		} else if !errors.Is(err, fs.ErrNotExist) {
			versions[name] = "unreadable"
		}
	}
	return map[string]any{"folders": folders, "versions": versions}, nil
}

func (e *editor) folder(name string) (folder, error) {
	clean := "."
	if name != "" {
		var err error
		if clean, err = local(name); err != nil {
			return folder{}, err
		}
	}
	found, err := fs.ReadDir(e.root.FS(), clean)
	if err != nil {
		return folder{}, err
	}
	entries := make([]entry, 0, len(found))
	for _, each := range found {
		if each.Name() == ".git" {
			continue
		}
		isFolder := each.IsDir()
		if each.Type() == fs.ModeSymlink {
			info, err := e.root.Stat(path.Join(clean, each.Name()))
			isFolder = err == nil && info.IsDir()
		}
		entries = append(entries, entry{each.Name(), isFolder})
	}
	slices.SortStableFunc(entries, func(a, b entry) int {
		if a.Folder != b.Folder {
			if a.Folder {
				return -1
			}
			return 1
		}
		return strings.Compare(strings.ToLower(a.Name), strings.ToLower(b.Name))
	})
	return folder{entries[:min(len(entries), mostEntries)], len(entries) > mostEntries}, nil
}

func version(content []byte) string {
	sum := sha256.Sum256(content)
	return hex.EncodeToString(sum[:])
}

func (e *editor) content(name string, limit int64) ([]byte, error) {
	clean, err := local(name)
	if err != nil {
		return nil, err
	}
	// Without O_NONBLOCK, opening a named pipe waits for somebody who writes to it.
	file, err := e.root.OpenFile(clean, os.O_RDONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	return contentOf(file, limit)
}

func contentOf(file *os.File, limit int64) ([]byte, error) {
	info, err := file.Stat()
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() {
		return nil, problem("This is not a file")
	}
	return limited(file, limit)
}

func limited(from io.Reader, limit int64) ([]byte, error) {
	content, err := io.ReadAll(io.LimitReader(from, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(content)) > limit {
		return nil, problem("This file is too large for the editor")
	}
	return content, nil
}

func isText(content []byte) bool {
	return utf8.Valid(content) && !bytes.ContainsRune(content, 0)
}

type text struct {
	Text    string `json:"text"`
	Version string `json:"version"`
}

func textOf(content []byte) (any, error) {
	if !isText(content) {
		return nil, problem("This file is not text in UTF-8, so the editor can't show it")
	}
	return text{string(content), version(content)}, nil
}

func (e *editor) read() (any, error) {
	content, err := e.content(e.request.Path, largestText)
	if err != nil {
		return nil, err
	}
	return textOf(content)
}

// write changes a file in place, so that it keeps its permissions and links. If it has another version than
// the one that was changed, it stays as it is and the answer is a conflict.
func (e *editor) write() (any, error) {
	clean, err := local(e.request.Path)
	if err != nil {
		return nil, err
	}
	content := []byte(e.request.Text)
	if len(content) > largestText {
		return nil, problem("This is too large for the editor")
	}
	conflict := map[string]bool{"conflict": true}
	flags := os.O_RDWR | syscall.O_NONBLOCK
	if e.request.Version == "" { // the file is gone, and the person wants it back
		flags |= os.O_CREATE | os.O_EXCL
		if err := e.root.MkdirAll(path.Dir(clean), 0o755); err != nil {
			return nil, err
		}
	}
	file, err := e.root.OpenFile(clean, flags, 0o644)
	if errors.Is(err, fs.ErrExist) || errors.Is(err, fs.ErrNotExist) {
		return conflict, nil
	}
	if err != nil {
		return nil, err
	}
	defer file.Close()
	if e.request.Version != "" {
		before, err := contentOf(file, largestText)
		if err != nil {
			return nil, err
		}
		if version(before) != e.request.Version {
			return conflict, nil
		}
	}
	if _, err := file.WriteAt(content, 0); err != nil {
		return nil, err
	}
	if err := errors.Join(file.Truncate(int64(len(content))), file.Close()); err != nil {
		return nil, err
	}
	return map[string]string{"version": version(content)}, nil
}

var done = map[string]bool{"done": true}

// create makes an empty file or a folder, with the folders above it.
func (e *editor) create() (any, error) {
	clean, err := local(e.request.Path)
	if err != nil {
		return nil, err
	}
	if err := e.root.MkdirAll(path.Dir(clean), 0o755); err != nil {
		return nil, err
	}
	if e.request.Folder {
		return done, e.root.Mkdir(clean, 0o755)
	}
	file, err := e.root.OpenFile(clean, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
	if err != nil {
		return nil, err
	}
	return done, file.Close()
}

func (e *editor) move() (any, error) {
	from, err := local(e.request.Path)
	if err != nil {
		return nil, err
	}
	to, err := local(e.request.To)
	if err != nil {
		return nil, err
	}
	if _, err := e.root.Lstat(to); err == nil {
		return nil, fs.ErrExist
	}
	if err := e.root.MkdirAll(path.Dir(to), 0o755); err != nil {
		return nil, err
	}
	return done, e.root.Rename(from, to)
}

func (e *editor) remove() (any, error) {
	clean, err := local(e.request.Path)
	if err != nil {
		return nil, err
	}
	if _, err := e.root.Lstat(clean); err != nil {
		return nil, err
	}
	return done, e.root.RemoveAll(clean)
}

func (e *editor) list() (any, error) {
	files := e.files()
	return map[string]any{"files": files[:min(len(files), mostFiles)], "more": len(files) > mostFiles}, nil
}

// files are those that a person cares about: what git knows or would add, in all repositories of the
// project folder. Without git it is everything but the usual folders of dependencies.
func (e *editor) files() []string {
	files := []string{}
	repos := e.repositories()
	for _, repo := range repos {
		// "exclude-standard" is what .gitignore names. A file that was deleted is still listed.
		listed, err := e.git(repo, "ls-files", "-z", "--cached", "--others", "--exclude-standard")
		if err != nil {
			repos = nil
			break
		}
		for _, name := range strings.Split(string(listed), "\x00") {
			if name == "" || strings.HasSuffix(name, "/") { // a repository inside, which has its own turn
				continue
			}
			full := path.Join(repo, name)
			if info, err := e.root.Lstat(full); err == nil && !info.IsDir() {
				files = append(files, full)
			}
			if len(files) > mostFiles {
				break
			}
		}
	}
	if len(repos) == 0 {
		files = files[:0]
		e.walk(func(name string, each fs.DirEntry) error {
			if !each.IsDir() {
				files = append(files, name)
			}
			if len(files) > mostFiles {
				return fs.SkipAll
			}
			return nil
		})
	}
	slices.Sort(files)
	return slices.Compact(files)
}

var dependencies = []string{"node_modules", ".venv", "target", "vendor", ".cache"}

// walk visits what is in the project folder, without git's own files and those of dependencies.
func (e *editor) walk(visit func(string, fs.DirEntry) error) {
	_ = fs.WalkDir(e.root.FS(), ".", func(name string, each fs.DirEntry, err error) error {
		if e.ctx.Err() != nil {
			return fs.SkipAll
		}
		if err != nil {
			return nil // it can't be read, or it just went away
		}
		if each.IsDir() && (each.Name() == ".git" || slices.Contains(dependencies, each.Name())) {
			return fs.SkipDir
		}
		return visit(name, each)
	})
}

// repositories are the folders with a git repository, such as the projects of a configuration repository.
func (e *editor) repositories() []string {
	repos := []string{}
	e.walk(func(name string, each fs.DirEntry) error {
		if !each.IsDir() {
			return nil
		}
		if _, err := e.root.Lstat(path.Join(name, ".git")); err == nil {
			repos = append(repos, name)
		}
		if len(repos) == mostRepos {
			return fs.SkipAll
		}
		if name != "." && strings.Count(name, "/")+1 >= repoDepth {
			return fs.SkipDir
		}
		return nil
	})
	return repos
}

func (e *editor) git(repo string, arguments ...string) ([]byte, error) {
	cmd := exec.CommandContext(e.ctx, "git", arguments...)
	cmd.Dir = filepath.Join(e.workspace, repo)
	// So that a git command in a terminal never finds the repository locked.
	cmd.Env = append(os.Environ(), "GIT_OPTIONAL_LOCKS=0", "GIT_TERMINAL_PROMPT=0", "LC_ALL=C")
	cmd.WaitDelay = time.Second
	out, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		return nil, err
	}
	answer, err := limited(out, largestRequest)
	_ = out.Close() // ends a git that still has more to say
	if waited := cmd.Wait(); err == nil {
		err = waited
	}
	return answer, err
}

type match struct {
	Path   string `json:"path"`
	Line   int    `json:"line"`
	Column int    `json:"column"` // as browsers count, from 1
	Length int    `json:"length"`
	Text   string `json:"text"`
}

// search finds a text in the files of the project. Capital letters make no difference.
func (e *editor) search() (any, error) {
	wanted := e.request.Text
	if strings.TrimSpace(wanted) == "" || strings.ContainsAny(wanted, "\r\n") {
		return nil, problem("Enter a text to search for, on one line")
	}
	pattern, err := regexp.Compile("(?i)" + regexp.QuoteMeta(wanted))
	if err != nil {
		return nil, err
	}
	matches := []match{}
	for _, name := range e.files() {
		if e.ctx.Err() != nil || len(matches) >= mostMatches {
			return map[string]any{"matches": matches, "more": true}, nil
		}
		content, err := e.content(name, largestSearch)
		if err != nil || !pattern.Match(content) || !isText(content) {
			continue
		}
		for number, line := range strings.Split(string(content), "\n") {
			at := pattern.FindStringIndex(line)
			if at == nil || len(matches) >= mostMatches {
				continue
			}
			matches = append(matches, match{name, number + 1, units(line[:at[0]]) + 1, units(line[at[0]:at[1]]),
				around(line, at[0])})
		}
	}
	return map[string]any{"matches": matches, "more": len(matches) >= mostMatches}, nil
}

// units is how long a browser says that a text is.
func units(text string) int { return len(utf16.Encode([]rune(text))) }

// around cuts a long line, such as one of a minified file, to what is near a place in it.
func around(line string, at int) string {
	start := 0
	if at > longestLine/2 {
		start = at - longestLine/4
	}
	end := min(len(line), start+longestLine)
	return strings.TrimSpace(strings.ToValidUTF8(line[start:end], ""))
}

type change struct {
	Path string `json:"path"`
	Kind string `json:"kind"` // added, changed or deleted
}

type repository struct {
	Path    string   `json:"path"` // empty for the project folder itself
	Branch  string   `json:"branch"`
	Changes []change `json:"changes"`
	More    bool     `json:"more"`
}

// changes says what is different from the last commit, in each repository.
func (e *editor) changes() (any, error) {
	if _, err := exec.LookPath("git"); err != nil {
		return nil, problem("There is no git in this workspace")
	}
	found := []repository{}
	for _, name := range e.repositories() {
		status, err := e.git(name, "status", "--porcelain=v1", "-z", "--branch", "--no-renames", "--untracked-files=all")
		if err != nil {
			return nil, problem("git can't read the repository in /workspace/" + strings.TrimPrefix(name, "."))
		}
		seen := map[string]bool{} // git names a file twice that is only gone from what will be committed
		repo := repository{Path: strings.TrimPrefix(name, "."), Changes: []change{}}
		for _, line := range strings.Split(string(status), "\x00") {
			if len(line) < 4 {
				continue
			}
			code, file := line[:2], line[3:]
			if code == "##" {
				repo.Branch, _, _ = strings.Cut(strings.TrimPrefix(file, "No commits yet on "), "...")
				continue
			}
			if strings.HasSuffix(file, "/") {
				continue // a repository inside, which has its own turn
			}
			if len(repo.Changes) == mostChanges {
				repo.More = true
				break
			}
			full := path.Join(name, file)
			info, err := e.root.Lstat(full)
			if seen[full] || err == nil && info.IsDir() { // a submodule is a folder
				continue
			}
			seen[full] = true
			kind := "changed"
			if errors.Is(err, fs.ErrNotExist) {
				kind = "deleted"
			} else if code == "??" || code[0] == 'A' {
				kind = "added"
			}
			repo.Changes = append(repo.Changes, change{full, kind})
		}
		found = append(found, repo)
	}
	return map[string]any{"repositories": found}, nil
}

// committed is a file as the last commit has it, or empty if it has none.
func (e *editor) committed() (any, error) {
	clean, err := local(e.request.Path)
	if err != nil {
		return nil, err
	}
	repo := "."
	for _, each := range e.repositories() { // the innermost one
		if strings.HasPrefix(clean, each+"/") && (repo == "." || len(each) > len(repo)) {
			repo = each
		}
	}
	name := "HEAD:" + strings.TrimPrefix(clean, strings.TrimPrefix(repo+"/", "./"))
	if _, err := e.git(repo, "cat-file", "-e", name); err != nil {
		return textOf(nil)
	}
	content, err := e.git(repo, "cat-file", "blob", name)
	if err != nil {
		return nil, err
	}
	if len(content) > largestText {
		return nil, problem("This file is too large for the editor")
	}
	return textOf(content)
}
