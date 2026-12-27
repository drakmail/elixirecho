package watcher

import (
	"context"
	"encoding/hex"
	"errors"
	"math/rand/v2"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"echo/push/internal/gateway"
	"echo/push/internal/testkit"
)

// Known attacks and ordinary talks with both roles together, like test_abuse.py. The real workers
// run here in simulated time. Only this test knows both roles.

const quickLimit = 12 * time.Second // the random delay and two steps of the clock

type heard struct {
	at       time.Time
	endpoint string
	code     string
}

type abuse struct {
	*world
	mu       sync.Mutex
	signals  []heard
	requests int
}

// sent is everything that Google has got until now.
func (x *abuse) sent() []heard {
	x.mu.Lock()
	defer x.mu.Unlock()
	return x.signals
}

// simulated runs both roles, with the options of the Watcher.
func simulated(t *testing.T, change func(*Options), test func(*abuse)) {
	t.Helper()
	synctest.Test(t, func(t *testing.T) {
		if change == nil {
			change = func(o *Options) { o.Jitter = 10 * time.Second }
		}
		x := &abuse{world: newWorld(t, change)}
		g, err := gateway.New(x.G, func(_ context.Context, sub *gateway.Subscription, code string) error {
			x.mu.Lock()
			defer x.mu.Unlock()
			x.signals = append(x.signals, heard{time.Now(), sub.Endpoint, code})
			return nil
		}, 0, gateway.Capacity)
		if err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithCancel(t.Context())
		ended := make(chan error, 1)
		go func() {
			ended <- x.watch.Run(ctx, nil, func(_ context.Context, _, box, code string) error {
				x.mu.Lock()
				x.requests++
				x.mu.Unlock()
				var given *string
				if code != "" {
					given = &code
				}
				_ = g.Accept(box, given, "")
				return nil
			})
		}()
		test(x)
		cancel()
		if err := <-ended; err != nil {
			t.Error(err)
		}
		g.Close()
	})
}

func (x *abuse) chat() label {
	l, err := parseLabel(x.tag)
	return must(x.t, l, err)
}

func (x *abuse) junk(where label) {
	x.watch.signal(where, hash(testkit.Bytes(32)))
}

func second() {
	time.Sleep(time.Second)
	synctest.Wait()
}

// phone has its own address, chat secret and a confirmed registration.
func (x *abuse) phone(name string) (keys fields, endpoint string) {
	endpoint = "https://fcm.googleapis.com/wp/" + name
	return fields{"owner": owner(), "box": x.Grant(x.t, fields{"endpoint": endpoint})}, endpoint
}

func TestJunkInAPublicChatCannotDrainOrSilenceAPhone(t *testing.T) {
	simulated(t, nil, func(x *abuse) {
		accepts(x.t, x.watch, x.request(1))
		const hours = 6
		for range hours * 3600 {
			x.junk(x.chat())
			second()
		}
		// Twenty at once, then thirty an hour until the budget for days is over, and about five
		// that hit the mark by chance.
		x.mu.Lock()
		if most := 120 + 6*hours + 25; len(x.signals) > most || x.requests > most {
			x.t.Errorf("%d signals and %d requests in %d hours", len(x.signals), x.requests, hours)
		}
		x.mu.Unlock()
		// A message of a member still arrives in seconds.
		time.Sleep(61 * time.Second)
		synctest.Wait()
		before, started := len(x.sent()), time.Now()
		sees(x.t, x.watch, x.event(x.tag, testkit.MemberKey(x.t, x.wake, testkit.Loud)), true)
		for range 75 {
			x.junk(x.chat())
			second()
		}
		if len(x.sent()) <= before {
			x.t.Fatal("the message is not heard")
		}
		if late := x.sent()[before].at.Sub(started); late > quickLimit {
			x.t.Errorf("the message is heard after %v", late)
		}
	})
}

