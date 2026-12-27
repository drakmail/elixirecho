package watcher

import (
	"context"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"slices"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/testkit"
)

// others makes a phone with another Gateway.
func (x *world) others(gateway common.Public) fields {
	return fields{"owner": owner(), "gateway": gateway.ID, "box": x.Grant(x.t, fields{"gateway": gateway.ID})}
}

func newGateway(t *testing.T, operator string) common.Public {
	t.Helper()
	keys, err := common.NewKeys(common.RoleGateway, operator)
	return must(t, keys, err).Public
}

func connect(t *testing.T, w *Watcher, ids ...string) {
	t.Helper()
	if err := w.Connect(ids); err != nil {
		t.Fatal(err)
	}
}

func TestSubscriptionsWaitForAGatewayThatIsGone(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t, func(o *Options) { o.Jitter = 5 * time.Second })
		x.watch.Close()
		path := filepath.Join(t.TempDir(), "db")
		w := x.newWatcher(path, func(o *Options) { o.Jitter = 5 * time.Second })
		x.watch = w
		second := newGateway(t, "Gamma")
		other := x.others(second)
		rejects(t, w, x.request(1, other))
		connect(t, w, x.gid, second.ID)
		accepts(t, w, x.request(1))
		accepts(t, w, x.request(1, other))

		// Both have a signal on its way when one Gateway leaves.
		w.observeNow(t, x)
		connect(t, w, second.ID)
		isDue(t, due(w, time.Minute), other["box"].(string))
		if got := w.Counts(); got.Subscriptions != 2 || got.Unreachable != 1 || got.Chats != 1 {
			t.Errorf("counts %+v", got)
		}
		time.Sleep(time.Hour)
		w.observeNow(t, x)
		isDue(t, due(w, time.Minute), other["box"].(string))
		// No phone can choose it any more, but one that wants to leave can.
		rejects(t, w, x.request(2, fields{"owner": owner()}))

		// The Gateway comes back, here after a restart. Its subscriptions were never lost.
		if err := w.Close(); err != nil {
			t.Fatal(err)
		}
		options := Defaults()
		options.Jitter = 0
		w, err := New(x.W, path, []string{second.ID}, options)
		must(t, w, err)
		defer w.Close()
		x.watch = w
		connect(t, w, x.gid, second.ID)
		time.Sleep(time.Hour)
		w.observeNow(t, x)
		got := due(w, time.Minute)
		slices.Sort(got)
		want := []string{x.box, other["box"].(string)}
		slices.Sort(want)
		isDue(t, got, want...)
		connect(t, w)
		accepts(t, w, x.drop(2))
		if got := w.Counts(); got.Subscriptions != 1 || got.Unreachable != 1 {
			t.Errorf("counts %+v", got)
		}
		if err := w.Connect([]string{"wrong"}); err == nil {
			t.Error("a wrong id is accepted")
		}
	})
}

// observeNow is a new message in the chat of the phone.
func (w *Watcher) observeNow(t *testing.T, x *world) {
	t.Helper()
	sees(t, w, x.event(x.tag, nil), true)
}

func TestNewGatewaysGetSignalsWithoutARestart(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		var mu sync.Mutex
		sent := map[string]int{}
		ctx, cancel := context.WithCancel(t.Context())
		ended := make(chan error, 1)
		go func() {
			ended <- x.watch.Run(ctx, nil, func(_ context.Context, id, _, code string) error {
				mu.Lock()
				defer mu.Unlock()
				if code == "" {
					sent[id]++
				}
				return nil
			})
		}()
		count := func(id string) int {
			time.Sleep(time.Minute)
			synctest.Wait()
			mu.Lock()
			defer mu.Unlock()
			got := sent[id]
			clear(sent)
			return got
		}
		synctest.Wait()
		accepts(t, x.watch, x.request(1))
		second := newGateway(t, "Gamma")
		for range 3 {
			connect(t, x.watch, x.gid, second.ID)
			accepts(t, x.watch, x.request(time.Now().UnixNano(), x.others(second)))
			x.watch.observeNow(t, x)
			if got := count(second.ID); got == 0 {
				t.Error("the new Gateway gets nothing")
			}
			connect(t, x.watch, x.gid)
			x.watch.observeNow(t, x)
			if got := count(second.ID); got != 0 {
				t.Error("a Gateway that left still gets signals")
			}
		}
		x.watch.observeNow(t, x)
		if got := count(x.gid); got != 1 {
			t.Errorf("the other Gateway gets %d signals", got)
		}
		cancel()
		if err := <-ended; err != nil {
			t.Error(err)
		}
	})
}

