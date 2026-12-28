package main

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"math/rand/v2"
	"net/http"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/lists"
	"echo/push/internal/owner"
	"echo/push/internal/testkit"
)

// network has many servers in one process, a stand-in for Tor for each of them, a relay, two sites
// with the public list and the owner of this list. Nothing goes outside.
type network struct {
	t       *testing.T
	onions  *testkit.Onions
	hub     *testkit.Hub
	relay   string
	source  *owner.Source
	key     ed25519.PrivateKey
	backup  ed25519.PrivateKey
	remote  *lists.Remote
	now     time.Time
	servers []*node

	mu     sync.Mutex
	sites  map[string][]byte
	phones map[string]*phone // by the path of the address at Google
}

func newNetwork(t *testing.T) *network {
	t.Helper()
	n := &network{
		t: t, onions: testkit.NewOnions(t), source: &owner.Source{Format: "echo-push-source 1"},
		now: time.Now(), sites: map[string][]byte{}, phones: map[string]*phone{},
	}
	n.hub, n.relay = testkit.NewHub(t)
	for _, key := range []*ed25519.PrivateKey{&n.key, &n.backup} {
		_, fresh, err := ed25519.GenerateKey(nil)
		if err != nil {
			t.Fatal(err)
		}
		*key = fresh
	}
	n.remote = &lists.Remote{
		Addresses: []string{"https://one.example.org/servers", "https://two.example.org/servers"},
		Keys:      []string{owner.PublicKey(n.key), owner.PublicKey(n.backup)},
	}
	return n
}

