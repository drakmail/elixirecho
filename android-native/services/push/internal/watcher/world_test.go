package watcher

import (
	"context"
	"encoding/hex"
	"encoding/json/v2"
	"fmt"
	"slices"
	"testing"
	"time"

	"github.com/btcsuite/btcd/btcec/v2"

	"echo/push/internal/common"
	"echo/push/internal/testkit"
)

type fields = testkit.Fields

// world is a pair of servers, a phone and a Watcher, like PushBase in test_push.py.
type world struct {
	*testkit.Servers
	t       *testing.T
	gid     string
	wid     string
	tag     string
	token   string
	box     string
	wake    hash
	expires int64
	watch   *Watcher
}

func newWorld(t *testing.T, change ...func(*Options)) *world {
	t.Helper()
	s := testkit.NewServers(t)
	x := &world{
		Servers: s, t: t, gid: s.G.Public.ID, wid: s.W.Public.ID,
		tag: random16(), token: owner(), box: s.Grant(t), wake: hash(testkit.Bytes(32)),
		expires: time.Now().Unix() + 13*86400,
	}
	x.watch = x.newWatcher(memory, change...)
	return x
}

func random16() string { return hex.EncodeToString(testkit.Bytes(16)) }
func owner() string    { return common.Encode(testkit.Bytes(32)) }

func (x *world) newWatcher(path string, change ...func(*Options)) *Watcher {
	x.t.Helper()
	options := Defaults()
	options.Jitter = 0
	for _, f := range change {
		f(&options)
	}
	w, err := New(x.W, path, []string{x.gid}, options)
	if err != nil {
		x.t.Fatal(err)
	}
	x.t.Cleanup(func() { w.Close() })
	return w
}

func (x *world) fill(changes []fields) fields {
	return testkit.With(fields{
		"op": "set", "owner": x.token, "expires": x.expires, "box": x.box, "gateway": x.gid,
		"tag": x.tag, "wake": common.Encode(x.wake[:]), "pace": 120,
	}, changes...)
}

func (x *world) ask(rev int64, changes ...fields) string {
	x.t.Helper()
	return x.Command(x.t, testkit.With(x.fill(changes), fields{"revision": rev}))
}

// code is what the Watcher would send to the phone. It depends only on its key.
func (x *world) code(changes ...fields) string {
	x.t.Helper()
	f := x.fill(changes)
	chat, err := parseLabel(f["tag"].(string))
	if err != nil {
		x.t.Fatal(err)
	}
	return x.watch.code(ownerHash(x.t, f["owner"].(string)), chat, f["gateway"].(string),
		f["expires"].(int64), f["box"].(string))
}

func ownerHash(t testing.TB, token string) hash {
	t.Helper()
	raw, err := common.Decode(token)
	if err != nil {
		t.Fatal(err)
	}
	var h hash
	if _, err := hex.Decode(h[:], []byte(common.Digest(raw))); err != nil {
		t.Fatal(err)
	}
	return h
}

// request is a registration of a phone that has received its code.
func (x *world) request(rev int64, changes ...fields) string {
	x.t.Helper()
	return x.ask(rev, append([]fields{{"code": x.code(changes...)}}, changes...)...)
}

func (x *world) drop(rev int64, changes ...fields) string {
	x.t.Helper()
	return x.dropWith(rev, x.code(changes...), changes...)
}

func (x *world) dropWith(rev int64, code string, changes ...fields) string {
	x.t.Helper()
	f := x.fill(changes)
	lease := fmt.Sprintf("%s|%s|%d|%s", f["tag"], f["gateway"], f["expires"], f["box"])
	return x.Command(x.t, fields{
		"op": "drop", "owner": f["owner"], "revision": rev, "expires": x.expires,
		"lease": common.Digest([]byte(lease)), "code": code,
	})
}

// accepts, ignores and rejects are the three results of a command.
func accepts(t *testing.T, w *Watcher, command string) {
	t.Helper()
	if changed, err := w.command(command, true); err != nil || !changed {
		t.Fatalf("not accepted: %v, %v", changed, err)
	}
}