func TestAWatcherNoticesASilentGateway(t *testing.T) {
	status := map[string]int{"/good": 400, "/stranger": 401, "/busy": 429}
	var mu sync.Mutex
	asked := map[string]int{}
	synctest.Test(t, func(t *testing.T) {
		pipes := testkit.NewPipes()
		server := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			mu.Lock()
			defer mu.Unlock()
			asked[r.URL.Path]++
			body := make([]byte, 9)
			if n, _ := r.Body.Read(body); string(body[:n]) != "{}" {
				t.Errorf("a question has the text %q", body[:n])
			}
			w.WriteHeader(status[r.URL.Path])
		})}
		go server.Serve(pipes)
		transport := &http.Transport{DialContext: pipes.Dial}
		defer func() {
			server.Close()
			transport.CloseIdleConnections()
		}()
		links, err := NewLinks("socks5://127.0.0.1:1", func(text string) { t.Error(text) })
		must(t, links, err)
		links.client.Transport = transport
		gateways := map[string]Destination{}
		for path := range status {
			gateways[path] = Destination{URL: "http://gateway" + path, Token: "token"}
		}
		links.Set(gateways)
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		go links.Watch(ctx)
		time.Sleep(10 * time.Hour)
		synctest.Wait()
		mu.Lock()
		if n := asked["/good"]; n < 6 || n > 11 {
			t.Errorf("a quiet Gateway is asked %d times in ten hours", n)
		}
		if n := asked["/stranger"]; n < 30 || n > 61 {
			t.Errorf("a Gateway that refuses is asked %d times in ten hours", n)
		}
		mu.Unlock()
		health := links.Health()
		if h := health["/good"]; h.Refused != 0 || h.Failures != 0 || time.Since(h.Answered) > 2*time.Hour {
			t.Errorf("a good Gateway: %+v", h)
		}
		if h := health["/busy"]; h.Refused != 0 || h.Answered.IsZero() {
			t.Errorf("a busy Gateway: %+v", h)
		}
		if h := health["/stranger"]; h.Refused != 401 || !h.Answered.IsZero() {
			t.Errorf("a Gateway that refuses: %+v", h)
		}
		// What is known about the others stays. A new address starts anew.
		gateways["/stranger"] = Destination{URL: "http://gateway/good", Token: "token"}
		delete(gateways, "/busy")
		links.Set(gateways)
		if h := links.Health(); len(h) != 2 || h["/good"].Answered.IsZero() || h["/stranger"].Refused != 0 {
			t.Errorf("after a change: %+v", h)
		}
		if _, err := links.Ask(ctx, "/busy"); err == nil {
			t.Error("a Gateway that left is asked")
		}
		if err := links.Forward(ctx, "/busy", "box", ""); err != nil {
			t.Error(err)
		}
	})
}

func TestARequestInFlightSurvivesAChange(t *testing.T) {
	arrived, release := make(chan struct{}), make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		close(arrived)
		<-release
		w.WriteHeader(202)
	}))
	defer server.Close()
	_, socks := testkit.NewTor(t, server.Listener.Addr().String())
	links, err := NewLinks(socks, func(text string) { t.Error(text) })
	must(t, links, err)
	one := Destination{URL: "http://one.test/v2/push", Token: "1"}
	links.Set(map[string]Destination{"one": one})
	result := make(chan error, 1)
	go func() { result <- links.Forward(t.Context(), "one", "box", "") }()
	<-arrived
	links.Set(map[string]Destination{"one": one, "two": {URL: "http://two.test/v2/push", Token: "2"}})
	close(release)
	if err := <-result; err != nil {
		t.Error(err)
	}
	if h := links.Health()["one"]; h.Answered.IsZero() {
		t.Error("the answer is lost")
	}
}

func TestCountsSayNothingAboutChats(t *testing.T) {
	x := newWorld(t)
	accepts(t, x.watch, x.request(1))
	x.watch.mu.Lock()
	x.watch.synced["wss://relay.test"] = true
	x.watch.refused["wss://relay.test"] = 3
	x.watch.mu.Unlock()
	c := x.watch.Counts()
	if c.Relays["wss://relay.test"] != (RelayHealth{true, 3}) || c.Chats != 1 || c.Waiting != 0 {
		t.Errorf("counts %+v", c)
	}
}
