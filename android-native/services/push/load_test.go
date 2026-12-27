package main

import (
	"crypto/hmac"
	"crypto/sha256"
	"database/sql"
	"encoding/json/v2"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/lists"
	"echo/push/internal/testkit"
)

// TestLoad measures a Watcher of either language as a separate process. A relay, a proxy and a
// Gateway on this computer replace the network, and nothing goes outside.
//
//	ECHO_PUSH_LOAD=1 go test -run TestLoad -v -timeout 1h .
//
// With ECHO_PUSH_LOAD=container the Go Watcher runs in a Linux container with 256 MB.
func TestLoad(t *testing.T) {
	where := os.Getenv("ECHO_PUSH_LOAD")
	if where == "" {
		t.Skip("set ECHO_PUSH_LOAD=1 to measure")
	}
	languages := []string{"Go", "Python"}
	if where == "container" {
		languages = []string{"container"}
	}
	fmt.Println("| Watcher | subscriptions | events/s | commands/s | median, ms | 99 %, ms | max, ms | memory, MB | peak, MB | CPU, % |")
	for _, c := range []load{
		{}, {subscriptions: 2000}, {subscriptions: 2000, events: 500},
		{subscriptions: 2000, events: 1000, commands: 300},
		{subscriptions: 50000}, {subscriptions: 50000, events: 500},
	} {
		for _, language := range languages {
			t.Run(fmt.Sprintf("%s-%d-%d-%d", language, c.subscriptions, c.events, c.commands),
				func(t *testing.T) { c.measure(t, language) })
		}
	}
}

type load struct {
	subscriptions, events, commands int
}

const (
	loadTime   = 20 * time.Second
	loadProbes = 200 // chats whose message is timed
)

// crowd is a relay with one client. It finds the subscription for a chat at once.
type crowd struct {
	mu   sync.Mutex
	peer *testkit.Peer
	subs map[string]string
}

func (c *crowd) talk(p *testkit.Peer) {
	c.mu.Lock()
	c.peer, c.subs = p, map[string]string{}
	c.mu.Unlock()
	for {
		frame, open := p.Receive()
		if !open {
			return
		}
		if frame.Kind != "REQ" {
			continue
		}
		c.mu.Lock()
		for i := range frame.Rest {
			for _, tag := range frame.Labels(i) {
				c.subs[tag] = frame.Sub
			}
		}
		p.Send("EOSE", frame.Sub)
		c.mu.Unlock()
	}
}

func (c *crowd) send(tag string, event []byte) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if sub, found := c.subs[tag]; found {
		c.peer.Raw(slices.Concat([]byte(`["EVENT","`+sub+`",`), event, []byte("]")))
	}
}

func (c *crowd) size() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return len(c.subs)
}

