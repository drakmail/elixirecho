package lists

import (
	"crypto/ed25519"
	"encoding/json/v2"
	"fmt"
	"strings"
	"testing"

	"echo/push/internal/common"
)

func newServer(t testing.TB, role, operator string) (common.Public, *common.Link) {
	t.Helper()
	keys, err := common.NewKeys(role, operator)
	must(t, err)
	link, err := keys.Link()
	must(t, err)
	return keys.Public, link
}

func newWatcher(t testing.TB, operator string) Watcher {
	t.Helper()
	public, link := newServer(t, common.RoleWatcher, operator)
	return Watcher{
		public, common.Encode(link.Agree.PublicKey().Bytes()), common.Encode(link.Tor.PublicKey().Bytes()),
	}
}

func newGateway(t testing.TB, operator string) Gateway {
	t.Helper()
	public, link := newServer(t, common.RoleGateway, operator)
	return Gateway{
		public, common.Encode(link.Agree.PublicKey().Bytes()),
		common.OnionHost(link.Onion.Public().(ed25519.PublicKey)),
	}
}

func newList(t testing.TB, watchers, gateways int) *List {
	t.Helper()
	l := &List{}
	for i := range watchers {
		l.Watchers = append(l.Watchers, newWatcher(t, fmt.Sprintf("W%d", i)))
	}
	for i := range gateways {
		l.Gateways = append(l.Gateways, newGateway(t, fmt.Sprintf("G%d", i)))
	}
	return l
}

// The largest list that Check accepts has to fit into a file, or a new server could make the list
// impossible to publish.
func TestTheLargestListsFit(t *testing.T) {
	l := newList(t, MaxServers, MaxServers)
	catalog := &common.Catalog{}
	// Three bytes for each of 64 units is the most that a name can have. A quotation mark needs two.
	name := strings.Repeat("例", 64)
	host := strings.Repeat(strings.Repeat("a", 61)+".", 4)
	for i := range MaxServers {
		l.Watchers[i].Operator, l.Gateways[i].Operator = name, strings.Repeat("例", 63)+"b"
		l.Gateways[i].Host = fmt.Sprintf("%02d%saaa", i, host)
		catalog.Watchers = append(catalog.Watchers, l.Watchers[i].Public)
		catalog.Gateways = append(catalog.Gateways, l.Gateways[i].Public)
	}
	if size := len(l.Gateways[0].Host); size < 250 {
		t.Fatalf("this name of a site has only %d characters", size)
	}
	file, err := Servers.Sign(primary, MaxVersion, text(t, l))
	must(t, err)
	t.Logf("%d bytes of %d for servers", len(file), Servers.Limit)
	if _, _, err := OpenServers(file, trusted); err != nil {
		t.Error(err)
	}
	file, err = Phones.Sign(primary, MaxVersion, text(t, catalog))
	must(t, err)
	t.Logf("%d bytes of %d for phones", len(file), Phones.Limit)
	l.Watchers = append(l.Watchers, newWatcher(t, "One more"))
	if l.Check() == nil {
		t.Error("65 Watchers are accepted")
	}
}

