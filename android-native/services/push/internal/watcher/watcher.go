package watcher

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/json/jsontext"
	"errors"
	"fmt"
	"math/rand/v2"
	"slices"
	"sync"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/limits"
)

const (
	prefix       = "echo-push:2:"
	leaseContext = "echo/push/v2/lease"

	probeTTL = 600 * time.Second
	gap      = 15 * time.Second
	attempts = 3

	// Only as many renewals can be answered before they are too old.
	maxRenewals = 4000
	maxFresh    = 2000
	maxAgain    = 1000
	maxRecent   = 50000
)

var (
	// Marked messages of members.
	quickRate = limits.NewRate(20, time.Minute)
	// Events without a mark come from other clients or from strangers. The text of a notification
	// never changes, so late or combined signals lose nothing. A phone that has found junk in a
	// chat chooses a slower pace for it.
	paces = map[int64]limits.Rate{
		120:  limits.NewRate(20, 120*time.Second),
		900:  limits.NewRate(5, 900*time.Second),
		3600: limits.NewRate(1, 3600*time.Second),
	}
	// The same events over days, in case nobody opens Echo to look at them.
	longRate    = limits.NewRate(120, 600*time.Second)
	changeRate  = limits.NewRate(10, 600*time.Second)
	renewalRate = limits.NewRate(3, 3600*time.Second)
)

// Options are the limits of a Watcher. Only tests change them.
type Options struct {
	Capacity  int // subscriptions, including the notes about removed ones
	MaxLabels int
	MaxGroups int // secrets of one chat
	MaxGroup  int // phones with the same secret
	Jitter    time.Duration
	Probes    int // confirmations in a second
	Signals   int // parallel requests to one Gateway
	Confirms  int
}

func Defaults() Options {
	return Options{
		Capacity: 50000, MaxLabels: 5000, MaxGroups: 256, MaxGroup: 256,
		Jitter: 10 * time.Second, Probes: 5, Signals: 16, Confirms: 4,
	}
}

type state uint8

const (
	idle    state = iota
	planned       // in the heap of its Gateway
	ready         // its time has come, but no worker was free
)

// lease is a subscription. The envelope is only in the database.
type lease struct {
	owner    hash
	revision int64
	expiry   int64
	pace     int64
	group    *group
	gateway  *outbox

	// Only in memory. At most one signal waits for each lease.
	fast, slow, long, free, changes, asked time.Duration

	due   time.Duration
	order uint64
	index int
	state state
	quick bool
	tries uint8
}

type chat struct {
	label  label
	groups []*group
}

// group has the phones that gave the same secret of a chat.
type group struct {
	chat   *chat
	wake   hash
	leases []*lease
}

func (c *chat) group(wake hash) *group {
	for _, g := range c.groups {
		if g.wake == wake {
			return g
		}
	}
	return nil
}

// removal remembers that an owner has dropped a subscription until all older commands expire.
type removal struct {
	revision, expiry int64
	changes          time.Duration
}

type delayed struct {
	at    time.Duration
	probe *probe
}

// Watcher has the state of the role. A lock guards all of it. Signatures and envelopes are checked
// without the lock, so a busy relay does not hold the others.
type Watcher struct {
	control label
	box     *common.Box
	secret  hash
	options Options
	start   time.Time
	uniform func(limit time.Duration) time.Duration
	blocks  int // chats in one subscription at a relay

	mu       sync.Mutex
	store    *store
	leases   map[hash]*lease
	dropped  map[hash]removal
	chats    map[label]*chat
	expires  int64 // no record expires earlier
	version  int64 // changes with the set of chats
	seen     *recent
	marks    *recent
	outboxes map[string]*outbox
	order    uint64
	renewals *line
	fresh    *lottery
	again    []delayed
	renewing *limits.Bucket
	asking   *limits.Bucket
	synced   map[string]bool
	refused  map[string]int // chats that a relay does not serve now
	launch   func(*outbox)  // starts the worker of a Gateway while the Watcher runs
	alive    int64
	probes   chan struct{}

	broken chan error
}

