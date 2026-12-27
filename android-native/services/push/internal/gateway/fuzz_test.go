package gateway

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"echo/push/internal/common"
	"echo/push/internal/golden"
	"echo/push/internal/testkit"
)

func fuzzed(f *testing.F) (*Gateway, *testkit.Servers) {
	f.Helper()
	s := testkit.NewServers(f)
	g, err := New(s.G, func(context.Context, *Subscription, string) error { return nil }, 0, 5)
	if err != nil {
		f.Fatal(err)
	}
	f.Cleanup(g.Close)
	return g, s
}

// A Watcher can send anything.
func FuzzRequest(f *testing.F) {
	g, s := fuzzed(f)
	private, public, err := common.NewAccess()
	if err != nil {
		f.Fatal(err)
	}
	server, err := NewServer(g, map[string]string{public.Token: "one"})
	if err != nil {
		f.Fatal(err)
	}
	f.Add(string(testkit.JSON(f, fields{"box": s.Grant(f)})), "application/json")
	f.Add(string(testkit.JSON(f, fields{"box": s.Grant(f), "code": someCode})), "application/json")
	file := golden.Load(f)
	for _, value := range file.HTTP.Cases {
		var c struct{ Body string }
		file.Read(f, value, &c)
		if len(c.Body) < 200 {
			f.Add(c.Body, "application/json; charset=utf-8")
		}
	}
	f.Fuzz(func(t *testing.T, body, kind string) {
		request := httptest.NewRequest("POST", "/v2/push", strings.NewReader(body))
		request.Header.Set("Authorization", "Bearer "+private.Token)
		request.Header.Set("Content-Type", kind)
		reply := httptest.NewRecorder()
		server.ServeHTTP(reply, request)
		switch reply.Code {
		case http.StatusAccepted, http.StatusBadRequest, http.StatusTooManyRequests,
			http.StatusRequestEntityTooLarge:
		default:
			t.Errorf("%q: %d", body, reply.Code)
		}
		if reply.Body.Len() > 0 {
			t.Errorf("%q: the answer is %q", body, reply.Body)
		}
	})
}

// A phone can put anything into an envelope.
func FuzzSubscription(f *testing.F) {
	g, s := fuzzed(f)
	f.Add(testkit.JSON(f, s.Sub))
	f.Add(testkit.JSON(f, testkit.With(s.Sub, fields{"expires": "5"})))
	f.Fuzz(func(t *testing.T, clear []byte) {
		sub, err := g.read(clear)
		if err != nil {
			return
		}
		if !strings.HasPrefix(sub.Endpoint, "https://fcm.googleapis.com/") || strings.ContainsAny(sub.Endpoint, "?#@\\% \n") {
			t.Errorf("a request would go to %q", sub.Endpoint)
		}
		if body, err := encryptedSignal(sub, someCode); err != nil || len(body) != 86+64+17 {
			t.Errorf("%d bytes, %v", len(body), err)
		}
	})
}