func TestAListWithOneMistakeIsRefused(t *testing.T) {
	good := newList(t, 2, 2)
	for _, l := range []*List{good, {}, {Watchers: good.Watchers}, {Gateways: good.Gateways}} {
		if _, err := ParseList(text(t, l)); err != nil {
			t.Error(err)
		}
	}
	site := newGateway(t, "Site")
	for _, host := range []string{"push.example.org", "a-b.example.org", "xn--e1afmkfd.xn--p1ai", "a.b2"} {
		site.Host = host
		if err := site.Check(); err != nil {
			t.Error(err)
		}
	}
	for _, host := range []string{
		"", "example", "Example.org", "example.org.", "example.org:443", "https://example.org", "example.org/x",
		"user@example.org", "127.0.0.1", "[::1]", "1.2.3.4", "-a.org", "a-.org", "a..org", "пример.рф", "a_b.org",
		strings.Repeat("a", 56) + ".onion", "example.onion", strings.ToUpper(good.Gateways[0].Host), "a.org\n",
	} {
		site.Host = host
		if site.Check() == nil {
			t.Errorf("the host %q is accepted", host)
		}
	}
	zero := common.Encode(make([]byte, 32))
	for name, change := range map[string]func(*List){
		"same id":           func(l *List) { l.Watchers[1].Public = l.Watchers[0].Public },
		"same link":         func(l *List) { l.Watchers[1].Link = l.Watchers[0].Link },
		"same tor key":      func(l *List) { l.Watchers[1].Tor = l.Watchers[0].Tor },
		"one key twice":     func(l *List) { l.Watchers[0].Tor = l.Watchers[0].Link },
		"link across roles": func(l *List) { l.Gateways[0].Link = l.Watchers[0].Link },
		"same host":         func(l *List) { l.Gateways[1].Host = l.Gateways[0].Host },
		"same vapid":        func(l *List) { l.Gateways[1].VAPID = l.Gateways[0].VAPID },
		"weak link":         func(l *List) { l.Gateways[0].Link = zero },
		"weak tor key":      func(l *List) { l.Watchers[0].Tor = zero },
		"no link":           func(l *List) { l.Gateways[0].Link = "" },
		"vapid of watcher":  func(l *List) { l.Watchers[0].VAPID = l.Gateways[0].VAPID },
		"no vapid":          func(l *List) { l.Gateways[0].VAPID = "" },
		"wrong id":          func(l *List) { l.Gateways[0].ID = l.Gateways[1].ID },
		"bad name":          func(l *List) { l.Gateways[0].Operator = "Beta " },
	} {
		wrong := &List{append([]Watcher{}, good.Watchers...), append([]Gateway{}, good.Gateways...)}
		change(wrong)
		if _, err := ParseList(text(t, wrong)); err == nil {
			t.Errorf("a list is accepted: %s", name)
		}
	}
	plain := string(text(t, good))
	for name, wrong := range map[string]string{
		"space":     strings.Replace(plain, ",", ", ", 1),
		"newline":   plain + "\n",
		"escape":    strings.Replace(plain, `"W0"`, `"\u00570"`, 1),
		"order":     strings.Replace(plain, `{"operator":"W0",`, `{`, 1),
		"new field": strings.Replace(plain, `{"operator":"W0"`, `{"x":1,"operator":"W0"`, 1),
		"twice":     strings.Replace(plain, `{"operator":"W0"`, `{"operator":"W0","operator":"W0"`, 1),
		"null":      `{"watchers":null,"gateways":[]}`,
		"half":      `{"watchers":[]}`,
		"case":      strings.Replace(plain, `"watchers"`, `"Watchers"`, 1),
		"list":      `[]`,
		"nothing":   ``,
	} {
		if wrong == plain {
			t.Fatalf("%s changes nothing", name)
		}
		if _, err := ParseList([]byte(wrong)); err == nil {
			t.Errorf("another spelling is accepted: %s", name)
		}
	}
}

func TestTheListHasNoSecrets(t *testing.T) {
	fields := func(value any) (names []string) {
		var found map[string]any
		must(t, json.Unmarshal(text(t, value), &found))
		for name := range found {
			names = append(names, name)
		}
		return names
	}
	if got := len(fields(newWatcher(t, "Alpha"))); got != 5 {
		t.Errorf("a Watcher has %d fields", got)
	}
	if got := len(fields(newGateway(t, "Beta"))); got != 6 {
		t.Errorf("a Gateway has %d fields", got)
	}
	g := newGateway(t, "Beta")
	if want := "http://" + g.Host + "/v2/push"; g.URL() != want {
		t.Errorf("the address is %s", g.URL())
	}
	g.Host = "push.example.org"
	if g.URL() != "https://push.example.org/v2/push" {
		t.Errorf("the address is %s", g.URL())
	}
}
