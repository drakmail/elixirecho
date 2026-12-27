// Package gateway is a local Web Push gateway. It never receives chat labels or messages.
//
// A Watcher hands over a sealed envelope with the address of a phone and learns nothing about the
// phone or about the answer of Google.
package gateway

import (
	"container/heap"
	"container/list"
	"context"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"errors"
	"math"
	mathrand "math/rand/v2"
	"strings"
	"sync"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/limits"
)

const (
	deliveryContext = "echo/push/v2/delivery"

	gap       = 12 * time.Second
	attempts  = 3
	settle    = 6 * time.Second // FCM may refuse a new address for a few seconds after registration
	maxPosts  = 32              // parallel requests to FCM
	throttled = 5               // consecutive refusals before everything waits
	busyPause = 15 * time.Second

	longestSilence = time.Minute // between two attempts to reach Google at all

	// Confirmations of one Watcher that wait for Google. Its own limits and the usual delays give
	// less than that, so it matters only while Google refuses for a long time.
	maxCodes = 4000
)

// The pauses after a request that got no answer. Google keeps a signal for 90 seconds, and later the
// phone will have asked for another code.
var repeats = []time.Duration{3 * time.Second, 10 * time.Second, 30 * time.Second}

// One phone. All its chats share these limits, whatever the Watchers send.
var (
	wakeRate    = limits.NewRate(30, time.Minute)
	confirmRate = limits.NewRate(32, 900*time.Second)
)

var (
	// ErrGone means that the push service rejected this subscription permanently.
	ErrGone = errors.New("the subscription is gone")
	// ErrRefused means that the push service answered with something else than a success.
	ErrRefused = errors.New("the push service refused the request")
)

// Subscription is the address of a phone.
type Subscription struct {
	Endpoint string
	Expires  int64
	auth     []byte
	key      *ecdh.PublicKey
}

// Deliver sends a signal, or a code if there is one. It returns nil, ErrGone, ErrRefused, a
// *limits.Busy or an error of the network, after which nobody knows whether the signal has arrived.
type Deliver func(ctx context.Context, sub *Subscription, code string) error

type Stats struct {
	Sent, Failed, Combined, Limited int
}

type fingerprint [16]byte

// phone is the recent activity of one endpoint. Known only by a keyed hash, in memory.
type phone struct {
	watcher string
	wake    time.Duration
	confirm time.Duration
	free    time.Duration
	waiting bool
}

func (p *phone) idle(now time.Duration) bool {
	return !p.waiting && max(p.wake, p.confirm, p.free) <= now
}

// job is a request to Google that waits for its time.
type job struct {
	at      time.Duration
	order   uint64
	sub     *Subscription
	code    string
	watcher string
	grant   fingerprint
	phone   *phone
	attempt int // answers that asked to come again
	lost    int // requests without an answer
}

func (j *job) isCode() bool { return j.code != "" }

type jobs []*job

func (j jobs) Len() int { return len(j) }
func (j jobs) Less(a, b int) bool {
	if j[a].at != j[b].at {
		return j[a].at < j[b].at
	}
	return j[a].order < j[b].order
}
func (j jobs) Swap(a, b int) { j[a], j[b] = j[b], j[a] }
func (j *jobs) Push(x any)   { *j = append(*j, x.(*job)) }
func (j *jobs) Pop() any {
	old := *j
	last := old[len(old)-1]
	old[len(old)-1] = nil
	*j = old[:len(old)-1]
	return last
}

type refusal struct {
	grant fingerprint
	until time.Duration
}

// Gateway has the state of the role. A lock guards all of it. Nothing is written to disk.
type Gateway struct {
	box      *common.Box
	id       string
	deliver  Deliver
	jitter   time.Duration
	capacity int // phones for each Watcher
	posts    int
	repeats  []time.Duration
	start    time.Time
	salt     [32]byte
	uniform  func(low, high time.Duration) time.Duration

	mu          sync.Mutex
	phones      map[fingerprint]*phone
	used        map[string]int
	codes       map[string]int
	jobs        jobs
	order       uint64
	posting     int
	gone        map[fingerprint]*list.Element
	refusals    list.List // the oldest first
	lastCleanup time.Duration
	throttled   int
	silent      int // requests in a row without any answer
	pause       time.Duration
	stats       Stats

	changed chan struct{}
	cancel  context.CancelFunc
	tasks   sync.WaitGroup
}

