package main

import (
	"bytes"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/lists"
	"echo/push/internal/owner"
	"echo/push/internal/testkit"
	"echo/push/internal/tor"
)

func (n *network) check(t *testing.T, x *folder, files *tor.Tor, socks string, port int) (string, error) {
	t.Helper()
	var out bytes.Buffer
	list, _, err := lists.OpenServers(n.sites[n.remote.Addresses[0]], n.remote.Keys)
	if err != nil {
		t.Fatal(err)
	}
	c := &check{
		folder: x, out: &out, list: list, socks: socks, port: port, relays: []string{n.relay, "ws://127.0.0.1:1"},
		limits: checkLimits{
			tor: 2 * time.Second, own: 5 * time.Second, gateway: 2 * time.Second, round: 3 * time.Second, rounds: 2,
		},
	}
	err = c.run(t.Context(), files)
	return out.String(), err
}

func TestACheckFindsServersThatDoNotWork(t *testing.T) {
	n := newNetwork(t)
	alpha, beta := n.create("both", "Alpha"), n.create("both", "Beta")
	late, odd := n.create("gateway", "Late"), n.create("gateway", "Odd")
	gone, deaf := n.create("gateway", "Gone"), n.create("watcher", "Deaf")
	bench := filepath.Join(t.TempDir(), "bench")
	good(t, "create", bench, "both", "Test bench")
	x, err := openFolder(bench)
	if err != nil {
		t.Fatal(err)
	}
	onion, socks := n.onions.Listen(filepath.Join(bench, torFolder))
	port := freePort(t)
	files, err := tor.Open(filepath.Join(bench, torFolder), tor.Settings{
		Socks: socks, Service: x.gateway.link.Onion, Port: port,
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, server := range []*node{alpha, beta, late, odd, gone, deaf} {
		n.joins(lists.Join, server)
	}
	before := n.sign(n.key, firstVersions)
	n.sites[n.remote.Addresses[0]] = before
	if _, err := n.check(t, x, files, socks, port); err == nil || !strings.Contains(err.Error(), "not in the list") {
		t.Fatalf("got %v", err)
	}
	n.joins(lists.Join, &node{server: &server{folder: x}})
	list := n.sign(n.key, owner.Options{})

	// One Gateway never sees the new list, so its Tor refuses the check. Another one does not run.
	n.start(late)
	n.mu.Lock()
	n.sites[n.remote.Addresses[0]], n.sites[n.remote.Addresses[1]] = list, list
	n.mu.Unlock()
	if _, err := n.check(t, x, files, socks, port); err == nil || !strings.Contains(err.Error(), "tor -f ") {
		t.Fatalf("got %v", err)
	}
	deaf.watching.relays = []string{"ws://127.0.0.1:1"} // it has no relay
	for _, server := range []*node{alpha, beta, odd, deaf} {
		n.start(server)
	}
	onion.Start()
	for _, server := range []*node{alpha, beta, odd, deaf} {
		testkit.Eventually(t, "a connection to the Gateway of the check", 10*time.Second, func() bool {
			return server.onion.Reloads() > 0 && !server.files.Stale()
		})
	}
	testkit.Eventually(t, "the relay", 10*time.Second, func() bool {
		return n.hub.Observed(alpha.watcher.keys.Public.ID) && n.hub.Observed(beta.watcher.keys.Public.ID)
	})
	// This one lets the check pass in Tor, but not further.
	if err := odd.door.door.Set(nil); err != nil {
		t.Fatal(err)
	}
	text, err := n.check(t, x, files, socks, port)
	if err == nil || err.Error() != "4 servers do not work" {
		t.Errorf("got %v", err)
	}
	for _, want := range []string{
		`Watcher "Alpha" (` + alpha.watcher.keys.Public.ID[:8] + ") works\n", `Watcher "Beta" (`, `Gateway "Beta" (`,
		`Gateway "Late" (` + late.gateway.keys.Public.ID[:8] + ") does not answer\n",
		`Gateway "Odd" (` + odd.gateway.keys.Public.ID[:8] + ") does not know the Watcher of this check\n",
		`Gateway "Gone" (` + gone.gateway.keys.Public.ID[:8] + ") does not answer\n",
		`Watcher "Deaf" (` + deaf.watcher.keys.Public.ID[:8] + ") ", "1 of 2 relays did not take the requests",
	} {
		if !strings.Contains(text, want) {
			t.Errorf("%q is missing", want)
		}
	}
	if strings.Count(text, ") works\n") != 4 || strings.Contains(text, "Test bench") {
		t.Errorf("wrong answer\n%s", text)
	}
	// A check leaves nothing behind, and Google hears nothing: there are no phones here.
	for _, server := range []*node{alpha, beta} {
		if counts := server.observer.Counts(); counts.Subscriptions != 0 || counts.Chats != 0 {
			t.Errorf("a check has left %+v", counts)
		}
		if stats := server.door.sender.Stats(); stats.Sent+stats.Failed+stats.Limited != 0 {
			t.Errorf("a Gateway has sent something: %+v", stats)
		}
	}
}

func TestTheDoorOfACheckTakesOnlyItsOwnCodes(t *testing.T) {
	in := &inbox{asked: map[string]string{"box": "one"}, came: map[string]time.Time{}, change: make(chan struct{}, 1)}
	code := "code"
	if in.Accept("box", nil, "one") == nil || in.Accept("other", &code, "one") == nil || in.Accept("box", &code, "two") == nil {
		t.Error("something strange is accepted")
	}
	if in.answered("one") || in.answered("two") {
		t.Error("a Watcher has answered without a code")
	}
	if err := in.Accept("box", &code, "one"); err != nil || !in.answered("one") {
		t.Errorf("the answer does not count: %v", err)
	}
}

func TestStatusHasNoSecrets(t *testing.T) {
	n := newNetwork(t)
	w, g, silent := n.create("both", "Alpha"), n.create("gateway", "Beta"), n.create("gateway", "Silent")
	for _, x := range []*node{w, g, silent} {
		n.joins(lists.Join, x)
	}
	list := n.sign(n.key, firstVersions)
	n.sites[n.remote.Addresses[0]], n.sites[n.remote.Addresses[1]] = list, list
	if _, err := call(t, "status", w.path); err == nil || err.Error() != "the server is not running" {
		t.Errorf("got %v", err)
	}
	n.start(w)
	n.start(g)
	testkit.Eventually(t, "the Gateway", 20*time.Second, func() bool {
		status, _ := w.links.Ask(t.Context(), g.gateway.keys.Public.ID)
		return status == 400
	})
	w.links.Ask(t.Context(), silent.gateway.keys.Public.ID)
	p := n.phone(w, g)
	p.subscribe()
	p.message()
	p.notified()
	for _, x := range []*node{w, g} {
		if err := x.writeStatus(x.status(time.Now().UTC())); err != nil {
			t.Fatal(err)
		}
	}
	first, second := good(t, "status", w.path), good(t, "status", g.path)
	for _, want := range []string{
		"Alpha, started just now", "Tor: connected", "List: version 1 of the primary key, 1 Watchers and 3 Gateways, checked just now",
		"Watcher: 1 chats, 1 subscriptions, 0 signals waiting", "Relays: 1 of 1 work", "Gateways: 1 of 2 work",
		`"Silent" (` + silent.gateway.keys.Public.ID[:8] + ") does not answer, last time never",
		"Gateway: 0 phones lately", "Watchers: 0 of 0 work",
	} {
		if !strings.Contains(first, want) {
			t.Errorf("%q is missing in\n%s", want, first)
		}
	}
	for _, want := range []string{"Gateway: 1 phones lately, 2 signals sent, 0 failed", "Watchers: 1 of 1 work"} {
		if !strings.Contains(second, want) {
			t.Errorf("%q is missing in\n%s", want, second)
		}
	}
	if strings.Contains(first+second, "Problem") {
		t.Errorf("a problem in\n%s\n%s", first, second)
	}
	for _, x := range []*node{w, g} {
		path := x.file(statusFile)
		isPrivate(t, path)
		data, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		secrets := []string{
			p.tag, p.owner, p.Sub["endpoint"].(string), p.Sub["auth"].(string), "phone-0", ".onion",
			p.W.Secret, p.G.Secret, p.G.Public.Key, p.G.Public.ID, p.W.Public.ID,
		}
		token, err := common.Token(w.watcher.link.Agree, w.watcher.party(), g.gateway.party())
		if err != nil {
			t.Fatal(err)
		}
		for _, secret := range append(secrets, token, common.Digest([]byte(token))) {
			if strings.Contains(string(data)+first+second, secret) {
				t.Errorf("the status has %q", secret)
			}
		}
	}
	// An old file does not look like a running server, and an ended one leaves none.
	var out bytes.Buffer
	if err := printStatus(&out, w.path, time.Now().Add(10*time.Minute)); err == nil || !strings.Contains(err.Error(), "10 minutes ago") {
		t.Errorf("got %v", err)
	}
	w.stop()
	if _, err := os.Stat(w.file(statusFile)); !os.IsNotExist(err) {
		t.Errorf("the status is still there: %v", err)
	}
}

func TestACheckWaitsForTorBeforeItAsksForTheList(t *testing.T) {
	n := newNetwork(t)
	usual := listTransport
	defer func() { listTransport = usual }()
	asked := false
	listTransport = func(string) (http.RoundTripper, error) {
		return asking(func() { asked = true }), nil
	}
	path := filepath.Join(t.TempDir(), "bench")
	good(t, "create", path, "both", "Test bench")
	usualTimes := usualLimits
	defer func() { usualLimits = usualTimes }()
	usualLimits.tor = time.Second
	remote := write(t, filepath.Join(t.TempDir(), "remote.json"), n.remote)
	if _, err := call(t, "check", path, "--lists", remote, "--socks", "socks5://127.0.0.1:1"); err == nil ||
		!strings.Contains(err.Error(), "tor -f ") || asked {
		t.Errorf("asked %v, %v", asked, err)
	}
}

type asking func()

func (a asking) RoundTrip(*http.Request) (*http.Response, error) {
	a()
	return nil, errors.New("no answer")
}

func TestSilenceWithoutARelayMeansNothing(t *testing.T) {
	keys, err := common.NewKeys(common.RoleWatcher, "Alpha")
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(t.TempDir(), "bench")
	good(t, "create", path, "both", "Test bench")
	f, err := openFolder(path)
	if err != nil {
		t.Fatal(err)
	}
	var out bytes.Buffer
	c := &check{
		folder: f, out: &out, socks: "socks5://127.0.0.1:1", relays: []string{"wss://127.0.0.1:1"},
		list:   &lists.List{Watchers: []lists.Watcher{{Public: keys.Public}}},
		limits: checkLimits{round: 10 * time.Millisecond, rounds: 2},
	}
	in := &inbox{asked: map[string]string{}, came: map[string]time.Time{}, change: make(chan struct{}, 1)}
	silent, asked := c.question(t.Context(), in)
	if !silent[keys.Public.ID] || asked || !strings.Contains(out.String(), "1 of 1 relays did not take") {
		t.Errorf("%v, asked %v, %s", silent, asked, out.String())
	}
}
