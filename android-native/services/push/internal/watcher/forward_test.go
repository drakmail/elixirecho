package watcher

import (
	"context"
	"encoding/json/v2"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"echo/push/internal/limits"
	"echo/push/internal/testkit"
)

func TestForwardGoesOnlyThroughTheProxy(t *testing.T) {
	// The environment must not lead requests anywhere else.
	for _, name := range []string{"HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy"} {
		t.Setenv(name, "http://127.0.0.1:1")
	}
	const token = "secret-token"
	status, header := http.StatusAccepted, http.Header{}
	var paths []string
	var got map[string]any
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		paths = append(paths, r.Host+r.URL.Path)
		if r.Header.Get("Authorization") != "Bearer "+token || r.Header.Get("Content-Type") != "application/json" {
			t.Errorf("wrong headers %v", r.Header)
		}
		got = nil
		if err := json.UnmarshalRead(r.Body, &got); err != nil {
			t.Error(err)
		}
		for name := range header {
			w.Header().Set(name, header.Get(name))
		}
		w.WriteHeader(status)
	}))
	defer server.Close()
	proxy, socks := testkit.NewTor(t, server.Listener.Addr().String())
	host := "duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion"
	var warnings []string
	links, err := NewLinks(socks, func(text string) { warnings = append(warnings, text) })
	must(t, links, err)
	links.Set(map[string]Destination{"one": {URL: "http://" + host + "/v2/push", Token: token}})
	send := func(code string) error { return links.Forward(t.Context(), "one", "envelope", code) }

	if err := send(""); err != nil {
		t.Fatal(err)
	}
	if string(testkit.JSON(t, got)) != `{"box":"envelope"}` {
		t.Errorf("a signal has %v", got)
	}
	if err := send("code"); err != nil {
		t.Fatal(err)
	}
	if string(testkit.JSON(t, got)) != `{"box":"envelope","code":"code"}` {
		t.Errorf("a confirmation has %v", got)
	}
	header.Set("Retry-After", "77")
	for _, status = range []int{429, 503} {
		var busy *limits.Busy
		if err := send(""); !errors.As(err, &busy) || busy.After != 77*time.Second {
			t.Errorf("status %d: %v", status, err)
		}
	}
	status = 502
	if send("") == nil {
		t.Error("a broken Gateway is not an error")
	}
	if len(warnings) > 0 {
		t.Errorf("warnings %v", warnings)
	}
	// Anything else is reported once, without anything secret. A redirect is not followed.
	header.Set("Location", "http://example.org/stolen")
	before := len(paths)
	for _, status = range []int{302, 307, 401, 200} {
		if err := send("code"); err != nil {
			t.Errorf("status %d: %v", status, err)
		}
	}
	if len(paths) != before+4 {
		t.Errorf("requests to %v", paths[before:])
	}
	if len(warnings) != 1 || warnings[0] != "Gateway one answered HTTP 302" {
		t.Errorf("warnings %q", warnings)
	}
	// The proxy resolves the name.
	for _, name := range proxy.Names() {
		if name != host+":80" {
			t.Errorf("the proxy was asked for %v", name)
		}
	}
	if len(proxy.Names()) == 0 {
		t.Error("the proxy was not used")
	}
}

func TestForwardHasNoFallback(t *testing.T) {
	reached := false
	server := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { reached = true }))
	defer server.Close()
	closed, err := net.Listen("tcp", "127.0.0.1:0")
	must(t, closed, err)
	closed.Close()
	// The server itself can be reached, but Tor cannot.
	links, err := NewLinks("socks5://"+closed.Addr().String(), func(text string) { t.Error(text) })
	must(t, links, err)
	links.Set(map[string]Destination{"one": {URL: server.URL, Token: "token"}})
	var busy *limits.Busy
	if err := links.Forward(t.Context(), "one", "envelope", ""); err == nil || errors.As(err, &busy) {
		t.Errorf("got %v", err)
	}
	if reached {
		t.Error("the Watcher went around the proxy")
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if links.Forward(ctx, "one", "envelope", "") == nil {
		t.Error("a cancelled request has succeeded")
	}
	for _, wrong := range []string{"", "http://127.0.0.1:9050", "socks5://127.0.0.1", "127.0.0.1:9050", "socks4://127.0.0.1:1"} {
		if _, err := NewLinks(wrong, nil); err == nil {
			t.Errorf("%q is accepted", wrong)
		}
	}
	if !strings.HasPrefix(server.URL, "http://127.") {
		t.Error("the test is useless")
	}
}