// New starts a Gateway. Close stops it.
func New(keys *common.Keys, deliver Deliver, jitter time.Duration, capacity int) (*Gateway, error) {
	g, err := prepare(keys, deliver, jitter, capacity)
	if err == nil {
		g.run()
	}
	return g, err
}

func prepare(
	keys *common.Keys, deliver Deliver, jitter time.Duration, capacity int,
) (*Gateway, error) {
	box, err := keys.Box(common.RoleGateway, deliveryContext)
	if err != nil {
		return nil, err
	}
	if jitter < 0 || jitter > 10*time.Second || capacity < 1 {
		return nil, errors.New("wrong limits")
	}
	g := &Gateway{
		box: box, id: keys.Public.ID, deliver: deliver, jitter: jitter, capacity: capacity,
		posts: maxPosts, repeats: repeats, start: time.Now(), uniform: uniform,
		phones: map[fingerprint]*phone{}, used: map[string]int{}, codes: map[string]int{},
		gone: map[fingerprint]*list.Element{}, changed: make(chan struct{}, 1),
	}
	rand.Read(g.salt[:])
	return g, nil
}

func (g *Gateway) run() {
	ctx, cancel := context.WithCancel(context.Background())
	g.cancel = cancel
	g.tasks.Go(func() { g.dispatch(ctx) })
}

// Capacity is the number of phones for each Watcher.
const Capacity = 10000

func uniform(low, high time.Duration) time.Duration {
	return low + time.Duration(mathrand.Int64N(int64(high-low)+1))
}

func (g *Gateway) clock() time.Duration {
	return time.Since(g.start)
}

func (g *Gateway) hash(text string) (f fingerprint) {
	mac := hmac.New(sha256.New, g.salt[:])
	mac.Write([]byte(text))
	copy(f[:], mac.Sum(nil))
	return f
}

func (g *Gateway) Stats() Stats {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.stats
}

// Phones is how many phones have had a signal lately.
func (g *Gateway) Phones() int {
	g.mu.Lock()
	defer g.mu.Unlock()
	return len(g.phones)
}

// ID is the identifier in the catalog.
func (g *Gateway) ID() string { return g.id }

func isCode(text string) bool {
	return len(text) == 30 && !strings.ContainsFunc(text, func(c rune) bool {
		return !alphanumeric(c) && c != '-' && c != '_'
	})
}

func alphanumeric(c rune) bool {
	return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
}

func isEndpoint(text string) bool {
	path, found := strings.CutPrefix(text, "https://fcm.googleapis.com/")
	if !found {
		return false
	}
	name, found := strings.CutPrefix(path, "fcm/send/")
	if !found {
		name, found = strings.CutPrefix(path, "wp/")
	}
	return found && len(name) >= 1 && len(name) <= 1024 &&
		!strings.ContainsFunc(name, func(c rune) bool {
			return !alphanumeric(c) && !strings.ContainsRune("._:=-", c)
		})
}

// open reads the envelope of a phone.
func (g *Gateway) open(box string) (*Subscription, error) {
	clear, err := g.box.Open(box)
	if err != nil {
		return nil, err
	}
	return g.read(clear)
}

func (g *Gateway) read(clear []byte) (*Subscription, error) {
	fields, err := common.Object(clear)
	if err != nil || len(fields) != 5 {
		return nil, common.ErrRejected
	}
	var texts [4]string
	for i, name := range []string{"endpoint", "auth", "p256dh", "gateway"} {
		if texts[i], err = common.Text(fields[name]); err != nil {
			return nil, err
		}
	}
	sub := &Subscription{Endpoint: texts[0]}
	if sub.Expires, err = common.Integer(fields["expires"]); err != nil {
		return nil, err
	}
	now := time.Now().Unix()
	if texts[3] != g.id || sub.Expires <= now || sub.Expires > now+common.Lease+600 ||
		!isEndpoint(sub.Endpoint) {
		return nil, common.ErrRejected
	}
	if sub.auth, err = common.Decode(texts[1]); err != nil || len(sub.auth) != 16 {
		return nil, common.ErrRejected
	}
	point, err := common.Decode(texts[2])
	if err != nil {
		return nil, err
	}
	// Accepts only 65 bytes that begin with 4 and are a point of the curve.
	if sub.key, err = ecdh.P256().NewPublicKey(point); err != nil {
		return nil, common.ErrRejected
	}
	return sub, nil
}