// RoundTrip is what the two sites with the list and Google answer.
func (n *network) RoundTrip(r *http.Request) (*http.Response, error) {
	answer := func(status int, body []byte) (*http.Response, error) {
		return &http.Response{StatusCode: status, Header: http.Header{}, Body: io.NopCloser(bytes.NewReader(body)), Request: r}, nil
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	if r.URL.Host != "fcm.googleapis.com" {
		file, found := n.sites[r.URL.String()]
		if !found {
			return nil, errors.New("this site is down")
		}
		return answer(200, file)
	}
	p := n.phones[r.URL.Path]
	body, err := io.ReadAll(r.Body)
	if p == nil || err != nil {
		n.t.Errorf("a wrong request to Google: %s, %v", r.URL.Path, err)
		return answer(404, nil)
	}
	auth, err := common.Decode(p.Sub["auth"].(string))
	if err != nil {
		n.t.Error(err)
	}
	text, err := testkit.Decrypt(body, auth, p.Phone)
	if err != nil {
		n.t.Error(err)
	}
	p.heard <- strings.TrimRight(string(text), " ")
	return answer(201, nil)
}

// node is one server of the network.
type node struct {
	*server
	onion *testkit.Onion
	stop  func()
}

func (n *network) create(kind, operator string) *node {
	n.t.Helper()
	path := filepath.Join(n.t.TempDir(), "server")
	if err := createFolder(path, kind, operator); err != nil {
		n.t.Fatal(err)
	}
	return n.open(path)
}

func (n *network) open(path string) *node {
	n.t.Helper()
	onion, socks := n.onions.Listen(filepath.Join(path, torFolder))
	args := []string{path, "--socks", socks, "--port", strconv.Itoa(freePort(n.t))}
	f, err := openFolder(path)
	if err != nil {
		n.t.Fatal(err)
	}
	if f.gateway != nil {
		args = append(args, "--contact", "mailto:tests@example.org", "--jitter", "0")
	}
	a, err := parse(args, []string{"FOLDER"}, runOptions)
	if err != nil {
		n.t.Fatal(err)
	}
	s, err := readServer(path, a, io.Discard)
	if err != nil {
		n.t.Fatal(err)
	}
	s.remote, s.fetch = n.remote, n
	if s.watching != nil {
		s.watching.relays, s.watching.options.Jitter = []string{n.relay}, 0
	}
	if s.sending != nil {
		s.sending.google = n
	}
	return &node{server: s, onion: onion}
}

func (n *network) start(x *node) {
	n.t.Helper()
	x.onion.Start()
	ctx, cancel := context.WithCancel(context.Background())
	ended := make(chan error, 1)
	go func() { ended <- x.run(ctx) }()
	x.stop = sync.OnceFunc(func() {
		cancel()
		if err := <-ended; err != nil {
			n.t.Errorf("%s: %v", x.operator, err)
		}
	})
	n.t.Cleanup(func() { x.stop() })
	testkit.Eventually(n.t, "a start", 20*time.Second, func() bool {
		x.mu.Lock()
		defer x.mu.Unlock()
		return x.names != nil && x.follower.State().Failures+boolean(x.follower.State().Known) > 0
	})
	n.servers = append(n.servers, x)
}

func boolean(is bool) int {
	if is {
		return 1
	}
	return 0
}

// joins sends the request of a server to the owner.
func (n *network) joins(action string, x *node, options ...string) {
	n.t.Helper()
	var message bytes.Buffer
	a, err := parse(append([]string{x.path}, options...), []string{"FOLDER"}, map[string]option{"replaces": {values: 1}})
	if err == nil {
		err = printRequests(&message, x.path, action, a)
	}
	if err != nil {
		n.t.Fatal(err)
	}
	requests, err := lists.ReadRequests("Hello, here is my server:\n\n" + message.String())
	if err == nil {
		_, err = n.source.Add(requests, owner.Answers{}, n.now)
	}
	if err != nil {
		n.t.Fatal(err)
	}
}

// sign returns the new list for servers, or nil if nothing has changed.
func (n *network) sign(key ed25519.PrivateKey, o owner.Options) []byte {
	n.t.Helper()
	return n.signBoth(key, o)[lists.Servers]
}

var firstVersions = owner.Options{Versions: map[string]int64{"servers": 1, "phones": 1}}

// publish changes both sites, and all servers look at once and not after some hours.
func (n *network) publish(one, two []byte, good bool) {
	n.t.Helper()
	n.mu.Lock()
	n.sites[n.remote.Addresses[0]], n.sites[n.remote.Addresses[1]] = one, two
	n.mu.Unlock()
	var tasks sync.WaitGroup
	for _, x := range n.servers {
		tasks.Go(func() {
			if err := x.follower.Check(context.Background()); (err == nil) != good {
				n.t.Errorf("%s: %v", x.operator, err)
			}
		})
	}
	tasks.Wait()
}

// settled waits until every Watcher reaches every Gateway of the others.
func (n *network) settled(working ...*node) {
	n.t.Helper()
	gateways := 0
	for _, x := range working {
		if x.sending != nil {
			gateways++
		}
	}
	for _, x := range working {
		if x.watching == nil {
			continue
		}
		want := gateways
		if x.sending != nil {
			want--
		}
		testkit.Eventually(n.t, "all Gateways of "+x.operator, 30*time.Second, func() bool {
			good := 0
			for id, health := range x.links.Health() {
				if health.Failures > 0 || health.Refused > 0 || health.Answered.IsZero() {
					x.links.Ask(context.Background(), id)
				} else {
					good++
				}
			}
			return good >= want
		})
	}
}

// phone has a subscription at one pair of servers.
type phone struct {
	*testkit.Servers
	n          *network
	name       string
	tag, owner string
	ask        testkit.Fields
	heard      chan string
}

func (n *network) phone(w, g *node) *phone {
	n.t.Helper()
	p := &phone{
		Servers: testkit.Phones(n.t, w.watcher.keys, g.gateway.keys), n: n,
		name: w.operator + " and " + g.operator,
		tag:  common.Digest(testkit.Bytes(32))[:32], owner: common.Encode(testkit.Bytes(32)),
		heard: make(chan string, 9),
	}
	n.mu.Lock()
	path := fmt.Sprintf("/wp/phone-%d", len(n.phones))
	n.phones[path] = p
	n.mu.Unlock()
	p.Sub["endpoint"] = "https://fcm.googleapis.com" + path
	p.ask = testkit.Fields{
		"op": "set", "owner": p.owner, "expires": p.Sub["expires"], "tag": p.tag, "gateway": p.G.Public.ID,
		"box": p.Grant(n.t), "wake": common.Encode(testkit.Bytes(32)), "pace": 120,
	}
	return p
}

func (p *phone) send(revision int, more testkit.Fields) {
	fields := testkit.With(p.ask, testkit.Fields{"revision": revision}, more)
	p.n.hub.Publish(testkit.Sign(p.n.t, p.W.Public.ID, p.Command(p.n.t, fields), time.Now(), nil))
}

func (p *phone) hears(limit time.Duration) string {
	select {
	case text := <-p.heard:
		return text
	case <-time.After(limit):
		return ""
	}
}

func (p *phone) subscribe() {
	p.n.t.Helper()
	p.send(1, nil)
	code, found := strings.CutPrefix(p.hears(30*time.Second), "echo:v2:")
	if !found {
		p.n.t.Errorf("%s: no code", p.name)
		return
	}
	p.send(2, testkit.Fields{"code": code})
	testkit.Eventually(p.n.t, "the chat of "+p.name, 20*time.Second, func() bool { return p.n.hub.Observed(p.tag) })
}

// message is something new in the chat.
func (p *phone) message() {
	p.n.hub.Publish(testkit.Sign(p.n.t, p.tag, testkit.MLS(1), time.Now(), nil))
}

func (p *phone) notified() {
	p.n.t.Helper()
	if text := p.hears(20 * time.Second); text != "echo:v2" {
		p.n.t.Errorf("%s: the phone hears %q", p.name, text)
	}
}

func (n *network) everybody(phones []*phone, do func(*phone)) {
	var tasks sync.WaitGroup
	for _, p := range phones {
		tasks.Go(func() { do(p) })
	}
	tasks.Wait()
}

// TestManyServersChangeWithoutARestart has 20 Watchers and 20 Gateways. While the public list
// changes, signals between the servers that stay must go on.
func TestManyServersChangeWithoutARestart(t *testing.T) {
	n := newNetwork(t)
	var watchers, gateways []*node
	add := func(kind, operator string) *node {
		x := n.create(kind, operator)
		if kind != "gateway" {
			watchers = append(watchers, x)
		}
		if kind != "watcher" {
			gateways = append(gateways, x)
		}
		return x
	}
	var all []*node
	for i := range 10 {
		all = append(all, add("both", fmt.Sprint("Both ", i)), add("watcher", fmt.Sprint("Watcher ", i)),
			add("gateway", fmt.Sprint("Gateway ", i)))
	}
	for _, x := range all {
		n.joins(lists.Join, x)
	}
	first := n.sign(n.key, firstVersions)
	n.mu.Lock()
	n.sites[n.remote.Addresses[0]], n.sites[n.remote.Addresses[1]] = first, first
	n.mu.Unlock()
	for _, x := range all {
		n.start(x)
	}
	n.settled(all...)

	// The leaving server and the one with a new key have no part in the pairs that must not notice
	// anything.
	leaving, renewed := all[0], all[2] // both roles, a Gateway
	const steps = 7
	rows := make([][]*phone, steps)
	for i, w := range watchers {
		if w == leaving {
			continue
		}
		g := gateways[(i+5)%len(gateways)]
		if g == leaving || g == renewed || g == w {
			g = gateways[(i+8)%len(gateways)]
		}
		for step := range rows {
			rows[step] = append(rows[step], n.phone(w, g))
		}
	}
	var everyone []*phone
	for _, row := range rows {
		everyone = append(everyone, row...)
	}
	affected := []*phone{n.phone(watchers[3], leaving), n.phone(leaving, gateways[4]), n.phone(watchers[4], renewed)}
	n.everybody(append(everyone, affected...), (*phone).subscribe)
	if t.Failed() {
		t.FailNow()
	}
	step := 0
	// during runs a change while messages arrive, some before and some after it.
	during := func(name string, change func()) {
		t.Helper()
		row := rows[step]
		step++
		n.everybody(row[:len(row)/2], (*phone).message)
		change()
		n.everybody(row[len(row)/2:], (*phone).message)
		n.everybody(row, (*phone).notified)
		if t.Failed() {
			t.Fatalf("after %s", name)
		}
	}
	version := func(want lists.Stamp) {
		t.Helper()
		for _, x := range n.servers {
			if got := x.follower.State().Stamp; got != want {
				t.Errorf("%s has the list %v, not %v", x.operator, got, want)
			}
		}
	}

	var last []byte
	var newWatcher, newGateway *node
	during("two new servers", func() {
		newWatcher, newGateway = n.create("watcher", "New Watcher"), n.create("gateway", "New Gateway")
		n.joins(lists.Join, newWatcher)
		n.joins(lists.Join, newGateway)
		last = n.sign(n.key, owner.Options{})
		n.publish(last, first, true) // the second site is late
		n.start(newWatcher)
		n.start(newGateway)
		version(lists.Stamp{Key: 0, Version: 2})
	})
	n.settled(append(all, newWatcher, newGateway)...)
	fresh := []*phone{n.phone(newWatcher, gateways[6]), n.phone(watchers[6], newGateway), n.phone(newWatcher, newGateway)}
	n.everybody(fresh, (*phone).subscribe)
	n.everybody(fresh, (*phone).message)
	n.everybody(fresh, (*phone).notified)

	// Later the phones know them all. Then one operator leaves, first the list for phones.
	n.known(last)
	n.now = n.now.Add(owner.KnownAfter)
	phones := n.signBoth(n.key, firstVersions)
	if phones[lists.Phones] == nil || phones[lists.Servers] != nil {
		t.Fatal("wrong lists for phones")
	}
	n.joins(lists.Leave, leaving)
	phones = n.signBoth(n.key, owner.Options{})
	if phones[lists.Servers] != nil || bytes.Contains(phones[lists.Phones], []byte(leaving.gateway.keys.Public.ID)) {
		t.Fatal("the servers forget a server that phones still use")
	}
	if err := n.source.Published(lists.Phones, phones[lists.Phones], n.remote.Keys, n.now); err != nil {
		t.Fatal(err)
	}
	n.now = n.now.Add(owner.ForgottenAfter)
	during("a server has left", func() {
		last = n.sign(n.key, owner.Options{})
		n.publish(last, last, true)
	})
	version(lists.Stamp{Key: 0, Version: 3})
	if status, err := leaving.links.Ask(t.Context(), gateways[7].gateway.keys.Public.ID); err == nil {
		t.Errorf("a server that left still reaches others: HTTP %d", status)
	}
	n.everybody(affected[:2], (*phone).message)
	if text := affected[0].hears(time.Second); text != "" {
		t.Errorf("the phone of a Gateway that left hears %q", text)
	}
	if text := affected[1].hears(time.Second); text != "" {
		t.Errorf("the phone of a Watcher that left hears %q", text)
	}
	if counts := watchers[3].observer.Counts(); counts.Unreachable != 1 {
		t.Errorf("%d subscriptions wait for the Gateway that left", counts.Unreachable)
	}

	// Another key for the same operator. Both work until no phone needs the old one.
	replacement := n.create("gateway", renewed.operator)
	during("a new key", func() {
		n.joins(lists.Join, replacement, "--replaces", renewed.path)
		last = n.sign(n.key, owner.Options{})
		n.publish(last, last, true)
		n.start(replacement)
	})
	n.known(last)
	affected[2].message()
	affected[2].notified()
	next := n.phone(watchers[8], replacement)
	n.settled(watchers[8], replacement)
	next.subscribe()
	next.message()
	next.notified()
	n.now = n.now.Add(owner.KnownAfter)
	phones = n.signBoth(n.key, owner.Options{})
	if err := n.source.Published(lists.Phones, phones[lists.Phones], n.remote.Keys, n.now); err != nil {
		t.Fatal(err)
	}
	n.now = n.now.Add(owner.ForgottenAfter)
	during("the old key has left", func() {
		last = n.sign(n.key, owner.Options{})
		if last == nil || bytes.Contains(last, []byte(renewed.gateway.keys.Public.ID)) {
			t.Error("the old key does not leave")
		}
		n.publish(last, last, true)
	})
	version(lists.Stamp{Key: 0, Version: 5})

	// The primary key is stolen. The thief signs an empty list, and the owner takes the backup key.
	empty, err := lists.Servers.Sign(n.key, lists.MaxVersion, []byte(`{"watchers":[],"gateways":[]}`))
	if err != nil {
		t.Fatal(err)
	}
	var saved []byte
	during("the backup key", func() {
		saved = n.sign(n.backup, firstVersions)
		n.publish(empty, saved, true)
	})
	version(lists.Stamp{Key: 1, Version: 1})
	during("an old list and garbage", func() {
		n.publish(last, []byte("<html>Not found</html>"), false)
		n.publish(empty, empty, false)
		n.publish(saved[:len(saved)-1], nil, false)
	})
	version(lists.Stamp{Key: 1, Version: 1})

	// Even an empty list with the right key is no disaster.
	empty, err = lists.Servers.Sign(n.backup, 2, []byte(`{"watchers":[],"gateways":[]}`))
	if err != nil {
		t.Fatal(err)
	}
	n.publish(empty, empty, true)
	for _, x := range n.servers {
		if x.watching != nil && len(x.links.Health()) > 0 || x.sending != nil && len(x.door.door.Heard()) > 0 {
			t.Errorf("%s still has peers", x.operator)
		}
	}
	list, _, err := lists.OpenServers(saved, n.remote.Keys)
	if err != nil {
		t.Fatal(err)
	}
	text, err := json.Marshal(list)
	if err != nil {
		t.Fatal(err)
	}
	again, err := lists.Servers.Sign(n.backup, 3, text)
	if err != nil {
		t.Fatal(err)
	}
	n.publish(again, again, true)
	n.settled(watchers[1], watchers[2])
	during("an empty list", func() {})
}

// The news of an old list can come after those of a newer one.
func TestAnOldListNeverReplacesANewerOne(t *testing.T) {
	n := newNetwork(t)
	w, first, second := n.create("watcher", "Alpha"), n.create("gateway", "Beta"), n.create("gateway", "Gamma")
	n.joins(lists.Join, w)
	n.joins(lists.Join, first)
	one := n.sign(n.key, firstVersions)
	n.start(w)
	n.publish(one, one, true)
	old := w.follower.List()
	n.joins(lists.Join, second)
	two := n.sign(n.key, owner.Options{})
	n.publish(two, two, true)
	w.follow(old)
	if len(w.links.Health()) != 2 {
		t.Errorf("%d Gateways, not 2", len(w.links.Health()))
	}
}

// known tells the owner that everybody can see this list.
func (n *network) known(file []byte) {
	n.t.Helper()
	if err := n.source.Published(lists.Servers, file, n.remote.Keys, n.now); err != nil {
		n.t.Fatal(err)
	}
}

func (n *network) signBoth(key ed25519.PrivateKey, o owner.Options) map[*lists.Kind][]byte {
	n.t.Helper()
	signed, _, err := n.source.Sign(key, n.remote.Keys, o, n.now)
	if err != nil {
		n.t.Fatal(err)
	}
	files := map[*lists.Kind][]byte{}
	for _, one := range signed {
		files[one.Kind] = one.File
	}
	return files
}

// The system gives its own connections ports from 32768 up on Linux and from 49152 up on macOS. These
// are lower, so nothing takes one of them before the server opens it.
const (
	lowestPort = 20000
	allPorts   = 10000
)

var (
	firstPort  = rand.IntN(allPorts)
	takenPorts atomic.Int32
)

func freePort(t *testing.T) int {
	t.Helper()
	for range allPorts {
		port := lowestPort + (firstPort+int(takenPorts.Add(1)))%allPorts
		if listener, err := listen(port); err == nil {
			listener.Close()
			return port
		}
	}
	t.Fatal("no port is free")
	return 0
}