// talk returns the longest and the usual wait of one phone in a group of four. The share is the
// part of the messages that come from Echo for Android.
func talk(t *testing.T, pause, share float64) (longest, usual time.Duration) {
	simulated(t, nil, func(x *abuse) {
		luck := rand.New(rand.NewPCG(5, 0))
		keys, endpoint := x.phone(random16()[:8])
		accepts(x.t, x.watch, x.request(1, keys))
		var written []time.Time
		left := 5.0
		for range 3600 {
			if left--; left <= 0 {
				left = luck.ExpFloat64() * pause
				key := hash(testkit.Bytes(32))
				if luck.Float64() < share {
					key = testkit.MarkedBytes(x.wake, testkit.Loud)
				}
				x.watch.signal(x.chat(), key)
				written = append(written, time.Now())
			}
			second()
		}
		for range 200 {
			second()
		}
		var waits []time.Duration
		for _, at := range written {
			for _, signal := range x.sent() {
				if signal.endpoint == endpoint && !signal.at.Before(at) {
					waits = append(waits, signal.at.Sub(at))
					break
				}
			}
		}
		if len(waits) != len(written) || len(waits) == 0 {
			x.t.Fatalf("%d of %d messages are heard", len(waits), len(written))
		}
		slices.Sort(waits)
		longest, usual = waits[len(waits)-1], waits[len(waits)/2]
	})
	return longest, usual
}

func TestATalkOfAGroupIsHeardInTime(t *testing.T) {
	for _, c := range []struct {
		pause, share   float64
		longest, usual time.Duration
	}{
		{45, 1, 45, 12}, // everybody has Android
		{360, 1, 30, 12},
		{45, 0, 135, 60}, // everybody else has another client
		{360, 0, 30, 12},
		{45, 0.25, 135, 60},
	} {
		longest, usual := talk(t, c.pause, c.share)
		if longest > c.longest*time.Second || usual > c.usual*time.Second {
			t.Errorf("a message in %v s, %v from Android: %v at most, usually %v",
				c.pause, c.share, longest, usual)
		}
	}
}

func TestManyChatsShareTheBudgetOfOnePhone(t *testing.T) {
	simulated(t, nil, func(x *abuse) {
		var chats []label
		for range 20 {
			tag := random16()
			accepts(x.t, x.watch, x.request(1, fields{"tag": tag, "box": x.Grant(x.t), "owner": owner()}))
			chat, err := parseLabel(tag)
			chats = append(chats, must(x.t, chat, err))
		}
		for range 3600 {
			for _, chat := range chats {
				x.junk(chat)
			}
			second()
		}
		if len(x.sent()) > 30+3600/60 {
			x.t.Errorf("%d signals in an hour", len(x.sent()))
		}
	})
}

func TestStrangersWithRealPhonesCannotTakeThePlacesOfMembers(t *testing.T) {
	x := newWorld(t, func(o *Options) { o.MaxGroup, o.MaxGroups = 8, 4 })
	others := []string{owner(), owner(), owner(), owner()} // secrets of a chat look the same
	accepts(t, x.watch, x.request(1, fields{"owner": owner()}))
	refused := 0
	for i := range 100 {
		if _, err := x.watch.command(x.request(1, fields{"owner": owner(), "wake": others[i%4]}), true); err != nil {
			refused++
		}
	}
	if refused != 100-3*8 {
		t.Errorf("%d refused", refused)
	}
	for range 7 {
		accepts(t, x.watch, x.request(1, fields{"owner": owner()}))
	}
}

func (w *Watcher) asks(name string, o *outbox) {
	w.mu.Lock()
	defer w.mu.Unlock()
	var who hash
	copy(who[:], name)
	w.ask(&probe{owner: who, gateway: o, box: "junk", code: strings.Repeat("x", 30), added: w.clock()})
}