// Accept takes an envelope of a Watcher, with a code if it is a confirmation. It returns
// *limits.Busy if this Watcher has too many phones, and another error if the request is wrong.
func (g *Gateway) Accept(box string, code *string, watcher string) error {
	if len(box) > 8192 || code != nil && !isCode(*code) {
		return common.ErrRejected
	}
	// Remember a rejected encrypted grant briefly. A new grant, even for the same phone, remains
	// independent. Never persist an endpoint or reveal the FCM status to the Watcher. A
	// confirmation is always tried: it has its own limits, and the address may be only too new.
	grant := g.hash(box)
	if code == nil {
		g.mu.Lock()
		entry := g.gone[grant]
		if entry != nil && entry.Value.(refusal).until > g.clock() {
			g.stats.Combined++
			g.mu.Unlock()
			return nil
		}
		g.mu.Unlock()
	}
	sub, err := g.open(box)
	if err != nil {
		return err
	}
	key := g.hash(sub.Endpoint)
	g.mu.Lock()
	defer g.mu.Unlock()
	now := g.clock()
	if now-g.lastCleanup >= 15*time.Second {
		g.cleanup(now)
	}
	p, err := g.phone(key, watcher, now)
	if err != nil {
		return err
	}
	delay := g.uniform(0, g.jitter)
	if code != nil {
		// A limit is not reported. The phone asks again later.
		if confirmRate.Ready(p.confirm, now) > now || g.codes[watcher] >= maxCodes {
			g.stats.Limited++
			return nil
		}
		p.confirm = confirmRate.Spend(p.confirm, now)
		g.codes[watcher]++
		g.add(&job{at: now + delay, sub: sub, code: *code, watcher: watcher, grant: grant, phone: p})
		return nil
	}
	if p.waiting {
		g.stats.Combined++
		return nil
	}
	// One pending signal per phone. A signal over the limit is late, not lost: the notification is
	// the same for every message.
	p.waiting = true
	at := max(wakeRate.Ready(p.wake, now), p.free) + delay
	g.add(&job{at: at, sub: sub, watcher: watcher, grant: grant, phone: p})
	return nil
}

// The following functions need the lock.

func (g *Gateway) cleanup(now time.Duration) {
	g.lastCleanup = now
	for key, p := range g.phones {
		if p.idle(now) {
			g.forget(key, p)
		}
	}
	for entry := g.refusals.Front(); entry != nil; {
		next := entry.Next()
		if old := entry.Value.(refusal); old.until <= now {
			g.refusals.Remove(entry)
			delete(g.gone, old.grant)
		}
		entry = next
	}
}

func (g *Gateway) forget(key fingerprint, p *phone) {
	delete(g.phones, key)
	if g.used[p.watcher]--; g.used[p.watcher] == 0 {
		delete(g.used, p.watcher)
	}
}

func (g *Gateway) phone(key fingerprint, watcher string, now time.Duration) (*phone, error) {
	if p := g.phones[key]; p != nil {
		return p, nil
	}
	// Look for expired entries before refusing, but not on every request.
	if g.used[watcher] >= g.capacity && now-g.lastCleanup >= time.Second {
		g.cleanup(now)
	}
	if g.used[watcher] >= g.capacity {
		return nil, &limits.Busy{After: busyPause}
	}
	p := &phone{watcher: watcher}
	g.phones[key] = p
	g.used[watcher]++
	return p, nil
}

func (g *Gateway) refuse(grant fingerprint, until time.Duration) {
	if entry := g.gone[grant]; entry != nil {
		entry.Value = refusal{grant, until}
		return
	}
	g.gone[grant] = g.refusals.PushBack(refusal{grant, until})
	if g.refusals.Len() > g.capacity {
		oldest := g.refusals.Front()
		g.refusals.Remove(oldest)
		delete(g.gone, oldest.Value.(refusal).grant)
	}
}

func (g *Gateway) add(j *job) {
	g.order++
	j.order = g.order
	heap.Push(&g.jobs, j)
	g.notify()
}

func (g *Gateway) notify() {
	select {
	case g.changed <- struct{}{}:
	default:
	}
}

// done forgets a job after its last attempt.
func (g *Gateway) done(j *job, now time.Duration) {
	if !j.isCode() {
		j.phone.free = now + gap
		j.phone.waiting = false
	} else if g.codes[j.watcher]--; g.codes[j.watcher] == 0 {
		delete(g.codes, j.watcher)
	}
}

