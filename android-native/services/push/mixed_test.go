package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/testkit"
)

// Whole runs with servers of both languages: a relay, a Watcher, a proxy instead of Tor, a Gateway
// and a server instead of Google. The phone is this test.

// python returns the interpreter with the packages of ../requirements.txt.
func python(t *testing.T) string {
	t.Helper()
	if path := os.Getenv("ECHO_PYTHON"); path != "" {
		return path
	}
	path, err := filepath.Abs("../../.venv/bin/python")
	if err == nil {
		_, err = os.Stat(path)
	}
	if err != nil {
		t.Skip("set ECHO_PYTHON to an interpreter with the packages of requirements.txt")
	}
	return path
}

// background starts something and returns a function that stops it and checks its end.
type background func(t *testing.T)

func runPython(t *testing.T, args ...string) background {
	t.Helper()
	command := exec.Command(python(t), slices.Concat([]string{"testdata/mixed.py"}, args)...)
	var output locked
	command.Stdout, command.Stderr = &output, &output
	if err := command.Start(); err != nil {
		t.Fatal(err)
	}
	ended := false
	stop := func(t *testing.T) {
		if ended {
			return
		}
		ended = true
		command.Process.Signal(syscall.SIGINT)
		timer := time.AfterFunc(10*time.Second, func() { command.Process.Kill() })
		defer timer.Stop()
		command.Wait()
		// An interrupted asyncio.run ends with this exception.
		if text := output.String(); text != "" && !strings.HasSuffix(text, "KeyboardInterrupt\n") {
			t.Errorf("python %s: %s", args[0], text)
		}
	}
	t.Cleanup(func() { stop(t) })
	return stop
}

func runGo(t *testing.T, role func(context.Context, io.Writer) error) background {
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
	transport http.RoundTripper // to Google, for the Gateway in Go
	jitter    string            // of the same Gateway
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

func (c *chain) startWatcher(t *testing.T, language string) background {
	t.Helper()
	address := "http://" + onion + "/v2/push"
	if language == "Python" {
		return runPython(t, "watcher", c.watcher, c.path("db"), c.relay, c.socks,
			c.path("beta-g.public"), c.access, address)
	}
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
	return runGo(t, role.run)
}

func (c *chain) startGateway(t *testing.T, language string) background {
	t.Helper()
	port := strconv.Itoa(c.port)
	var stop background
	if language == "Python" {
		stop = runPython(t, "gateway", c.path("beta-g"), port, c.google.URL, c.access+".public")
	} else {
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
		stop = runGo(t, role.run)
	}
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

func TestMixedServers(t *testing.T) {
	python(t)
	for _, languages := range [][2]string{
		{"Go", "Python"}, {"Python", "Go"}, {"Go", "Go"}, {"Python", "Python"},
	} {
		t.Run(languages[0]+"Watcher"+languages[1]+"Gateway", func(t *testing.T) {
			t.Parallel()
			c := newChain(t)
			c.startGateway(t, languages[1])
			stop := c.startWatcher(t, languages[0])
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

			// The other language goes on with the same database.
			stop(t)
			c.observed(t, false)
			other := map[string]string{"Go": "Python", "Python": "Go"}[languages[0]]
			stop = c.startWatcher(t, other)
			c.observed(t, true)
			c.message(t)
			stop(t)

			// And back again. A code works after a restart too.
			c.observed(t, false)
			c.startWatcher(t, languages[0])
			c.observed(t, true)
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
		})
	}
}

// Files of either version are good for the other one.
func TestMixedFiles(t *testing.T) {
	interpreter := python(t)
	folder := t.TempDir()
	path := func(name string) string { return filepath.Join(folder, name) }
	push := func(args ...string) string {
		t.Helper()
		command := exec.Command(interpreter, slices.Concat([]string{"../push.py"}, args)...)
		text, err := command.CombinedOutput()
		if err != nil {
			t.Fatalf("push.py %v: %v, %s", args, err, text)
		}
		return string(text)
	}
	tools := map[string]func(...string) string{
		"python": push, "go": func(args ...string) string { return good(t, args...) },
	}
	for name, tool := range tools {
		tool("init", "watcher", "Оператор "+name, path(name+"-w"))
		tool("init", "gateway", "Other "+name, path(name+"-g"))
		tool("access", path(name+"-access"))
	}
	for _, args := range [][]string{
		{"tor-gateway", path("python-access.public")},
		{"tor-gateway", path("go-access.public")},
		{"tor-watcher", path("python-access"), onion},
		{"tor-watcher", path("go-access"), onion},
	} {
		if a, b := push(args...), good(t, args...); a != b {
			t.Errorf("%v: %q and %q", args, a, b)
		}
	}
	args := []string{
		"catalog", "--watcher", path("go-w.public"), "--watcher", path("python-w.public"),
		"--gateway", path("python-g.public"), "--gateway", path("go-g.public"),
	}
	for name, tool := range tools {
		text := tool(args...)
		if _, err := common.ParseCatalog([]byte(text)); err != nil {
			t.Errorf("the catalog of %s: %v", name, err)
		}
		file := path(name + ".json")
		if err := os.WriteFile(file, []byte(text), 0o600); err != nil {
			t.Fatal(err)
		}
		if text, err := exec.Command(interpreter, "testdata/mixed.py", "catalog", file).CombinedOutput(); err != nil {
			t.Errorf("Python rejects the catalog of %s: %s", name, text)
		}
	}
	for _, name := range []string{"python", "go"} {
		for _, role := range []string{"w", "g"} {
			keys := read[common.Keys](t, path(name+"-"+role))
			wanted := map[string]string{"w": common.RoleWatcher, "g": common.RoleGateway}[role]
			if keys.Role != wanted {
				t.Errorf("%s-%s is a %s", name, role, keys.Role)
			}
			if _, err := keys.Box(wanted, "test"); err != nil {
				t.Errorf("%s-%s: %v", name, role, err)
			}
			if role == "g" {
				if _, err := keys.SigningKey(); err != nil {
					t.Errorf("%s-%s: %v", name, role, err)
				}
			}
		}
	}
}
