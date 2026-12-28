package main

import (
	"bufio"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"time"
)

// relayAddress is where programs in the container find the outbound proxy.
const relayAddress = "127.0.0.1:7071"

// newRelay forwards to the gateway's proxy and adds the run's token. Many
// programs, Java ones above all, can use a proxy but not log in to it.
func newRelay(proxy *url.URL) http.Handler {
	authorization := basicAuthorization(proxy.User)
	plain := &httputil.ReverseProxy{
		Rewrite:   func(r *httputil.ProxyRequest) { r.Out.Host = r.In.Host },
		Transport: &http.Transport{Proxy: http.ProxyURL(proxy)},
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodConnect {
			tunnel(w, r, proxy.Host, authorization)
			return
		}
		if !r.URL.IsAbs() {
			http.Error(w, "this is a proxy", http.StatusBadRequest)
			return
		}
		plain.ServeHTTP(w, r)
	})
}

func basicAuthorization(user *url.Userinfo) string {
	password, _ := user.Password()
	request := http.Request{Header: http.Header{}}
	request.SetBasicAuth(user.Username(), password)
	return request.Header.Get("Authorization")
}

func tunnel(w http.ResponseWriter, r *http.Request, proxy, authorization string) {
	upstream, err := net.DialTimeout("tcp", proxy, 10*time.Second)
	if err != nil {
		http.Error(w, "the gateway is not available", http.StatusBadGateway)
		return
	}
	defer upstream.Close()
	fmt.Fprintf(upstream, "CONNECT %s HTTP/1.1\r\nHost: %s\r\nProxy-Authorization: %s\r\n\r\n", r.Host, r.Host, authorization)
	answers := bufio.NewReader(upstream)
	answer, err := http.ReadResponse(answers, r)
	if err != nil {
		http.Error(w, "the gateway gave no answer", http.StatusBadGateway)
		return
	}
	if answer.StatusCode != http.StatusOK {
		defer answer.Body.Close()
		w.WriteHeader(answer.StatusCode)
		_, _ = io.Copy(w, io.LimitReader(answer.Body, 4096))
		return
	}
	client, buffered, err := http.NewResponseController(w).Hijack()
	if err != nil {
		return
	}
	defer client.Close()
	if _, err := io.WriteString(client, "HTTP/1.1 200 Connection established\r\n\r\n"); err != nil {
		return
	}
	done := make(chan struct{}, 2)
	go pipe(upstream, buffered, done)
	go pipe(client, answers, done)
	<-done
	<-done
}

// pipe copies one direction and passes on that it ended, so that the other can still finish.
func pipe(to net.Conn, from io.Reader, done chan<- struct{}) {
	_, _ = io.Copy(to, from)
	if half, ok := to.(interface{ CloseWrite() error }); ok {
		_ = half.CloseWrite()
	}
	done <- struct{}{}
}
