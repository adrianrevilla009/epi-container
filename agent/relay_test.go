package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
)

func TestRelayLogsInToTheProxy(t *testing.T) {
	var method, authorization string
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		method, authorization = r.Method, r.Header.Get("Proxy-Authorization")
		http.Error(w, "refused by the gateway", http.StatusForbidden)
	}))
	defer proxy.Close()
	upstream, _ := url.Parse(proxy.URL)
	upstream.User = url.UserPassword("epi", "token")
	relay := httptest.NewServer(newRelay(upstream))
	defer relay.Close()
	relayURL, _ := url.Parse(relay.URL)
	client := http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(relayURL)}}

	response, err := client.Get("http://example.com/")
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(response.Body)
	response.Body.Close()
	if response.StatusCode != http.StatusForbidden || string(body) != "refused by the gateway\n" {
		t.Errorf("got %d %q", response.StatusCode, body)
	}
	const expected = "Basic ZXBpOnRva2Vu"
	if method != http.MethodGet || authorization != expected {
		t.Errorf("the proxy got %s with %q", method, authorization)
	}

	if _, err := client.Get("https://example.com/"); err == nil || err.Error() != `Get "https://example.com/": Forbidden` {
		t.Errorf("expected the refusal, got %v", err)
	}
	if method != http.MethodConnect || authorization != expected {
		t.Errorf("the proxy got %s with %q", method, authorization)
	}
}