// New opens the database at the path. The Gateways are known by their identifiers alone.
func New(keys *common.Keys, path string, gateways []string, options Options) (*Watcher, error) {
	box, err := keys.Box(common.RoleWatcher, leaseContext)
	if err != nil {
		return nil, err
	}
	control, err := parseLabel(keys.Public.ID)
	if err != nil {
		return nil, errors.New("the identifier of the Watcher is damaged")
	}
	o := options
	if min(o.Capacity, o.MaxLabels, o.MaxGroups, o.MaxGroup, o.Probes, o.Signals, o.Confirms) < 1 ||
		o.Jitter < 0 {
		return nil, errors.New("wrong limits")
	}
	w := &Watcher{
		control: control, box: box, options: options, start: time.Now(), blocks: 1000,
		secret:  sha256.Sum256([]byte("echo/push/v2/code|" + keys.Secret)),
		uniform: uniform,
		leases:  map[hash]*lease{}, dropped: map[hash]removal{}, chats: map[label]*chat{},
		seen: newRecent(maxRecent), marks: newRecent(maxRecent),
		outboxes: map[string]*outbox{},
		renewals: newLine(maxRenewals), fresh: newLottery(maxFresh),
		renewing: limits.NewBucket(30, time.Second/time.Duration(o.Probes)),
		asking:   limits.NewBucket(30, time.Second/time.Duration(o.Probes)),
		synced:   map[string]bool{}, refused: map[string]int{},
		probes: make(chan struct{}, 1), broken: make(chan error, 1),
	}
	if err := w.Connect(gateways); err != nil {
		return nil, err
	}
	if w.store, err = openStore(path); err != nil {
		return nil, fmt.Errorf("cannot open the database: %w", err)
	}
	if err := w.load(); err != nil {
		w.store.close()
		return nil, fmt.Errorf("cannot read the database: %w", err)
	}
	return w, nil
}