// Ten fake requests a second. A phone asks again every ten minutes.
func TestFakeRegistrationsLeaveNoTraceAndCannotStarveAPhone(t *testing.T) {
	simulated(t, nil, func(x *abuse) {
		accepts(x.t, x.watch, x.request(1))
		fakes := 0
		var waited time.Duration
		for number := range 8 {
			keys, endpoint := x.phone("new" + strconv.Itoa(number))
			started := time.Now()
			code := ""
			for passed := 0; code == ""; passed++ {
				if passed%600 == 0 {
					ignores(x.t, x.watch, x.ask(int64(1+passed), keys))
				}
				for range 10 {
					fakes++
					x.watch.asks("fake"+strconv.Itoa(fakes), x.watch.outboxes[x.gid])
				}
				second()
				for _, signal := range x.sent() {
					if signal.endpoint == endpoint && signal.code != "" {
						code = signal.code
					}
				}
			}
			waited += time.Since(started)
			accepts(x.t, x.watch, x.ask(1000000, keys, fields{"code": code}))
		}
		if len(x.watch.leases) != 9 {
			x.t.Errorf("%d subscriptions", len(x.watch.leases))
		}
		if all, _, _ := x.watch.records(x.t); all != 9 {
			x.t.Errorf("%d records", all)
		}
		if usual := waited / 8; usual >= time.Hour {
			x.t.Errorf("a phone waits %v", usual)
		}
	})
}

func TestRenewalsDoNotWaitBehindNewRequests(t *testing.T) {
	x := newWorld(t)
	w := x.watch
	accepts(t, w, x.request(1))
	for i := range 3000 {
		w.asks(strconv.Itoa(i), w.outboxes[x.gid])
	}
	if len(w.fresh.items) != 2000 {
		t.Errorf("%d requests wait", len(w.fresh.items))
	}
	box := x.Grant(t)
	ignores(t, w, x.ask(2, fields{"box": box}))
	w.mu.Lock()
	defer w.mu.Unlock()
	if p, _ := w.nextProbe(w.clock()); p == nil || p.box != box {
		t.Error("a renewal has to wait")
	}
}

func TestLotteryIsFairToEveryone(t *testing.T) {
	entry := func(name string) *probe {
		p := &probe{}
		copy(p.owner[:], name)
		return p
	}
	always := func(*probe) bool { return true }
	me := entry("me")
	wins := 0
	for range 400 {
		l := newLottery(20)
		l.add(entry("me"))
		for i := range 200 {
			l.add(entry(strconv.Itoa(i)))
			if i%2 == 0 && l.draw(always).owner == me.owner {
				wins++
			}
			if len(l.items) > 20 || len(l.index) != len(l.items) {
				t.Fatalf("%d requests, %d in the index", len(l.items), len(l.index))
			}
			for at, p := range l.items {
				if l.index[p.owner] != at {
					t.Fatalf("the index is wrong for %v", hex.EncodeToString(p.owner[:4]))
				}
			}
		}
	}
	// One request is drawn for two that come in.
	if wins <= 160 {
		t.Errorf("%d of 400", wins)
	}
}

func TestABrokenGatewayDoesNotHoldTheOthers(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		// Two Gateways. The first one never answers.
		x := newWorld(t)
		good := testkit.NewServers(t).G.Public.ID
		options := Defaults()
		options.Jitter = 0
		w, err := New(x.W, memory, []string{x.gid, good}, options)
		must(t, w, err)
		defer w.Close()
		ctx, cancel := context.WithCancel(t.Context())
		ended := make(chan error, 1)
		var mu sync.Mutex
		arrived := map[string]int{}
		go func() {
			ended <- w.Run(ctx, nil, func(ctx context.Context, id, _, code string) error {
				if id == x.gid {
					<-ctx.Done()
					return errors.New("no answer")
				}
				mu.Lock()
				defer mu.Unlock()
				arrived[code]++
				return nil
			})
		}()
		x.watch = w
		chat, err := parseLabel(x.tag)
		must(t, chat, err)
		// More signals and codes for the broken one than there are workers.
		for i := range 40 {
			accepts(t, w, x.request(1, fields{"owner": owner()}))
			if i < 20 {
				w.asks("broken"+strconv.Itoa(i), w.outboxes[x.gid])
			}
		}
		accepts(t, w, x.request(1, fields{"owner": owner(), "gateway": good}))
		w.signal(chat, hash(testkit.Bytes(32)))
		w.asks("phone", w.outboxes[good])
		time.Sleep(10 * time.Second)
		synctest.Wait()
		mu.Lock()
		defer mu.Unlock()
		if arrived[""] != 1 || arrived[strings.Repeat("x", 30)] != 1 {
			t.Errorf("the other Gateway has got %v", arrived)
		}
		cancel()
		if err := <-ended; err != nil {
			t.Error(err)
		}
	})
}