func ignores(t *testing.T, w *Watcher, command string) {
	t.Helper()
	if changed, err := w.command(command, true); err != nil || changed {
		t.Fatalf("not ignored: %v, %v", changed, err)
	}
}

func rejects(t *testing.T, w *Watcher, command string) {
	t.Helper()
	if _, err := w.command(command, true); err == nil {
		t.Fatal("not rejected")
	}
}

// stranger is a key without a mark. One of 2048 keys has one by chance.
func (x *world) stranger() *btcec.PrivateKey {
	for {
		key := testkit.Key(x.t)
		public := testkit.PubKey(key)
		if !testkit.Marked(x.wake, public, loud) && !testkit.Marked(x.wake, public, quiet) {
			return key
		}
	}
}

// event is a message in a chat. Without a key it comes from a stranger.
func (x *world) event(tag string, key *btcec.PrivateKey) testkit.Event {
	x.t.Helper()
	if key == nil {
		key = x.stranger()
	}
	return testkit.Sign(x.t, tag, testkit.MLS(1), time.Now(), key)
}

func (x *world) control(command string) testkit.Event {
	x.t.Helper()
	return testkit.Sign(x.t, x.wid, command, time.Now(), nil)
}

func observe(t testing.TB, w *Watcher, event any, live bool, allowed ...string) error {
	t.Helper()
	raw, err := parseEvent(testkit.JSON(t, event))
	if err != nil {
		return err
	}
	if len(allowed) == 0 {
		return w.observe(raw, live, nil)
	}
	return w.observe(raw, live, func(l label) bool { return slices.Contains(allowed, l.String()) })
}

func sees(t testing.TB, w *Watcher, event any, live bool) {
	t.Helper()
	if err := observe(t, w, event, live); err != nil {
		t.Fatal(err)
	}
}

func (w *Watcher) allLabels() []string {
	var result []string
	labels, _ := w.labels()
	for _, l := range labels {
		result = append(result, l.String())
	}
	slices.Sort(result)
	return result
}

func isLabels(t testing.TB, w *Watcher, want ...string) {
	t.Helper()
	slices.Sort(want)
	if got := w.allLabels(); !slices.Equal(got, want) {
		t.Fatalf("labels %v, want %v", got, want)
	}
}

// due has the envelopes of every signal that the workers would send at this moment.
func due(w *Watcher, later ...time.Duration) []string {
	w.mu.Lock()
	defer w.mu.Unlock()
	now := w.clock()
	for _, more := range later {
		now += more
	}
	var found []string
	for _, o := range w.outboxes {
		for {
			item, _ := w.nextSignal(o, now)
			if item == nil {
				break
			}
			found = append(found, item.box)
		}
	}
	return found
}

func isDue(t testing.TB, got []string, want ...string) {
	t.Helper()
	if !slices.Equal(got, want) {
		t.Fatalf("%d signals, want %d", len(got), len(want))
	}
}

func codes(w *Watcher) []*probe {
	w.mu.Lock()
	defer w.mu.Unlock()
	var found []*probe
	for {
		p, _ := w.nextProbe(w.clock())
		if p == nil {
			return found
		}
		found = append(found, p)
	}
}

func (w *Watcher) lease(t testing.TB, token string) *lease {
	t.Helper()
	l := w.leases[ownerHash(t, token)]
	if l == nil {
		t.Fatal("no such subscription")
	}
	return l
}

func (w *Watcher) records(t testing.TB) (all, labels int, revisions int64) {
	t.Helper()
	err := w.store.conn.QueryRowContext(context.Background(),
		"SELECT count(*), count(label), coalesce(sum(revision),0) FROM phones",
	).Scan(&all, &labels, &revisions)
	if err != nil {
		t.Fatal(err)
	}
	return all, labels, revisions
}

func must[T any](t testing.TB, value T, err error) T {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
	return value
}

func decodeJSON(t testing.TB, data []byte, into any) {
	t.Helper()
	if err := json.Unmarshal(data, into); err != nil {
		t.Fatal(err)
	}
}