// due starts the requests whose time has come and returns the time to wait for the next one.
func (g *Gateway) due(ctx context.Context) time.Duration {
	g.mu.Lock()
	defer g.mu.Unlock()
	now := g.clock()
	// Few parallel requests. The others wait here, where waiting is not a timeout. While Google cannot
	// be reached, a single one tries, and the others lose nothing.
	posts := g.posts
	if g.silent >= throttled {
		posts = 1
	}
	for len(g.jobs) > 0 && g.posting < posts {
		j := g.jobs[0]
		if j.at > now {
			return j.at - now
		}
		if g.pause > now {
			g.order++
			j.at, j.order = g.pause+g.uniform(0, 5*time.Second), g.order
			heap.Fix(&g.jobs, 0)
			continue
		}
		heap.Pop(&g.jobs)
		g.posting++
		g.tasks.Go(func() { g.post(ctx, j) })
	}
	return time.Hour
}

// The functions below work without the lock.

func (g *Gateway) dispatch(ctx context.Context) {
	for {
		timer := time.NewTimer(g.due(ctx))
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-timer.C:
		case <-g.changed:
			timer.Stop()
		}
	}
}

func (g *Gateway) post(ctx context.Context, j *job) {
	expired := j.sub.Expires <= time.Now().Unix()
	var err error
	if !expired {
		if !j.isCode() && j.attempt+j.lost == 0 {
			g.mu.Lock()
			j.phone.wake = wakeRate.Spend(j.phone.wake, g.clock())
			g.mu.Unlock()
		}
		err = g.deliver(ctx, j.sub, j.code)
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	defer g.notify()
	g.posting--
	now := g.clock()
	if expired || ctx.Err() != nil {
		g.done(j, now)
		return
	}
	if pause, again := g.answer(j, err, now); again {
		j.at = now + pause
		g.add(j)
		return
	}
	g.done(j, now)
}

// answer counts the result of a request and decides whether to repeat it.
func (g *Gateway) answer(j *job, err error, now time.Duration) (pause time.Duration, again bool) {
	var busy *limits.Busy
	switch {
	case err == nil:
		g.throttled, g.silent = 0, 0
		g.stats.Sent++
		return 0, false
	case errors.Is(err, ErrGone):
		g.throttled, g.silent = 0, 0
		if j.isCode() {
			if j.attempt == 0 {
				j.attempt++
				return g.uniform(settle, 2*settle), true
			}
			break
		}
		left := time.Duration(min(600, j.sub.Expires-time.Now().Unix())) * time.Second
		if left > 0 {
			g.refuse(j.grant, now+left)
		}
	case errors.Is(err, ErrRefused):
		g.throttled, g.silent = 0, 0
	case errors.As(err, &busy):
		g.silent = 0
		g.throttled++
		if g.throttled >= throttled {
			g.pause = now + busy.After
		}
		if j.isCode() && busy.After > time.Minute {
			break // by then the phone will have asked again
		}
		if j.attempt+1 < attempts {
			j.attempt++
			return busy.After<<(j.attempt-1) + g.uniform(0, 5*time.Second), true
		}
	case len(g.repeats) > 0:
		g.silent++
		if g.silent >= throttled {
			g.pause = max(g.pause, now+min(longestSilence, time.Duration(g.silent)*time.Second))
		}
		if at, again := g.repeat(j, now); again {
			return at - now, true
		}
	}
	g.stats.Failed++
	return 0, false
}

// repeat finds the time for a request that got no answer. It may have reached the phone all the
// same, so each repetition also counts for the limits of the phone.
func (g *Gateway) repeat(j *job, now time.Duration) (at time.Duration, again bool) {
	if j.lost >= len(g.repeats) {
		return 0, false
	}
	at = now + g.repeats[j.lost] + g.uniform(0, g.repeats[j.lost]/2)
	p := j.phone
	if j.isCode() {
		if confirmRate.Ready(p.confirm, now) > now {
			return 0, false
		}
		p.confirm = confirmRate.Spend(p.confirm, now)
	} else {
		at = max(at, wakeRate.Ready(p.wake, now))
		p.wake = wakeRate.Spend(p.wake, now)
	}
	j.lost++
	return at, true
}

// Close gives requests in flight a chance, but does not wait for long delays.
func (g *Gateway) Close() {
	limit := g.jitter + time.Second
	end := g.clock() + limit
	for g.clock() < end {
		g.mu.Lock()
		next := time.Duration(math.MaxInt64)
		if len(g.jobs) > 0 {
			next = g.jobs[0].at
		}
		waiting := g.posting > 0 || next <= end && g.pause < end
		g.mu.Unlock()
		if !waiting {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	g.cancel()
	g.tasks.Wait()
}