func TestASilentGatewayGetsOneSignalAMinute(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t, func(o *Options) { o.Jitter = 0 })
		w := x.watch
		ctx, cancel := context.WithCancel(t.Context())
		ended := make(chan error, 1)
		var mu sync.Mutex
		var now, most, requests, answered int
		silent := true
		go func() {
			ended <- w.Run(ctx, nil, func(context.Context, string, string, string) error {
				mu.Lock()
				now++
				requests++
				most = max(most, now)
				waits := silent
				mu.Unlock()
				if waits {
					time.Sleep(45 * time.Second)
				} else {
					time.Sleep(time.Second)
				}
				mu.Lock()
				defer mu.Unlock()
				now--
				if waits {
					return errors.New("no answer")
				}
				answered++
				return nil
			})
		}()
		chat, err := parseLabel(x.tag)
		must(t, chat, err)
		const phones = 100
		for range phones {
			accepts(t, w, x.request(1, fields{"owner": owner()}))
		}
		w.signal(chat, hash(testkit.Bytes(32)))
		count := func(pause time.Duration) (parallel, all int) {
			time.Sleep(pause)
			synctest.Wait()
			mu.Lock()
			defer mu.Unlock()
			parallel, all = most, requests
			most, requests = 0, 0
			return parallel, all
		}
		if parallel, _ := count(40 * time.Second); parallel != w.options.Signals {
			t.Errorf("%d signals at once in the beginning", parallel)
		}
		count(10 * time.Second)
		// Each request takes 45 seconds, and then comes the pause.
		if parallel, all := count(35 * time.Minute); parallel != 1 || all != 20 {
			t.Errorf("a silent Gateway gets %d signals, %d at once", all, parallel)
		}
		mu.Lock()
		silent = false
		mu.Unlock()
		if parallel, _ := count(5 * time.Minute); parallel != w.options.Signals {
			t.Errorf("%d signals at once after it is back", parallel)
		}
		// Whoever was not tried three times in vain gets a signal now.
		mu.Lock()
		if answered < phones-10 {
			t.Errorf("%d of %d signals have arrived", answered, phones)
		}
		mu.Unlock()
		cancel()
		if err := <-ended; err != nil {
			t.Error(err)
		}
	})
}

// The next attempt after a failure waits in the queue, not in a worker.
func TestFailedConfirmationsAreRepeatedLater(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		w := x.watch
		ignores(t, w, x.ask(1))
		p := codes(w)[0]
		calls := 0
		broken := func(context.Context, string, string, string) error {
			calls++
			return errors.New("no connection")
		}
		for i := range attempts {
			before := time.Now()
			w.deliverProbe(t.Context(), p, broken)
			if !time.Now().Equal(before) || len(w.fresh.items) > 0 {
				t.Error("the worker has waited")
			}
			if n := len(codes(w)); n != 0 {
				t.Errorf("%d codes at once", n)
			}
			time.Sleep(11 * time.Second)
			want := 1
			if i == attempts-1 {
				want = 0
			}
			if n := len(codes(w)); n != want {
				t.Errorf("%d codes after attempt %d", n, i+1)
			}
		}
		if calls != attempts {
			t.Errorf("%d requests", calls)
		}
	})
}