// Connect replaces the set of known Gateways, also while the Watcher runs. Whatever concerns the other
// ones goes on.
//
// Subscriptions for a Gateway that is gone stay until they end or their phones remove them. They only
// send nothing. A mistake in the list then does no lasting harm: as soon as the Gateway is back, they
// work again.
func (w *Watcher) Connect(gateways []string) error {
	wanted := map[string]bool{}
	for _, id := range gateways {
		if !common.IsHex(id, 32) {
			return errors.New("the identifier of a Gateway is damaged")
		}
		wanted[id] = true
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	for id, o := range w.outboxes {
		if o.known && !wanted[id] {
			o.known = false
			o.clear()
		}
	}
	for id := range wanted {
		o := w.outboxes[id]
		if o == nil {
			o = newOutbox(id)
			w.outboxes[id] = o
		}
		o.known = true
		if w.launch != nil {
			w.launch(o)
		}
	}
	return nil
}

func (w *Watcher) load() (err error) {
	if w.alive, err = w.store.alive(); err != nil {
		return err
	}
	return w.store.load(time.Now().Unix(), func(r *row) error {
		owner, err := parseHash(r.owner)
		if err != nil {
			return errors.New("a damaged record")
		}
		if !r.label.Valid {
			w.dropped[owner] = removal{revision: r.revision, expiry: r.expiry}
			return nil
		}
		chat, err := parseLabel(r.label.String)
		if _, known := paces[r.pace.Int64]; err != nil || !known || len(r.wake) != 32 {
			return errors.New("a damaged record")
		}
		gateway := w.outboxes[r.gateway.String]
		if gateway == nil {
			gateway = newOutbox(r.gateway.String)
			w.outboxes[gateway.id] = gateway
		}
		l := &lease{
			owner: owner, revision: r.revision, expiry: r.expiry, pace: r.pace.Int64,
			gateway: gateway,
		}
		w.link(l, chat, hash(r.wake))
		return nil
	})
}

// Close writes everything down. The Watcher must have stopped.
func (w *Watcher) Close() error {
	w.mu.Lock()
	defer w.mu.Unlock()
	return errors.Join(w.store.checkpoint(), w.store.close())
}

// Chats is the number of chats that some phone listens to.
func (w *Watcher) Chats() int {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.expire()
	return len(w.chats)
}

func uniform(limit time.Duration) time.Duration {
	return time.Duration(rand.Int64N(int64(limit) + 1))
}

func (w *Watcher) clock() time.Duration {
	return time.Since(w.start)
}

// fail stops the Watcher. Without its database it could promise what it cannot keep.
func (w *Watcher) fail(err error) error {
	select {
	case w.broken <- fmt.Errorf("the database failed: %w", err):
	default:
	}
	return err
}

// Everything below needs the lock.

func (w *Watcher) link(l *lease, where label, wake hash) {
	c := w.chats[where]
	if c == nil {
		c = &chat{label: where}
		w.chats[where] = c
		w.version++
	}
	g := c.group(wake)
	if g == nil {
		g = &group{chat: c, wake: wake}
		c.groups = append(c.groups, g)
	}
	l.group = g
	g.leases = append(g.leases, l)
	w.leases[l.owner] = l
}

func (w *Watcher) unlink(l *lease) {
	l.gateway.forget(l)
	delete(w.leases, l.owner)
	g, c := l.group, l.group.chat
	i := slices.Index(g.leases, l)
	g.leases = slices.Delete(g.leases, i, i+1)
	if len(g.leases) == 0 {
		i := slices.Index(c.groups, g)
		c.groups = slices.Delete(c.groups, i, i+1)
	}
	if len(c.groups) == 0 {
		delete(w.chats, c.label)
		w.version++
	}
}

func (w *Watcher) expire() {
	now := time.Now().Unix()
	if w.expires > now {
		return
	}
	for _, l := range w.leases {
		if l.expiry <= now {
			w.unlink(l)
		}
	}
	for owner, gone := range w.dropped {
		if gone.expiry <= now {
			delete(w.dropped, owner)
		}
	}
	if err := w.store.deleteExpired(now); err != nil {
		w.fail(err)
	}
	w.expires = now + 3600
	for _, l := range w.leases {
		w.expires = min(w.expires, l.expiry)
	}
	for _, gone := range w.dropped {
		w.expires = min(w.expires, gone.expiry)
	}
}

// labels returns the chats to observe and the version of this set.
func (w *Watcher) labels() ([]label, int64) {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.expire()
	result := make([]label, 0, len(w.chats))
	for l := range w.chats {
		result = append(result, l)
	}
	return result, w.version
}

func (w *Watcher) cleanup() {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.expire()
	if len(w.synced) > 0 {
		w.alive = time.Now().Unix()
		if err := w.store.setAlive(w.alive); err != nil {
			w.fail(err)
		}
	}
	if err := w.store.checkpoint(); err != nil {
		w.fail(err)
	}
}

// Commands

// leaseID names a subscription for its owner, who can remove it later.
func leaseID(chat label, gateway string, expiry int64, box string) string {
	return common.Digest(fmt.Appendf(nil, "%s|%s|%d|%s", chat, gateway, expiry, box))
}

func (w *Watcher) proof(owner hash, lease string) []byte {
	mac := hmac.New(sha256.New, w.secret[:])
	mac.Write([]byte(owner.String() + "|" + lease))
	return mac.Sum(nil)[:16]
}

// code goes through Gateway and Google, so only this phone can return it.
//
// Nothing has to be stored for a request that is never confirmed. The first part lets the phone
// find its request. It depends on the envelope alone, because the Gateway could test a guess about
// the label.
func (w *Watcher) code(owner hash, chat label, gateway string, expiry int64, box string) string {
	sum := sha256.Sum256([]byte(box))
	return common.Encode(append(sum[:6:6], w.proof(owner, leaseID(chat, gateway, expiry, box))...))
}

// command is what a phone asks for.
type command struct {
	owner            hash
	revision, expiry int64
	drop             bool
	lease            string // of a drop
	proof            []byte // of a drop
	label            label
	gateway          string
	box              string
	wake             hash
	pace             int64
	code             *string // of a confirmed request
}

// parseCommand returns a command with owner, revision and expiry even if the rest is wrong. An old
// command is not an error, whatever it says.
func parseCommand(fields map[string]jsontext.Value) (c *command, head, rest error) {
	c = &command{}
	owner, err1 := secret32(fields["owner"])
	revision, err2 := common.Integer(fields["revision"])
	expiry, err3 := common.Integer(fields["expires"])
	if err1 != nil || err2 != nil || err3 != nil || revision <= 0 || revision >= 1<<62 {
		return nil, common.ErrRejected, nil
	}
	c.owner, c.revision, c.expiry = sha256.Sum256(owner[:]), revision, expiry
	return c, nil, c.parse(fields)
}

func secret32(value jsontext.Value) (h hash, err error) {
	text, err := common.Text(value)
	if err != nil {
		return h, err
	}
	data, err := common.Decode(text)
	if err != nil || len(data) != 32 {
		return h, common.ErrRejected
	}
	return hash(data), nil
}

func (c *command) parse(fields map[string]jsontext.Value) (err error) {
	only := func(names ...string) bool {
		for _, name := range names {
			if fields[name] == nil {
				return false
			}
		}
		return len(fields) == len(names)
	}
	op, err := common.Text(fields["op"])
	if err != nil {
		return err
	}
	switch op {
	case "drop":
		c.drop = true
		if !only("op", "owner", "revision", "expires", "lease", "code") {
			return common.ErrRejected
		}
		c.lease, err = common.Text(fields["lease"])
		if err != nil || !common.IsHex(c.lease, 64) {
			return common.ErrRejected
		}
		text, err := common.Text(fields["code"])
		if err != nil {
			return err
		}
		if c.proof, err = common.Decode(text); err != nil {
			return err
		}
		c.proof = c.proof[min(6, len(c.proof)):]
		return nil
	case "set":
		if value := fields["code"]; value != nil {
			text, err := common.Text(value)
			if err != nil {
				return err
			}
			c.code = &text
			delete(fields, "code")
		}
		if !only("op", "owner", "revision", "expires", "tag", "gateway", "box", "wake", "pace") {
			return common.ErrRejected
		}
		var texts [3]string
		for i, name := range []string{"tag", "gateway", "box"} {
			if texts[i], err = common.Text(fields[name]); err != nil {
				return err
			}
		}
		c.gateway, c.box = texts[1], texts[2]
		if c.label, err = parseLabel(texts[0]); err != nil {
			return err
		}
		if c.wake, err = secret32(fields["wake"]); err != nil {
			return err
		}
		if c.pace, err = common.Integer(fields["pace"]); err != nil {
			return err
		}
		box, err := common.Decode(c.box)
		if _, known := paces[c.pace]; err != nil || !known || len(box) < 64 || len(box) > 4096 {
			return common.ErrRejected
		}
		return nil
	}
	return common.ErrRejected
}

// command carries out a request of a phone. It returns false if nothing has changed.
func (w *Watcher) command(body string, live bool) (bool, error) {
	if len(body) > 8192 || len(body) < len(prefix) || body[:len(prefix)] != prefix {
		return false, common.ErrRejected
	}
	clear, err := w.box.Open(body[len(prefix):])
	if err != nil {
		return false, err
	}
	return w.execute(clear, live)
}

func (w *Watcher) execute(clear []byte, live bool) (bool, error) {
	fields, err := common.Object(clear)
	if err != nil {
		return false, err
	}
	c, head, rest := parseCommand(fields)
	if head != nil {
		return false, head
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	now := time.Now().Unix()
	if c.expiry <= now || c.expiry > now+common.Lease+600 {
		return false, common.ErrRejected
	}
	w.expire()
	old := w.leases[c.owner]
	gone, noted := w.dropped[c.owner]
	last, changes := gone.revision, gone.changes
	if old != nil {
		last, changes = old.revision, old.changes
	}
	switch {
	case c.revision <= last:
		return false, nil
	case rest != nil:
		return false, rest
	case c.drop:
		return w.drop(c, old, noted, changes, now)
	default:
		return w.set(c, old, changes, live)
	}
}

func (w *Watcher) drop(
	c *command, old *lease, noted bool, changes time.Duration, now int64,
) (bool, error) {
	clock := w.clock()
	if !hmac.Equal(c.proof, w.proof(c.owner, c.lease)) {
		return false, common.ErrRejected
	}
	// An active subscription can always be removed.
	if old == nil && changeRate.Ready(changes, clock) > clock {
		return false, common.ErrRejected
	}
	if old == nil && !noted && w.full() {
		return false, common.ErrRejected
	}
	// A drop may be seen first when replaying the control stream. Keep only a hash and revision
	// until all older commands expire.
	gone := removal{c.revision, now + common.Lease + 600, changeRate.Spend(changes, clock)}
	if err := w.store.note(c.owner, gone.revision, gone.expiry); err != nil {
		return false, w.fail(err)
	}
	if old != nil {
		w.unlink(old)
	}
	w.dropped[c.owner] = gone
	w.expires = min(w.expires, gone.expiry)
	return true, nil
}

func (w *Watcher) set(c *command, old *lease, changes time.Duration, live bool) (bool, error) {
	clock := w.clock()
	gateway := w.outboxes[c.gateway]
	if c.label == w.control || gateway == nil || !gateway.known {
		return false, common.ErrRejected
	}
	code := w.code(c.owner, c.label, c.gateway, c.expiry, c.box)
	if c.code == nil {
		// An old request from the history of a relay was answered long ago.
		if !live || !w.room(old, c.label, c.wake) {
			return false, common.ErrRejected
		}
		if old != nil {
			if renewalRate.Ready(old.asked, clock) > clock {
				return false, common.ErrRejected
			}
			old.asked = renewalRate.Spend(old.asked, clock)
		}
		w.ask(&probe{owner: c.owner, gateway: gateway, box: c.box, code: code, added: clock})
		return false, nil
	}
	if !hmac.Equal([]byte(*c.code), []byte(code)) || !w.room(old, c.label, c.wake) ||
		changeRate.Ready(changes, clock) > clock {
		return false, common.ErrRejected
	}
	l := &lease{
		owner: c.owner, revision: c.revision, expiry: c.expiry, pace: c.pace, gateway: gateway,
		changes: changeRate.Spend(changes, clock),
	}
	waiting, quick := false, false
	if old != nil {
		l.fast, l.long, l.free, l.asked = old.fast, old.long, old.free, old.asked
		if old.pace == c.pace {
			l.slow = old.slow
		}
		waiting, quick = old.state != idle, old.quick
		w.unlink(old)
	}
	delete(w.dropped, c.owner)
	w.link(l, c.label, c.wake)
	if err := w.store.save(l, c.box); err != nil {
		return false, w.fail(err)
	}
	w.expires = min(w.expires, l.expiry)
	if waiting {
		w.schedule(l, quick, clock)
	}
	return true, nil
}

// full tells whether there is no place for another record.
func (w *Watcher) full() bool {
	return len(w.leases)+len(w.dropped) >= w.options.Capacity
}

// room finds a place. An existing subscription always keeps its place in its chat.
//
// The limit of a chat counts each secret separately. A stranger who only knows the label cannot
// take the places of members.
func (w *Watcher) room(old *lease, where label, wake hash) bool {
	if old != nil && old.group.chat.label == where {
		return true
	}
	if old == nil && w.full() {
		return false
	}
	c := w.chats[where]
	if c == nil {
		return len(w.chats) < w.options.MaxLabels
	}
	g := c.group(wake)
	if g == nil {
		return len(c.groups) < w.options.MaxGroups
	}
	return len(g.leases) < w.options.MaxGroup
}

// Confirmations

func (w *Watcher) ask(p *probe) {
	if w.leases[p.owner] != nil {
		w.renewals.add(p)
	} else {
		w.fresh.add(p)
	}
	notify(w.probes)
}

func (w *Watcher) askAgain(now time.Duration) {
	left := w.again[:0]
	for _, item := range w.again {
		if item.at > now {
			left = append(left, item)
		} else if p := item.probe; !w.fresh.has(p.owner) && !w.renewals.has(p.owner) {
			w.ask(p)
		}
	}
	clear(w.again[len(left):])
	w.again = left
}

// nextProbe returns a confirmation to send, or the time to wait for one.
func (w *Watcher) nextProbe(now time.Duration) (*probe, time.Duration) {
	w.askAgain(now)
	wait := time.Hour
	for _, item := range w.again {
		wait = min(wait, item.at-now)
	}
	free := func(p *probe) bool { return p.gateway.probing < w.options.Confirms }
	for _, waiting := range []struct {
		draw func(func(*probe) bool) *probe
		size func() int
		rate *limits.Bucket
	}{
		{w.renewals.draw, w.renewals.items.Len, w.renewing},
		{w.fresh.draw, func() int { return len(w.fresh.items) }, w.asking},
	} {
		for waiting.size() > 0 {
			if at := waiting.rate.Ready(now); at > now {
				wait = min(wait, at-now)
				break
			}
			p := waiting.draw(free)
			if p == nil {
				break // the end of a delivery wakes us
			}
			if now-p.added < probeTTL {
				waiting.rate.Take(now)
				return p, 0
			}
		}
	}
	return nil, wait
}

// Events

// observe handles an event of a relay. An event that is no good is an error, but not a reason to
// leave the relay.
func (w *Watcher) observe(raw *rawEvent, live bool, allowed func(label) bool) error {
	// Relays repeat each other. Only checked events are remembered, so a copy with a known ID needs
	// no second look at its signature.
	if text, err := common.Text(raw.ID); err == nil {
		if id, err := parseHash(text); err == nil && id.String() == text {
			w.mu.Lock()
			seen := w.seen.has(id)
			w.mu.Unlock()
			if seen {
				return nil
			}
		}
	}
	now := time.Now().Unix()
	e, err := raw.verify(now, allowed)
	if err != nil {
		return err
	}
	isControl := e.label == w.control
	// Ignore replayed history and old signed events. Deduplicate across relays only after EOSE, so
	// a slow relay can't mask a live event.
	if !isControl && (!live || e.created < now-120) {
		return nil
	}
	w.mu.Lock()
	seen := w.seen.has(e.id) // another relay may have been faster
	w.seen.add(e.id)
	w.mu.Unlock()
	if seen {
		return nil
	}
	if isControl {
		_, err := w.command(e.content, live || e.created > now-int64(probeTTL/time.Second))
		return err
	}
	if isMessage(e.content) {
		w.signal(e.label, e.pubkey)
	}
	return nil
}

func (w *Watcher) signal(where label, pubkey hash) {
	w.mu.Lock()
	defer w.mu.Unlock()
	c := w.chats[where]
	if c == nil {
		return
	}
	now := w.clock()
	// Honest clients never use a key twice.
	unused := !w.marks.has(pubkey)
	for _, g := range c.groups {
		quick := unused && marked(&g.wake, &pubkey, loud)
		if quick {
			w.marks.add(pubkey)
		} else if marked(&g.wake, &pubkey, quiet) {
			continue
		}
		for _, l := range g.leases {
			w.schedule(l, quick, now)
		}
	}
}

func (w *Watcher) schedule(l *lease, quick bool, now time.Duration) {
	if l.state != idle && (l.quick || !quick) {
		return
	}
	var at time.Duration
	if quick {
		at = quickRate.Ready(l.fast, now)
	} else {
		at = max(paces[l.pace].Ready(l.slow, now), longRate.Ready(l.long, now))
	}
	// Each phone gets its own delay, so that Gateway and Google do not see the phones of one chat
	// at the same moment.
	w.plan(l, max(at, l.free)+w.uniform(w.options.Jitter), quick)
}

func (w *Watcher) plan(l *lease, at time.Duration, quick bool) {
	l.quick = quick
	if l.state == ready || l.state == planned && l.due <= at || !l.gateway.known {
		return
	}
	w.order++
	l.order = w.order
	l.gateway.put(l, at)
}

// signal is a lease whose time has come, with its envelope.
type signal struct {
	lease *lease
	box   string
}

// nextSignal returns a signal for this Gateway, or the time to wait for one.
func (w *Watcher) nextSignal(o *outbox, now time.Duration) (*signal, time.Duration) {
	for {
		l := o.take(now)
		if l == nil {
			break
		}
		if l.expiry <= time.Now().Unix() {
			continue
		}
		if l.quick {
			l.fast = quickRate.Spend(l.fast, now)
		} else {
			l.slow = paces[l.pace].Spend(l.slow, now)
			l.long = longRate.Spend(l.long, now)
		}
		l.free = now + gap
		box, err := w.store.box(l.owner)
		if err != nil {
			w.fail(err)
			break
		}
		return &signal{l, box}, 0
	}
	if len(o.heap) > 0 {
		return nil, o.heap[0].due - now
	}
	return nil, time.Hour
}
