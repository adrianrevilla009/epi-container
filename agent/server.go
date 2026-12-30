package main

import (
	"encoding/json"
	"net/http"
)

// readyHook is what AWS Lambda MicroVMs ask before they copy the running machine.
const readyHook = "/aws/lambda-microvms/runtime/v1/ready"

func newHandler(workspace string) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/health", func(w http.ResponseWriter, _ *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]string{"status": "ok"})
	})
	mux.HandleFunc("POST /v1/exec", execHandler(workspace))
	running := &jobs{byID: map[string]*job{}}
	mux.HandleFunc("PUT /v1/jobs/{id}", running.start(workspace))
	mux.HandleFunc("GET /v1/jobs/{id}", running.output)
	mux.HandleFunc("POST "+readyHook, func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })
	mux.HandleFunc("PUT /v1/files", uploadHandler(workspace))
	mux.HandleFunc("POST /v1/collect", collectHandler(workspace))
	open := newTerminals(workspace)
	mux.HandleFunc("POST /v1/terminals/{name}/attach", open.attach)
	mux.HandleFunc("DELETE /v1/terminals/{name}", open.close)
	mux.HandleFunc("GET /v1/activity", open.activity)
	mux.HandleFunc("GET /v1/connect/ssh", connectSSH(workspace))
	mux.HandleFunc("GET /v1/connect/terminals/{name}", open.socket)
	mux.HandleFunc("GET /v1/connect/preview/{port}", connectPreview)
	mux.HandleFunc("GET /v1/ports", portsHandler)
	mux.HandleFunc("GET /v1/usage", usageHandler(workspace))
	mux.HandleFunc("POST /v1/editor/{action}", editorHandler(workspace))
	return mux
}

func decode(w http.ResponseWriter, r *http.Request, into any) bool {
	return decodeUpTo(1<<20, w, r, into)
}

func decodeUpTo(maxBytes int64, w http.ResponseWriter, r *http.Request, into any) bool {
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBytes))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(into); err != nil {
		http.Error(w, "invalid request: "+err.Error(), http.StatusBadRequest)
		return false
	}
	return true
}
