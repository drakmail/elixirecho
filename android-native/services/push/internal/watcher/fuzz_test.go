package watcher

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	"echo/push/internal/common"
	"echo/push/internal/golden"
	"echo/push/internal/testkit"
)

// Everything here comes from strangers. Whatever they send, the Watcher must not panic and must
// keep its limits.

func fuzzed(f *testing.F) (*Watcher, *testkit.Servers) {
	f.Helper()
	s := testkit.NewServers(f)
	options := Defaults()
	options.Capacity, options.MaxLabels, options.MaxGroups, options.MaxGroup = 8, 4, 2, 2
	w, err := New(s.W, memory, []string{s.G.Public.ID}, options)
	if err != nil {
		f.Fatal(err)
	}
	f.Cleanup(func() { w.Close() })
	return w, s
}

func (w *Watcher) sound(t *testing.T) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if len(w.leases) > w.options.Capacity || len(w.chats) > w.options.MaxLabels {
		t.Fatalf("%d subscriptions of %d chats", len(w.leases), len(w.chats))
	}
	count := 0
	for where, c := range w.chats {
		if where != c.label || len(c.groups) == 0 || len(c.groups) > w.options.MaxGroups+1 {
			t.Fatalf("a chat has %d groups", len(c.groups))
		}
		for _, g := range c.groups {
			count += len(g.leases)
			for _, l := range g.leases {
				if w.leases[l.owner] != l || l.group != g || g.chat != c {
					t.Fatal("a lost subscription")
				}
			}
		}
	}
	if count != len(w.leases) {
		t.Fatalf("%d subscriptions in chats, %d in all", count, len(w.leases))
	}
}

func FuzzEvent(f *testing.F) {
	file := golden.Load(f)
	for i, c := range file.Events {
		if i%4 == 0 && len(c.In) < 4000 {
			f.Add([]byte(c.In))
		}
	}
	w, s := fuzzed(f)
	f.Add(testkit.JSON(f, testkit.Sign(f, s.W.Public.ID, "echo-push:2:x", time.Now(), nil)))
	f.Fuzz(func(t *testing.T, data []byte) {
		raw, err := parseEvent(data)
		if err != nil {
			return
		}
		raw.labeled(w.control)
		if e, err := raw.verify(file.Now, nil); err == nil && e.created > file.Now+300 {
			t.Error("an event of the future")
		}
		_ = w.observe(raw, true, nil)
		w.sound(t)
	})
}

func FuzzCommand(f *testing.F) {
	w, s := fuzzed(f)
	expires := time.Now().Unix() + 86400
	owner := common.Encode(testkit.Bytes(32))
	box := s.Grant(f)
	tag := strings.Repeat("a", 32)
	where, err := parseLabel(tag)
	if err != nil {
		f.Fatal(err)
	}
	code := w.code(ownerHash(f, owner), where, s.G.Public.ID, expires, box)
	set := fields{
		"op": "set", "owner": owner, "revision": 1, "expires": expires, "tag": tag, "box": box,
		"gateway": s.G.Public.ID, "wake": owner, "pace": 120,
	}
	f.Add(testkit.JSON(f, set))
	f.Add(testkit.JSON(f, testkit.With(set, fields{"code": code, "revision": 2})))
	f.Add(testkit.JSON(f, fields{
		"op": "drop", "owner": owner, "revision": 3, "expires": expires, "code": code,
		"lease": leaseID(where, s.G.Public.ID, expires, box),
	}))
	f.Fuzz(func(t *testing.T, clear []byte) {
		changed, err := w.execute(clear, true)
		if changed && err != nil {
			t.Error("a failure has changed something")
		}
		w.sound(t)
		if len(w.fresh.items)+w.renewals.items.Len() > maxFresh+maxRenewals {
			t.Error("too many requests wait")
		}
	})
}

func FuzzCommandEnvelope(f *testing.F) {
	w, s := fuzzed(f)
	f.Add(s.Command(f, fields{"op": "set"}))
	f.Add(prefix)
	f.Add(prefix + "AAAA")
	f.Fuzz(func(t *testing.T, body string) {
		if changed, _ := w.command(body, true); changed {
			t.Error("a command without a code has changed something")
		}
	})
}

func FuzzRelayFrame(f *testing.F) {
	w, s := fuzzed(f)
	// A relay that takes everything and says nothing.
	server := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(rw, r, nil)
		if err != nil {
			return
		}
		for {
			_, reader, err := conn.Reader(r.Context())
			if err != nil {
				return
			}
			io.Copy(io.Discard, reader)
		}
	}))
	f.Cleanup(server.Close)
	conn, _, err := websocket.Dial(context.Background(), "ws"+strings.TrimPrefix(server.URL, "http"), nil)
	if err != nil {
		f.Fatal(err)
	}
	f.Cleanup(func() { conn.CloseNow() })
	event := testkit.Sign(f, s.W.Public.ID, "echo-push:2:x", time.Now(), nil)
	for _, frame := range []any{
		[]any{"EVENT", "control", event}, []any{"EVENT", "watch-1", event}, []any{"EOSE", "control"},
		[]any{"EOSE", "watch-1"}, []any{"CLOSED", "control", "auth-required: x"}, []any{"CLOSED", "watch-1"},
		[]any{"AUTH", "challenge"}, []any{"OK", "id", true, ""}, []any{"OK", "id", false}, []any{"NOTICE", "x"},
		[]any{"CLOSED", "control-older-1", ""}, []any{}, map[string]any{}, "x",
	} {
		f.Add(testkit.JSON(f, frame), uint8(3))
	}
	f.Fuzz(func(t *testing.T, frame []byte, state uint8) {
		now := time.Now()
		page := []string{"control", "control-older-1", "", "control"}[state%4]
		x := &session{
			w: w, url: "ws://relay", conn: conn, controlSince: now.Unix() - common.Lease, controlPage: page,
			controlLive: state&4 != 0, controlLimit: controlPage, current: -1, authID: "id",
			topics:  []subscription{{"watch-1", []label{{1}}}},
			retired: []subscription{{"watch-0", []label{{1}, {2}}}},
			live:    map[string]bool{"watch-0": true},
		}
		// The connection works, so an error is a mistake here.
		if _, err := x.frame(t.Context(), frame); err != nil {
			t.Errorf("%q: %v", frame, err)
		}
		if len(x.topics) > 2 || len(x.retired) > 1 {
			t.Errorf("%d and %d subscriptions", len(x.topics), len(x.retired))
		}
		w.sound(t)
	})
}