func (l load) measure(t *testing.T, language string) {
	s := newSetup(t)
	keys, gateway := read[common.Keys](t, s.watcher), read[common.Keys](t, s.path("beta-g"))
	now := time.Now()
	expires := now.Unix() + 10*86400
	wake := [32]byte(testkit.Bytes(32))
	chats := min(5000, l.subscriptions)
	tag := func(i int) string { return fmt.Sprintf("%032x", i+1) }
	places := l.fill(t, s.path("db"), gateway.Public.ID, wake, chats, expires)

	// The Gateway notes when the envelope of a chat arrives.
	var mu sync.Mutex
	started, waits := map[int]time.Time{}, []time.Duration{}
	server := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		at := time.Now()
		var body struct{ Box, Code string }
		if err := json.UnmarshalRead(r.Body, &body, anyCase); err != nil {
			t.Error(err)
		}
		mu.Lock()
		if place, known := places[body.Box]; known {
			if begin, found := started[place]; found {
				waits = append(waits, at.Sub(begin))
			}
		}
		mu.Unlock()
		w.WriteHeader(http.StatusAccepted)
	})}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go server.Serve(listener)
	defer server.Close()
	_, socks := testkit.NewTor(t, listener.Addr().String())
	relay := &crowd{}
	child := startLoaded(t, language, s, testkit.Relay(t, relay.talk), socks)
	testkit.Eventually(t, "all chats at the relay", time.Minute, func() bool {
		return relay.size() == chats+1
	})

	// Everything is signed before the clock starts.
	type timed struct {
		tag  string
		text []byte
	}
	sign := func(tag, content string, loud bool) timed {
		event := testkit.Sign(t, tag, content, time.Now(), nil)
		if loud {
			event = testkit.Sign(t, tag, content, time.Now(), testkit.MemberKey(t, wake, testkit.Loud))
		}
		return timed{tag, testkit.JSON(t, event)}
	}
	parallel := func(count int, make func(int) timed) []timed {
		result := slices.Repeat([]timed{{}}, count)
		var next atomic.Int64
		var tasks sync.WaitGroup
		for range 8 {
			tasks.Go(func() {
				for i := next.Add(1) - 1; int(i) < count; i = next.Add(1) - 1 {
					result[i] = make(int(i))
				}
			})
		}
		tasks.Wait()
		return result
	}
	seconds := int(loadTime / time.Second)
	probes := parallel(min(loadProbes, chats), func(i int) timed { return sign(tag(i), testkit.MLS(1), true) })
	junk := parallel(l.events*seconds, func(i int) timed { return sign(tag(loadProbes+i%50), testkit.MLS(1), false) })
	commands := parallel(l.commands*seconds, func(i int) timed {
		return sign(keys.Public.ID, l.command(t, &keys, &gateway, tag(loadProbes+i%1500), wake, expires), false)
	})
	before := child.usage(t)
	begin := time.Now()
	var tasks sync.WaitGroup
	play := func(items []timed, note bool) {
		tasks.Go(func() {
			for i, item := range items {
				time.Sleep(time.Until(begin.Add(loadTime * time.Duration(i) / time.Duration(len(items)))))
				if note {
					mu.Lock()
					started[i] = time.Now()
					mu.Unlock()
				}
				relay.send(item.tag, item.text)
			}
		})
	}
	play(probes, true)
	play(junk, false)
	play(commands, false)
	tasks.Wait()
	time.Sleep(time.Until(begin.Add(loadTime)))
	after := child.usage(t)
	time.Sleep(2 * time.Second)
	cpu := 100 * (after.cpu - before.cpu).Seconds() / time.Since(begin.Add(2*time.Second)).Seconds()

	child.stop(t)
	if child.container == "" {
		peak := child.command.ProcessState.SysUsage().(*syscall.Rusage).Maxrss
		if runtime.GOOS == "darwin" {
			peak /= 1024 // bytes here, kilobytes elsewhere
		}
		after.peak = float64(peak) / 1024
	}

	mu.Lock()
	defer mu.Unlock()
	slices.Sort(waits)
	if want := len(probes) * max(1, l.subscriptions/max(1, chats)); len(waits) != want {
		t.Errorf("%d signals, want %d", len(waits), want)
	}
	times := "– | – | –"
	if n := len(waits); n > 0 {
		ms := func(d time.Duration) float64 { return float64(d.Microseconds()) / 1000 }
		times = fmt.Sprintf("%.1f | %.1f | %.1f", ms(waits[n/2]), ms(waits[n*99/100]), ms(waits[n-1]))
	}
	fmt.Printf("| %s | %d | %d | %d | %s | %.0f | %.0f | %.0f |\n", language,
		l.subscriptions, l.events, l.commands, times, after.memory, after.peak, cpu)
	if child.container == "" {
		if all, want := l.count(t, s.path("db")), l.subscriptions+len(commands); all != want {
			t.Errorf("%d subscriptions, want %d", all, want)
		}
	}
}

func openDB(t *testing.T, path string) *sql.DB {
	t.Helper()
	db, err := sql.Open("sqlite", (&url.URL{Scheme: "file", Path: path}).String())
	if err != nil {
		t.Fatal(err)
	}
	return db
}

func (l load) count(t *testing.T, path string) (all int) {
	t.Helper()
	db := openDB(t, path)
	defer db.Close()
	if err := db.QueryRow("SELECT count(*) FROM phones WHERE label IS NOT NULL").Scan(&all); err != nil {
		t.Fatal(err)
	}
	return all
}

// fill writes subscriptions as if they were confirmed. It returns the chat of each envelope.
func (l load) fill(
	t *testing.T, path, gateway string, wake [32]byte, chats int, expires int64,
) map[string]int {
	t.Helper()
	db := openDB(t, path)
	defer db.Close()
	places := map[string]int{}
	tx, err := db.Begin()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := tx.Exec(`CREATE TABLE phones (
		owner TEXT PRIMARY KEY, revision INTEGER NOT NULL, expiry INTEGER NOT NULL,
		label TEXT, gateway TEXT, box TEXT, wake BLOB, pace INTEGER)`); err != nil {
		t.Fatal(err)
	}
	for i := range l.subscriptions {
		box := common.Encode(testkit.Bytes(520)) // as large as the ones of Echo
		places[box] = i % chats
		if _, err := tx.Exec("INSERT INTO phones VALUES (?,?,?,?,?,?,?,?)",
			common.Digest(testkit.Bytes(32)), 1, expires, fmt.Sprintf("%032x", i%chats+1), gateway,
			box, wake[:], 120); err != nil {
			t.Fatal(err)
		}
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}
	return places
}

