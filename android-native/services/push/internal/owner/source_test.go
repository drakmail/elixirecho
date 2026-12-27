package owner

import (
	"crypto/ed25519"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/lists"
)

// Every key here is a throwaway one.

func newKey(t *testing.T) ed25519.PrivateKey {
	t.Helper()
	_, key, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

// member is a server of an operator who writes to the owner of the list.
type member struct {
	keys *common.Keys
	link *common.Link
	host string
}

func newMember(t *testing.T, role, operator string) *member {
	t.Helper()
	keys, err := common.NewKeys(role, operator)
	if err != nil {
		t.Fatal(err)
	}
	link, err := keys.Link()
	if err != nil {
		t.Fatal(err)
	}
	return &member{keys, link, common.OnionHost(link.Onion.Public().(ed25519.PublicKey))}
}

func (m *member) request(action, contact string, made time.Time) *lists.Request {
	r := &lists.Request{Action: action, Made: made, Contact: contact}
	agree := common.Encode(m.link.Agree.PublicKey().Bytes())
	if m.keys.Role == common.RoleWatcher {
		r.Watcher = &lists.Watcher{
			Public: m.keys.Public, Link: agree, Tor: common.Encode(m.link.Tor.PublicKey().Bytes()),
		}
	} else {
		r.Gateway = &lists.Gateway{Public: m.keys.Public, Link: agree, Host: m.host}
	}
	return r
}

// desk is the owner with a source, two keys and a clock.
type desk struct {
	t       *testing.T
	s       *Source
	key     ed25519.PrivateKey
	backup  ed25519.PrivateKey
	trusted []string
	now     time.Time
	opened  map[*lists.Kind]bool
}

func newDesk(t *testing.T) *desk {
	d := &desk{
		t: t, s: &Source{Format: sourceFormat}, key: newKey(t), backup: newKey(t),
		now: time.Unix(1_800_000_000, 0),
	}
	d.trusted = []string{PublicKey(d.key), PublicKey(d.backup)}
	return d
}

func (d *desk) later(pause time.Duration) { d.now = d.now.Add(pause) }

func (d *desk) read(action, contact string, member, replaces *member) *lists.Received {
	d.t.Helper()
	r := member.request(action, contact, d.now)
	var previous ed25519.PrivateKey
	if replaces != nil {
		r.Replaces, previous = replaces.keys.Public.ID, replaces.link.Request
	}
	text, err := r.Seal(member.link.Request, previous)
	if err != nil {
		d.t.Fatal(err)
	}
	found, err := lists.ReadRequests(text)
	if err != nil || len(found) != 1 {
		d.t.Fatalf("%d requests, %v", len(found), err)
	}
	d.later(time.Second)
	return found[0]
}

func (d *desk) add(m *member, contact string) *Server {
	d.t.Helper()
	if _, err := d.s.Add([]*lists.Received{d.read(lists.Join, contact, m, nil)}, Answers{}, d.now); err != nil {
		d.t.Fatal(err)
	}
	return d.s.find(m.keys.Public.ID)
}

var firstVersions = map[string]int64{"servers": 1, "phones": 1}

func (d *desk) sign(o Options) (servers, phones *Signed) {
	d.t.Helper()
	signed, notes, err := d.s.Sign(d.key, d.trusted, o, d.now)
	if err != nil {
		d.t.Fatalf("%v, %v", err, notes)
	}
	for _, one := range signed {
		if one.Kind == lists.Servers {
			servers = one
		} else {
			phones = one
		}
	}
	return servers, phones
}

func (d *desk) publish(files ...*Signed) {
	d.t.Helper()
	for _, one := range files {
		if err := d.s.Published(one.Kind, one.File, d.trusted, d.now); err != nil {
			d.t.Fatal(err)
		}
	}
}

func (d *desk) has(file *Signed, m *member) bool {
	return strings.Contains(string(file.File), m.keys.Public.ID)
}

func TestAServerGoesThroughBothListsInOrder(t *testing.T) {
	d := newDesk(t)
	w, g := newMember(t, "watcher", "Alpha"), newMember(t, "gateway", "Beta")
	d.add(w, "alpha at example")
	d.add(g, "beta at example")

	servers, phones := d.sign(Options{Versions: map[string]int64{"servers": 1}})
	if phones != nil || !d.has(servers, w) || !d.has(servers, g) {
		t.Fatal("phones get servers that nobody knows yet")
	}
	// A signature is not a publication.
	d.later(48 * time.Hour)
	if servers, phones := d.sign(Options{}); servers != nil || phones != nil {
		t.Fatal("a list is signed without a change")
	}
	d.publish(servers)
	d.later(KnownAfter - time.Minute)
	if _, phones := d.sign(Options{}); phones != nil {
		t.Fatal("phones get servers too early")
	}
	d.later(time.Minute)
	if _, _, err := d.s.Sign(d.key, d.trusted, Options{}, d.now); err == nil || !strings.Contains(err.Error(), "--phones-version") {
		t.Fatalf("the first version is a guess: %v", err)
	}
	again, phones := d.sign(Options{Versions: map[string]int64{"phones": 8}})
	if again != nil || phones == nil || phones.Version != 8 || !d.has(phones, w) || !d.has(phones, g) {
		t.Fatalf("wrong lists %v, %v", again, phones)
	}
	d.publish(phones)

	// Another Gateway joins. Then the first one leaves, in the other order.
	other := newMember(t, "gateway", "Gamma")
	d.add(other, "")
	servers, phones = d.sign(Options{})
	if servers == nil || servers.Version != 2 || phones != nil {
		t.Fatal("wrong lists for a new Gateway")
	}
	d.publish(servers)
	d.later(KnownAfter)
	_, phones = d.sign(Options{})
	if phones == nil || phones.Version != 9 || !d.has(phones, other) {
		t.Fatal("phones do not get the new Gateway")
	}
	d.publish(phones)
	d.s.Remove(d.s.find(g.keys.Public.ID), false)
	servers, phones = d.sign(Options{})
	if servers != nil || phones == nil || d.has(phones, g) {
		t.Fatal("the servers forget a Gateway that phones still use")
	}
	d.later(30 * 24 * time.Hour) // it is not published
	if servers, _ := d.sign(Options{}); servers != nil {
		t.Fatal("the servers forget a Gateway although phones still get it")
	}
	d.publish(phones)
	d.later(ForgottenAfter - time.Minute)
	if servers, _ := d.sign(Options{}); servers != nil {
		t.Fatal("the servers forget a Gateway whose subscriptions still work")
	}
	d.later(time.Minute)
	servers, phones = d.sign(Options{})
	if servers == nil || d.has(servers, g) || phones != nil || d.s.find(g.keys.Public.ID) != nil {
		t.Fatal("the Gateway does not leave")
	}
}

func TestAServerThatDoesHarmLeavesAtOnce(t *testing.T) {
	d := newDesk(t)
	bad, w, g := newMember(t, "watcher", "Bad"), newMember(t, "watcher", "Alpha"), newMember(t, "gateway", "Beta")
	for _, m := range []*member{bad, w, g} {
		d.add(m, "")
	}
	d.sign(Options{Hurry: true, Versions: firstVersions})
	d.s.Remove(d.s.find(bad.keys.Public.ID), true)
	servers, phones := d.sign(Options{})
	if d.has(servers, bad) || d.has(phones, bad) || !d.has(phones, w) {
		t.Error("the server is still there")
	}
}

func TestNoListGetsEmptyByMistake(t *testing.T) {
	d := newDesk(t)
	if _, _, err := d.s.Sign(d.key, d.trusted, Options{Versions: firstVersions}, d.now); err == nil {
		t.Error("an empty list is signed")
	}
	w, g := newMember(t, "watcher", "Alpha"), newMember(t, "gateway", "Beta")
	d.add(w, "")
	d.add(g, "")
	if _, _, err := d.s.Sign(d.key, d.trusted, Options{Hurry: true, Empty: true, Versions: firstVersions}, d.now); err == nil {
		t.Error("--empty is accepted with servers")
	}
	d.sign(Options{Hurry: true, Versions: firstVersions})
	// The only Gateway goes. A Watcher alone is of no use for phones.
	d.s.Remove(d.s.find(g.keys.Public.ID), false)
	if _, _, err := d.s.Sign(d.key, d.trusted, Options{}, d.now); err == nil || !strings.Contains(err.Error(), "--empty") {
		t.Errorf("got %v", err)
	}
	servers, phones := d.sign(Options{Empty: true})
	if servers != nil || !strings.HasSuffix(string(phones.File), "\n\n"+`{"watchers":[],"gateways":[]}`) {
		t.Error("wrong lists")
	}
	// The Watcher is still there, and with another Gateway the phones get both.
	d.add(newMember(t, "gateway", "Gamma"), "")
	if _, phones := d.sign(Options{Hurry: true}); phones == nil || !d.has(phones, w) {
		t.Error("the Watcher is lost")
	}
}

func TestVersionsOnlyGrow(t *testing.T) {
	d := newDesk(t)
	d.add(newMember(t, "watcher", "Alpha"), "")
	d.add(newMember(t, "gateway", "Beta"), "")
	d.sign(Options{Hurry: true, Versions: map[string]int64{"servers": 5, "phones": 7}})
	d.add(newMember(t, "gateway", "Gamma"), "")
	for _, version := range []int64{1, 5} {
		_, _, err := d.s.Sign(d.key, d.trusted, Options{Versions: map[string]int64{"servers": version}}, d.now)
		if err == nil || !strings.Contains(err.Error(), "not above 5") {
			t.Errorf("version %d: %v", version, err)
		}
	}
	servers, phones := d.sign(Options{Hurry: true, Versions: map[string]int64{"servers": 20}})
	if servers.Version != 20 || phones.Version != 8 {
		t.Errorf("versions %d and %d", servers.Version, phones.Version)
	}
}

func TestTheBackupKeyReplacesThePrimaryOne(t *testing.T) {
	d := newDesk(t)
	d.add(newMember(t, "watcher", "Alpha"), "")
	d.add(newMember(t, "gateway", "Beta"), "")
	d.sign(Options{Hurry: true, Versions: map[string]int64{"servers": 5, "phones": 7}})
	primary := d.key
	if _, _, err := d.s.Sign(newKey(t), d.trusted, Options{}, d.now); err == nil {
		t.Error("an unknown key is accepted")
	}
	// Nothing has changed, but both lists need the new signature and their own first version.
	d.key = d.backup
	if _, _, err := d.s.Sign(d.key, d.trusted, Options{}, d.now); err == nil {
		t.Error("the first version of the backup key is a guess")
	}
	d.s.Records = d.s.Records[:2]
	servers, phones := d.sign(Options{Versions: firstVersions})
	if servers == nil || phones == nil || servers.Version != 1 {
		t.Fatal("the lists are not signed again")
	}
	_, _, err := d.s.Sign(primary, d.trusted, Options{}, d.now)
	if err == nil || !strings.Contains(err.Error(), "backup key") {
		t.Errorf("got %v", err)
	}
	d.publish(servers, phones)
}

func TestANameBelongsToOnePerson(t *testing.T) {
	d := newDesk(t)
	w := newMember(t, "watcher", "Alpha")
	d.add(w, "first")
	stranger := d.read(lists.Join, "second", newMember(t, "gateway", " alpha"[1:]), nil)
	_, err := d.s.Add([]*lists.Received{stranger}, Answers{}, d.now)
	if err == nil || !strings.Contains(err.Error(), `contact "first"`) || !strings.Contains(err.Error(), "--same-operator") {
		t.Fatalf("got %v", err)
	}
	if _, err := d.s.Add([]*lists.Received{stranger}, Answers{SameOperator: true}, d.now); err != nil {
		t.Error(err)
	}
	// Both roles of one operator come in one message.
	pair := []*lists.Received{
		d.read(lists.Join, "third", newMember(t, "watcher", "Beta"), nil),
		d.read(lists.Join, "third", newMember(t, "gateway", "Beta"), nil),
	}
	if _, err := d.s.Add(pair, Answers{}, d.now); err != nil {
		t.Error(err)
	}
	notes, err := d.s.Add([]*lists.Received{
		d.read(lists.Join, "third", newMember(t, "gateway", "Delta"), nil),
	}, Answers{}, d.now)
	if err != nil || !strings.Contains(strings.Join(notes, "\n"), "One person") {
		t.Errorf("no warning about one person with two names: %q, %v", notes, err)
	}
	if _, err := d.s.Add([]*lists.Received{d.read(lists.Join, "", w, nil)}, Answers{}, d.now); err != nil {
		t.Errorf("the same server cannot change its contact: %v", err)
	}
	if len(d.s.Servers) != 5 {
		t.Errorf("%d servers", len(d.s.Servers))
	}
}

func TestAKeyIsReplacedOnlyByItsOwner(t *testing.T) {
	d := newDesk(t)
	w, old, thief := newMember(t, "watcher", "Alpha"), newMember(t, "gateway", "Beta"), newMember(t, "gateway", "Thief")
	d.add(w, "")
	d.add(old, "beta")
	d.add(thief, "thief")
	d.sign(Options{Hurry: true, Versions: firstVersions})

	for name, wrong := range map[string]*lists.Received{
		"removal": func() *lists.Received {
			r := old.request(lists.Leave, "", d.now)
			text, err := r.Seal(thief.link.Request, nil)
			if err != nil {
				t.Fatal(err)
			}
			found, err := lists.ReadRequests(text)
			if err != nil {
				t.Fatal(err)
			}
			return found[0]
		}(),
		"replacement": func() *lists.Received {
			fresh := newMember(t, "gateway", "Beta")
			r := fresh.request(lists.Join, "", d.now)
			r.Replaces = old.keys.Public.ID
			text, err := r.Seal(fresh.link.Request, thief.link.Request)
			if err != nil {
				t.Fatal(err)
			}
			found, err := lists.ReadRequests(text)
			if err != nil {
				t.Fatal(err)
			}
			return found[0]
		}(),
		"other role": d.read(lists.Join, "", newMember(t, "watcher", "Beta"), old),
	} {
		if _, err := d.s.Add([]*lists.Received{wrong}, Answers{SameOperator: true}, d.now); err == nil {
			t.Errorf("a wrong %s is accepted", name)
		}
	}

	// The new Gateway takes over only when phones may choose it.
	fresh := newMember(t, "gateway", "Beta")
	stale := d.read(lists.Leave, "", old, nil)
	if _, err := d.s.Add([]*lists.Received{d.read(lists.Join, "beta", fresh, old)}, Answers{}, d.now); err != nil {
		t.Fatal(err)
	}
	servers, phones := d.sign(Options{})
	if !d.has(servers, old) || !d.has(servers, fresh) || phones != nil {
		t.Fatal("wrong lists before the change")
	}
	d.publish(servers)
	d.later(KnownAfter)
	servers, phones = d.sign(Options{})
	if servers != nil || d.has(phones, old) || !d.has(phones, fresh) || d.s.find(old.keys.Public.ID).State != Leaving {
		t.Fatal("wrong lists after the change")
	}
	d.publish(phones)
	d.later(ForgottenAfter)
	if servers, _ := d.sign(Options{}); servers == nil || d.has(servers, old) {
		t.Fatal("the old Gateway does not leave")
	}
	if _, err := d.s.Add([]*lists.Received{stale}, Answers{}, d.now); err == nil {
		t.Error("a request about a forgotten server is accepted")
	}

	// A real request to leave, and its repetition.
	leave := d.read(lists.Leave, "", fresh, nil)
	if _, err := d.s.Add([]*lists.Received{leave}, Answers{}, d.now); err != nil {
		t.Fatal(err)
	}
	if d.s.find(fresh.keys.Public.ID).State != Leaving {
		t.Error("the server does not leave")
	}
	if _, err := d.s.Add([]*lists.Received{leave}, Answers{}, d.now); err == nil {
		t.Error("an old request is repeated")
	}
	// Second thoughts
	if _, err := d.s.Add([]*lists.Received{d.read(lists.Join, "", fresh, nil)}, Answers{}, d.now); err != nil {
		t.Fatal(err)
	}
	if d.s.find(fresh.keys.Public.ID).State != Active {
		t.Error("the server does not stay")
	}
}

func TestANewAddressHasToBeKnownFirst(t *testing.T) {
	d := newDesk(t)
	d.add(newMember(t, "watcher", "Alpha"), "")
	g := newMember(t, "gateway", "Beta")
	server := d.add(g, "")
	first, _ := d.sign(Options{Versions: firstVersions})
	d.publish(first)
	d.later(KnownAfter)
	g.host = "push.example.org"
	if _, err := d.s.Add([]*lists.Received{d.read(lists.Join, "", g, nil)}, Answers{}, d.now); err != nil {
		t.Fatal(err)
	}
	d.publish(first) // the owner asks again before the new list is out
	servers, phones := d.sign(Options{})
	if servers == nil || phones != nil || !server.Known.IsZero() {
		t.Error("phones get a Gateway with an address that nobody knows")
	}
}

func TestAGatewayThatComesBackWithAnotherAddressHasToBeKnownAgain(t *testing.T) {
	d := newDesk(t)
	d.add(newMember(t, "watcher", "Alpha"), "")
	d.add(newMember(t, "gateway", "Gamma"), "")
	g := newMember(t, "gateway", "Beta")
	server := d.add(g, "")
	first, _ := d.sign(Options{Versions: firstVersions})
	d.publish(first)
	d.later(KnownAfter)
	if _, phones := d.sign(Options{Versions: firstVersions}); !d.has(phones, g) {
		t.Fatal("phones do not get the Gateway")
	}
	ask := func(action string) {
		t.Helper()
		if _, err := d.s.Add([]*lists.Received{d.read(action, "", g, nil)}, Answers{}, d.now); err != nil {
			t.Fatal(err)
		}
	}
	ask(lists.Leave)
	_, phones := d.sign(Options{})
	d.publish(phones)
	g.host = "push.example.org"
	ask(lists.Join)
	servers, phones := d.sign(Options{})
	if servers == nil || !d.has(servers, g) || phones != nil || !server.Known.IsZero() {
		t.Error("phones get a Gateway with an address that nobody knows")
	}
	d.publish(servers)
	d.later(KnownAfter)
	if _, phones = d.sign(Options{}); phones == nil || !d.has(phones, g) {
		t.Error("the Gateway does not come back")
	}
}

func TestServersForChecksNeverReachPhones(t *testing.T) {
	d := newDesk(t)
	d.add(newMember(t, "watcher", "Alpha"), "")
	d.add(newMember(t, "gateway", "Beta"), "")
	w, g := newMember(t, "watcher", "Test bench"), newMember(t, "gateway", "Test bench")
	if _, err := d.s.Add([]*lists.Received{
		d.read(lists.Join, "", w, nil), d.read(lists.Join, "", g, nil),
	}, Answers{Check: true}, d.now); err != nil {
		t.Fatal(err)
	}
	servers, phones := d.sign(Options{Hurry: true, Versions: firstVersions})
	if !d.has(servers, w) || !d.has(servers, g) || d.has(phones, w) || d.has(phones, g) {
		t.Error("wrong lists")
	}
	d.s.Remove(d.s.find(g.keys.Public.ID), false)
	if servers, _ := d.sign(Options{}); servers == nil || d.has(servers, g) {
		t.Error("no phone needs this Gateway, but it stays")
	}
}

func TestContactsStayInTheSource(t *testing.T) {
	d := newDesk(t)
	d.add(newMember(t, "watcher", "Alpha"), "someone@private.example")
	d.add(newMember(t, "gateway", "Beta"), "@private_name")
	servers, phones := d.sign(Options{Hurry: true, Versions: firstVersions})
	for _, file := range []*Signed{servers, phones} {
		for _, word := range []string{"private", "contact", "proof", "asked"} {
			if strings.Contains(string(file.File), word) {
				t.Errorf("%s has %q", file.Name(), word)
			}
		}
	}
	path := filepath.Join(t.TempDir(), "servers.json")
	if err := d.s.Save(path); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(path)
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Errorf("%v, %v", info.Mode(), err)
	}
	again, err := Load(path)
	if err != nil {
		t.Fatal(err)
	}
	if signed, _, err := again.Sign(d.key, d.trusted, Options{}, d.now); err != nil || len(signed) != 0 {
		t.Errorf("the source has changed on its way: %d lists, %v", len(signed), err)
	}
	text, err := os.ReadFile(path)
	if err != nil || !strings.Contains(string(text), "someone@private.example") {
		t.Error("the contact is lost")
	}
	for _, change := range [][2]string{
		{`"state": "active"`, `"state": "unknown"`}, {`"contact"`, `"contakt"`}, {sourceFormat, "x"},
		{`"operator": "Alpha"`, `"operator": " Alpha"`}, {`"host": "`, `"host": "a`}, {`"version": 1`, `"version": 0`},
	} {
		wrong := strings.Replace(string(text), change[0], change[1], 1)
		if wrong == string(text) {
			t.Fatalf("%q is not there", change[0])
		}
		if err := os.WriteFile(path, []byte(wrong), 0o600); err != nil {
			t.Fatal(err)
		}
		if _, err := Load(path); err == nil {
			t.Errorf("%q is accepted", change[1])
		}
	}
}

func TestOnlyTheLastListCountsAsPublished(t *testing.T) {
	d := newDesk(t)
	d.add(newMember(t, "watcher", "Alpha"), "")
	first, _ := d.sign(Options{Versions: firstVersions})
	d.add(newMember(t, "gateway", "Beta"), "")
	second, _ := d.sign(Options{})
	if err := d.s.Published(lists.Servers, first.File, d.trusted, d.now); err == nil {
		t.Error("an old file counts")
	}
	if slices.ContainsFunc(d.s.Servers, func(s *Server) bool { return !s.Known.IsZero() }) {
		t.Error("a server is known without a publication")
	}
	d.publish(second)
	for _, s := range d.s.Servers {
		if !s.Known.Equal(d.now) {
			t.Errorf("%s is not known", s)
		}
	}
	if err := d.s.Published(lists.Phones, second.File, d.trusted, d.now); err == nil {
		t.Error("one list counts for the other")
	}
}
