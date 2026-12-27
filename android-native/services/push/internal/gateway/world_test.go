package gateway

import (
	"context"
	"strconv"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"echo/push/internal/testkit"
)

type fields = testkit.Fields

// google answers like FCM and remembers the requests.
type google struct {
	mu      sync.Mutex
	answers []error // the last one stays
	sent    []request
}

type request struct {
	at       time.Time
	endpoint string
	code     string
}

func (f *google) deliver(_ context.Context, sub *Subscription, code string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.sent = append(f.sent, request{time.Now(), sub.Endpoint, code})
	if len(f.answers) == 0 {
		return nil
	}
	answer := f.answers[0]
	if len(f.answers) > 1 {
		f.answers = f.answers[1:]
	}
	return answer
}

func (f *google) answer(answers ...error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.answers = answers
}

func (f *google) requests() []request {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.sent
}

func (f *google) count() int { return len(f.requests()) }

// world is a Gateway in simulated time, with one phone.
type world struct {
	*testkit.Servers
	t      *testing.T
	box    string
	google *google
	g      *Gateway
}

func newWorld(t *testing.T, jitter time.Duration, capacity int) *world {
	t.Helper()
	s := testkit.NewServers(t)
	x := &world{Servers: s, t: t, box: s.Grant(t), google: &google{}}
	g, err := New(s.G, x.google.deliver, jitter, capacity)
	if err != nil {
		t.Fatal(err)
	}
	x.g = g
	t.Cleanup(g.Close)
	return x
}

// simulated runs a test with a Gateway whose clock only moves when the test sleeps.
func simulated(t *testing.T, jitter time.Duration, capacity int, test func(*world)) {
	t.Helper()
	synctest.Test(t, func(t *testing.T) { test(newWorld(t, jitter, capacity)) })
}

const someCode = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

func (x *world) accept(box, watcher string) {
	x.t.Helper()
	if err := x.g.Accept(box, nil, watcher); err != nil {
		x.t.Fatal(err)
	}
}

func (x *world) confirm(box string) {
	x.t.Helper()
	code := someCode
	if err := x.g.Accept(box, &code, ""); err != nil {
		x.t.Fatal(err)
	}
}

// other is an envelope for another phone.
func (x *world) other(number int) string {
	x.t.Helper()
	return x.Grant(x.t, fields{"endpoint": testkit.Endpoint + strconv.Itoa(number)})
}

func (x *world) sent(want int) {
	x.t.Helper()
	synctest.Wait()
	if got := x.google.count(); got != want {
		x.t.Fatalf("%d requests to Google, want %d", got, want)
	}
}

func (x *world) stats(want Stats) {
	x.t.Helper()
	synctest.Wait()
	if got := x.g.Stats(); got != want {
		x.t.Fatalf("%+v, want %+v", got, want)
	}
}

// refused is the number of grants that Google has rejected.
func (x *world) refused() int {
	synctest.Wait()
	x.g.mu.Lock()
	defer x.g.mu.Unlock()
	if len(x.g.gone) != x.g.refusals.Len() {
		x.t.Error("the list of refusals is damaged")
	}
	return len(x.g.gone)
}