// command is a new subscription with the code that the Watcher would have sent.
func (l load) command(
	t *testing.T, w, g *common.Keys, tag string, wake [32]byte, expires int64,
) string {
	owner, box := testkit.Bytes(32), common.Encode(testkit.Bytes(520))
	lease := common.Digest(fmt.Appendf(nil, "%s|%s|%d|%s", tag, g.Public.ID, expires, box))
	secret := sha256.Sum256([]byte("echo/push/v2/code|" + w.Secret))
	mac := hmac.New(sha256.New, secret[:])
	mac.Write([]byte(common.Digest(owner) + "|" + lease))
	name := sha256.Sum256([]byte(box))
	return testkit.Prefix + testkit.Seal(t, w.Public, testkit.Fields{
		"op": "set", "owner": common.Encode(owner), "revision": 1, "expires": expires, "tag": tag,
		"gateway": g.Public.ID, "box": box, "wake": common.Encode(wake[:]), "pace": 120,
		"code": common.Encode(append(name[:6:6], mac.Sum(nil)[:16]...)),
	}, testkit.LeaseContext)
}

type cost struct {
	memory, peak float64 // MB
	cpu          time.Duration
}

type loaded struct {
	command   *exec.Cmd
	container string
	once      sync.Once
}

func startLoaded(t *testing.T, language string, s *setup, relay, socks string) *loaded {
	t.Helper()
	address := "http://" + onion + "/v2/push"
	l := &loaded{}
	flags := func(folder, database, socks string) []string {
		return []string{
			"watcher", filepath.Join(folder, "alpha-w"), "--db", database, "--socks", socks,
			"--gateway", filepath.Join(folder, "beta-g.public"), filepath.Join(folder, "alpha-at-beta"), address,
		}
	}
	switch language {
	case "Go":
		l.command = program(t, flags(s.folder, s.path("db"), socks)...)
		l.command.Env = append(l.command.Env, "ECHO_PUSH_TEST_RELAY="+relay)
	case "Python":
		l.command = exec.Command(python(t), "testdata/mixed.py", "watcher", s.watcher, s.path("db"), relay,
			socks, s.path("beta-g.public"), s.access, address)
	case "container":
		binary := s.path("program")
		build := exec.Command("go", "test", "-c", "-o", binary, ".")
		build.Env = append(os.Environ(), "GOOS=linux", "CGO_ENABLED=0")
		if text, err := build.CombinedOutput(); err != nil {
			t.Fatalf("%v: %s", err, text)
		}
		l.container = "echo-push-load-" + strconv.Itoa(os.Getpid())
		outside := func(url string) string { return strings.Replace(url, "127.0.0.1", "host.docker.internal", 1) }
		// The database is on the disk of the container, like on a server.
		script := `cp /data/db /tmp/db && exec /data/program "$@"`
		l.command = exec.Command("docker", slices.Concat([]string{
			"run", "--rm", "--pull=never", "--name", l.container, "--memory=256m", "--memory-swap=256m",
			"-v", s.folder + ":/data:ro", "-e", "ECHO_PUSH_TEST_PROGRAM=1",
			"-e", "ECHO_PUSH_TEST_RELAY=" + outside(relay), "debian:bookworm-slim", "sh", "-c", script, "sh",
		}, flags("/data", "/tmp/db", outside(socks)))...)
	}
	if language != "Python" { // an interrupted asyncio.run is not quiet
		l.command.Stdout, l.command.Stderr = os.Stderr, os.Stderr
	}
	if err := l.command.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.stop(t) })
	return l
}

func (l *loaded) stop(t *testing.T) {
	l.once.Do(func() {
		if l.container != "" {
			exec.Command("docker", "stop", l.container).Run()
		} else {
			l.command.Process.Signal(syscall.SIGINT)
		}
		l.command.Wait()
	})
}

// usage is what the system says about the process.
func (l *loaded) usage(t *testing.T) (u cost) {
	t.Helper()
	run := func(name string, args ...string) []string {
		text, err := exec.Command(name, args...).Output()
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		return strings.Fields(string(text))
	}
	number := func(text string) float64 {
		value, err := strconv.ParseFloat(text, 64)
		if err != nil {
			t.Fatal(err)
		}
		return value
	}
	if l.container != "" {
		// Resident memory, its peak, and the time of the processor in ticks of 10 ms.
		f := run("docker", "exec", l.container, "sh", "-c",
			"grep -E 'VmRSS|VmHWM' /proc/1/status | sort -r; cut -d' ' -f14,15 /proc/1/stat")
		u.memory, u.peak = number(f[1])/1024, number(f[4])/1024
		u.cpu = time.Duration(number(f[6])+number(f[7])) * 10 * time.Millisecond
		return u
	}
	f := run("ps", "-o", "rss=,time=", "-p", strconv.Itoa(l.command.Process.Pid))
	u.memory = number(f[0]) / 1024
	for _, part := range strings.Split(f[1], ":") {
		u.cpu = u.cpu*60 + time.Duration(number(part)*float64(time.Second))
	}
	return u
}

