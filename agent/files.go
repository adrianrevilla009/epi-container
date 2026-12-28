package main

import (
	"archive/tar"
	"compress/gzip"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/http"
	"os"
	"path"
	"path/filepath"
	"strings"
)

type collectRequest struct {
	Paths    []string `json:"paths"`
	MaxBytes int64    `json:"max_bytes"`
	// Links also includes symbolic links, to save a workspace as it is.
	Links bool `json:"links"`
}

// uploadHandler unpacks a .tar.gz into the workspace. os.Root keeps every
// write inside it, including writes that go through symbolic links.
func uploadHandler(workspace string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if err := extract(workspace, r.Body); err != nil {
			http.Error(w, "upload failed: "+err.Error(), http.StatusBadRequest)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}
}

func extract(workspace string, body io.Reader) error {
	root, err := os.OpenRoot(workspace)
	if err != nil {
		return err
	}
	defer root.Close()
	compressed, err := gzip.NewReader(body)
	if err != nil {
		return err
	}
	archive := tar.NewReader(compressed)
	for {
		header, err := archive.Next()
		if errors.Is(err, io.EOF) {
			return nil
		}
		if err != nil {
			return err
		}
		name := path.Clean(header.Name)
		if name == "." {
			continue
		}
		if !filepath.IsLocal(name) {
			return fmt.Errorf("path leaves the workspace: %q", header.Name)
		}
		if err := extractEntry(root, name, header, archive); err != nil {
			return fmt.Errorf("%s: %w", name, err)
		}
	}
}

func extractEntry(root *os.Root, name string, header *tar.Header, content io.Reader) error {
	if parent := path.Dir(name); parent != "." {
		if err := root.MkdirAll(parent, 0o755); err != nil {
			return err
		}
	}
	switch header.Typeflag {
	case tar.TypeDir:
		return root.MkdirAll(name, 0o755)
	case tar.TypeReg:
		mode := fs.FileMode(0o644)
		if header.Mode&0o100 != 0 {
			mode = 0o755
		}
		file, err := root.OpenFile(name, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, mode)
		if err != nil {
			return err
		}
		_, copyErr := io.Copy(file, content)
		return errors.Join(copyErr, file.Close())
	case tar.TypeSymlink:
		return root.Symlink(header.Linkname, name)
	default:
		return fmt.Errorf("unsupported entry type %q", header.Typeflag)
	}
}

// collectHandler answers with a .tar.gz of the regular files in the requested
// paths, and of the symbolic links if asked for. Missing paths are skipped. The archive is
// built first so that a failure can still be reported as an error.
func collectHandler(workspace string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		var request collectRequest
		if !decode(w, r, &request) {
			return
		}
		file, err := os.CreateTemp("", "epi-collect-*")
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		defer os.Remove(file.Name())
		defer file.Close()
		if err := collect(workspace, request, file); err != nil {
			http.Error(w, "collect failed: "+err.Error(), http.StatusUnprocessableEntity)
			return
		}
		if _, err := file.Seek(0, io.SeekStart); err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "application/gzip")
		_, _ = io.Copy(w, file)
	}
}

func collect(workspace string, request collectRequest, out io.Writer) error {
	root, err := os.OpenRoot(workspace)
	if err != nil {
		return err
	}
	defer root.Close()
	compressed := gzip.NewWriter(out)
	archive := tar.NewWriter(compressed)
	remaining := request.MaxBytes
	seen := map[string]bool{}

	for _, requested := range request.Paths {
		start := path.Clean(strings.TrimSuffix(requested, "/"))
		if !filepath.IsLocal(start) {
			return fmt.Errorf("path leaves the workspace: %q", requested)
		}
		err := fs.WalkDir(root.FS(), start, func(name string, entry fs.DirEntry, err error) error {
			if errors.Is(err, fs.ErrNotExist) && name == start {
				return nil
			}
			if err != nil {
				return err
			}
			link := request.Links && entry.Type() == fs.ModeSymlink
			if !(entry.Type().IsRegular() || link) || seen[name] {
				return nil
			}
			seen[name] = true
			if link {
				return addLink(archive, root, name)
			}
			size, err := addFile(archive, root, name, remaining)
			remaining -= size
			return err
		})
		if err != nil {
			return err
		}
	}
	return errors.Join(archive.Close(), compressed.Close())
}

func addLink(archive *tar.Writer, root *os.Root, name string) error {
	target, err := root.Readlink(name)
	if err != nil {
		return err
	}
	return archive.WriteHeader(&tar.Header{Name: name, Typeflag: tar.TypeSymlink, Linkname: target, Mode: 0o777})
}

func addFile(archive *tar.Writer, root *os.Root, name string, remaining int64) (int64, error) {
	file, err := root.Open(name)
	if err != nil {
		return 0, err
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil {
		return 0, err
	}
	if info.Size() > remaining {
		return 0, errors.New("results are larger than the allowed size")
	}
	header := &tar.Header{Name: name, Typeflag: tar.TypeReg, Size: info.Size(),
		Mode: int64(info.Mode().Perm()), ModTime: info.ModTime()}
	if err := archive.WriteHeader(header); err != nil {
		return 0, err
	}
	// CopyN, because the file can still be growing.
	return io.CopyN(archive, file, info.Size())
}
