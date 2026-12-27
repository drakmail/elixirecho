package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/testkit"
)

// Whole runs: a relay, a Watcher, a proxy instead of Tor, a Gateway and a server instead of Google.
// The phone is this test.

// background starts something and returns a function that stops it and checks its end.
type background func(t *testing.T)

func inBackground(t *testing.T, role func(context.Context, io.Writer) error) background {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- role(ctx, io.Discard) }()
	ended := false
	stop := func(t *testing.T) {
		if ended {
			return
		}
		ended = true
		cancel()
		select {
		case err := <-done:
			if err != nil {
				t.Error(err)
			}
		case <-time.After(10 * time.Second):
			t.Error("the server does not stop")
		}
	}
	t.Cleanup(func() { stop(t) })
	return stop
}

// chain is everything around the two servers under test.
type chain struct {
	*testkit.Servers
	*setup
	hub       *testkit.Hub
	relay     string
	socks     string
	port      int
	google    *httptest.Server
	transport http.RoundTripper // to Google
	jitter    string            // of the Gateway
	delivered chan string
	tag       string
	wake      [32]byte
	owner     string
	revision  int
}

func newChain(t *testing.T) *chain {
	t.Helper()
	c := &chain{
		setup: newSetup(t), delivered: make(chan string, 100),
		tag: common.Digest(testkit.Bytes(32))[:32], wake: [32]byte(testkit.Bytes(32)),
		owner: common.Encode(testkit.Bytes(32)),
	}
	w, g := read[common.Keys](t, c.watcher), read[common.Keys](t, c.path("beta-g"))
	c.Servers = testkit.Phones(t, &w, &g)
	c.hub, c.relay = testkit.NewHub(t)
	free, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	c.port = free.Addr().(*net.TCPAddr).Port
	free.Close()
	proxy, socks := testkit.NewTor(t, "127.0.0.1:"+strconv.Itoa(c.port))
	c.socks = socks
	t.Cleanup(func() {
		for _, name := range proxy.Names() {
			if name != onion+":80" {
				t.Errorf("the proxy was asked for %s", name)
			}
		}
	})
	auth, err := common.Decode(c.Sub["auth"].(string))
	if err != nil {
		t.Fatal(err)
	}
	c.google = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(r.Body)
		text, err2 := testkit.Decrypt(body, auth, c.Phone)
		if err != nil || err2 != nil || r.URL.Path != "/wp/test" || r.Header.Get("TTL") != "90" ||
			!strings.HasSuffix(r.Header.Get("Authorization"), ", k="+g.Public.VAPID) {
			t.Errorf("a wrong request to Google: %s, %v, %v", r.URL.Path, err, err2)
		}
		w.WriteHeader(http.StatusCreated)
		c.delivered <- strings.TrimRight(string(text), " ")
	}))
	t.Cleanup(c.google.Close)
	c.transport, c.jitter = toGoogle{strings.TrimPrefix(c.google.URL, "http://")}, "0"
	return c
}

type toGoogle struct{ host string }

func (g toGoogle) RoundTrip(r *http.Request) (*http.Response, error) {
	r = r.Clone(r.Context())
	r.URL = &url.URL{Scheme: "http", Host: g.host, Path: r.URL.Path}
	return http.DefaultTransport.RoundTrip(r)
}

func (c *chain) startWatcher(t *testing.T) background {
	t.Helper()
	address := "http://" + onion + "/v2/push"
	a, err := parse([]string{
		c.watcher, "--db", c.path("db"), "--socks", c.socks,
		"--gateway", c.path("beta-g.public"), c.access, address,
	}, []string{"KEYS"}, watcherOptions)
	if err != nil {
		t.Fatal(err)
	}
	role, err := readWatcher(a.plain[0], a)
	if err != nil {
		t.Fatal(err)
	}
	role.relays, role.options.Jitter = []string{c.relay}, 0
	return inBackground(t, role.run)
}

func (c *chain) startGateway(t *testing.T) background {
	t.Helper()
	port := strconv.Itoa(c.port)
	a, err := parse([]string{
		c.path("beta-g"), "--contact", "mailto:tests@example.org", "--port", port,
		"--jitter", c.jitter, "--watcher", c.access + ".public",
	}, []string{"KEYS"}, gatewayOptions)
	if err != nil {
		t.Fatal(err)
	}
	role, err := readGateway(a.plain[0], a)
	if err != nil {
		t.Fatal(err)
	}
	role.google = c.transport
	stop := inBackground(t, role.run)
	testkit.Eventually(t, "a Gateway", 10*time.Second, func() bool {
		conn, err := net.Dial("tcp", "127.0.0.1:"+port)
		if err != nil {
			return false
		}
		conn.Close()
		return true
	})
	return stop
}

func (c *chain) hears(t *testing.T, what string) string {
	t.Helper()
	select {
	case text := <-c.delivered:
		return text
	case <-time.After(15 * time.Second):
		t.Fatalf("the phone does not hear %s", what)
		return ""
	}
}

func (c *chain) command(t *testing.T, fields testkit.Fields) {
	t.Helper()
	c.revision++
	all := testkit.With(testkit.Fields{
		"op": "set", "owner": c.owner, "revision": c.revision, "expires": c.Sub["expires"],
	}, fields)
	c.hub.Publish(testkit.Sign(t, c.W.Public.ID, c.Command(t, all), time.Now(), nil))
}

func (c *chain) observed(t *testing.T, want bool) {
	t.Helper()
	testkit.Eventually(t, "the chat at the relay", 10*time.Second, func() bool {
		return c.hub.Observed(c.tag) == want
	})
	time.Sleep(100 * time.Millisecond) // the end of the stored events comes after the request
}

func (c *chain) message(t *testing.T) {
	t.Helper()
	key := testkit.MemberKey(t, c.wake, testkit.Loud)
	c.hub.Publish(testkit.Sign(t, c.tag, testkit.MLS(1), time.Now(), key))
	if text := c.hears(t, "a message"); text != "echo:v2" {
		t.Errorf("the phone hears %q", text)
	}
}

func TestAWholeRunWithRestarts(t *testing.T) {
	c := newChain(t)
	stopGateway := c.startGateway(t)
	stop := c.startWatcher(t)
	box := c.Grant(t)
	ask := testkit.Fields{
		"tag": c.tag, "gateway": c.G.Public.ID, "box": box, "pace": 120,
		"wake": common.Encode(c.wake[:]),
	}
	c.command(t, ask)
	code, found := strings.CutPrefix(c.hears(t, "a code"), "echo:v2:")
	if !found || len(code) != 30 {
		t.Fatalf("wrong code %q", code)
	}
	c.command(t, testkit.With(ask, testkit.Fields{"code": code}))
	c.observed(t, true)
	c.message(t)

	// Another Watcher goes on with the same database.
	stop(t)
	c.observed(t, false)
	stop = c.startWatcher(t)
	c.observed(t, true)
	c.message(t)
	stop(t)
	stopGateway(t)

	// The same for the Gateway. A code works after a restart too.
	c.observed(t, false)
	c.startGateway(t)
	c.startWatcher(t)
	c.observed(t, true)
	c.message(t)
	lease := strings.Join([]string{
		c.tag, c.G.Public.ID, strconv.FormatInt(c.Sub["expires"].(int64), 10), box,
	}, "|")
	c.command(t, testkit.Fields{"op": "drop", "lease": common.Digest([]byte(lease)), "code": code})
	c.observed(t, false)
	select {
	case text := <-c.delivered:
		t.Errorf("the phone hears %q", text)
	default:
	}
}