// TestLoadOfPeers measures a server with both roles and the largest list of others:
//
//	ECHO_PUSH_LOAD=1 go test -run TestLoadOfPeers -v .
func TestLoadOfPeers(t *testing.T) {
	if os.Getenv("ECHO_PUSH_LOAD") != "1" {
		t.Skip("set ECHO_PUSH_LOAD=1 to measure")
	}
	fmt.Println("| others of each kind | list, KB | check of the list, ms | start, ms | memory, MB | CPU of the first 30 s, s |")
	for _, others := range []int{1, 20, 63} {
		t.Run(strconv.Itoa(others), func(t *testing.T) { measurePeers(t, others) })
	}
}

func measurePeers(t *testing.T, others int) {
	n := newNetwork(t)
	path := filepath.Join(t.TempDir(), "server")
	good(t, "create", path, "both", "Alpha")
	f, err := openFolder(path)
	if err != nil {
		t.Fatal(err)
	}
	own, sending := f.entries("")
	list := &lists.List{Watchers: []lists.Watcher{*own}, Gateways: []lists.Gateway{*sending}}
	var tokens []string
	for i := range others {
		other := filepath.Join(t.TempDir(), "other")
		good(t, "create", other, "both", fmt.Sprintf("Operator %d with a longer name", i))
		o, err := openFolder(other)
		if err != nil {
			t.Fatal(err)
		}
		w, g := o.entries("")
		list.Watchers, list.Gateways = append(list.Watchers, *w), append(list.Gateways, *g)
		token, err := common.Token(o.watcher.link.Agree, o.watcher.party(), f.gateway.party())
		if err != nil {
			t.Fatal(err)
		}
		tokens = append(tokens, token)
	}
	text, err := json.Marshal(list)
	if err != nil {
		t.Fatal(err)
	}
	file, err := lists.Servers.Sign(n.key, 1, text)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(f.file(listFile), file, 0o600); err != nil {
		t.Fatal(err)
	}
	begin := time.Now()
	for range 10 {
		opened, _, err := lists.OpenServers(file, n.remote.Keys)
		if err == nil {
			_, err = f.peers(opened, false)
		}
		if err != nil {
			t.Fatal(err)
		}
	}
	checked := time.Since(begin) / 10

	// Every Gateway is this one.
	server := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusBadRequest)
	})}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go server.Serve(listener)
	defer server.Close()
	_, socks := testkit.NewTor(t, listener.Addr().String())
	port := strconv.Itoa(freePort(t))
	remote := write(t, filepath.Join(t.TempDir(), "remote.json"), n.remote)
	l := &loaded{command: program(t, "run", path, "--contact", "mailto:tests@example.org", "--port", port,
		"--relay", "wss://127.0.0.1:1", "--socks", socks, "--lists", remote)}
	begin = time.Now()
	if err := l.command.Start(); err != nil {
		t.Fatal(err)
	}
	defer l.stop(t)
	testkit.Eventually(t, "a start", 20*time.Second, func() bool {
		_, err := os.Stat(f.file(statusFile))
		return err == nil
	})
	started := time.Since(begin)
	for _, token := range tokens {
		request, err := http.NewRequest("POST", "http://127.0.0.1:"+port+"/v2/push", strings.NewReader("{}"))
		if err != nil {
			t.Fatal(err)
		}
		request.Header.Set("Authorization", "Bearer "+token)
		request.Header.Set("Content-Type", "application/json")
		reply, err := http.DefaultClient.Do(request)
		if err != nil || reply.StatusCode != 400 {
			t.Fatalf("%v, %v", reply, err)
		}
		reply.Body.Close()
	}
	time.Sleep(time.Until(begin.Add(30 * time.Second)))
	testkit.Eventually(t, "all peers", 40*time.Second, func() bool {
		status := good(t, "status", path)
		return strings.Count(status, fmt.Sprintf("%d of %d work", others, others)) == 2
	})
	u := l.usage(t)
	fmt.Printf("| %d | %.1f | %.1f | %d | %.0f | %.2f |\n", others, float64(len(file))/1024,
		float64(checked.Microseconds())/1000, started.Milliseconds(), u.memory, u.cpu.Seconds())
}
