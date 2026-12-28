package watcher

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"echo/push/internal/testkit"
)

type peer = testkit.Peer

// once talks to a relay until one side ends the connection.
func once(t *testing.T, w *Watcher, url string, limit time.Duration) error {
	t.Helper()
	ctx, cancel := context.WithTimeout(t.Context(), limit)
	defer cancel()
	dialer := newDialer()
	defer dialer.CloseIdleConnections()
	err := w.followOnce(ctx, dialer, url)
	if ctx.Err() != nil {
		t.Fatalf("the Watcher has not left the relay, %v", err)
	}
	return err
}

// finished fails if the relay has not come to the end of its plan.
func finished(t *testing.T, done <-chan struct{}, err error) {
	t.Helper()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatalf("the talk with the relay has ended too early: %v", err)
	}
}

// roundtrip is a relay with some commands and then one event in the chat.
func (x *world) roundtrip(commands []testkit.Event, last testkit.Event) {
	x.t.Helper()
	sent := make(chan struct{})
	url := testkit.Relay(x.t, func(p *peer) {
		for {
			frame, open := p.Receive()
			switch {
			case !open:
				return
			case frame.Kind == "REQ" && frame.Sub == "control":
				for _, command := range commands {
					p.Send("EVENT", "control", command)
				}
				p.Send("EOSE", "control")
			case frame.Kind == "REQ" && len(frame.Labels(0)) == 2:
				if !slices.Contains(frame.Labels(0), last.Tags[0][1]) {
					x.t.Error("the chat is not in the filter")
				}
				p.Send("EOSE", frame.Sub)
				p.Send("EVENT", frame.Sub, last)
				p.Send("EVENT", frame.Sub, last)
				close(sent)
				p.Close()
				return
			}
		}
	})
	finished(x.t, sent, once(x.t, x.watch, url, 12*time.Second))
}

func TestFreshEventsUseOneExistingSubscription(t *testing.T) {
	x := newWorld(t)
	x.roundtrip([]testkit.Event{
		x.control(x.request(1)),
		x.control(x.request(1, fields{"owner": owner(), "tag": random16()})),
	}, x.event(x.tag, nil))
	isDue(t, due(x.watch), x.box)
	x.roundtrip(nil, x.event(x.tag, nil))
	isDue(t, due(x.watch, 16*time.Second), x.box)
}

func TestRelayAuthAndLiveRollover(t *testing.T) {
	x := newWorld(t)
	accepts(t, x.watch, x.request(1))
	fresh := random16()
	done := make(chan struct{})
	url := testkit.Relay(t, func(p *peer) {
		p.Send("AUTH", "challenge")
		verified, old := false, ""
		for {
			frame, open := p.Receive()
			if !open {
				return
			}
			if frame.Kind == "AUTH" {
				var proof testkit.Event
				decodeJSON(t, testkit.JSON(t, frame.Rest[0]), &proof)
				last := proof.Tags[len(proof.Tags)-1]
				if proof.Kind != 22242 || !slices.Equal(last, []string{"challenge", "challenge"}) {
					t.Errorf("wrong proof %v", proof)
				}
				if !goodSignature(t, proof) {
					t.Error("wrong signature")
				}
				verified = true
				p.Send("OK", proof.ID, true, "")
			}
			if !verified || frame.Kind != "REQ" || frame.Sub == "control" {
				continue
			}
			if old == "" {
				old = frame.Sub
				p.Send("EVENT", old, x.event(x.tag, nil))
				p.Send("EOSE", old)
				p.Send("EVENT", "control", x.control(
					x.request(1, fields{"tag": fresh, "owner": owner(), "box": x.Grant(t)})))
				continue
			}
			live := x.event(x.tag, nil)
			p.Send("EVENT", old, live)
			p.Send("EOSE", frame.Sub)
			p.Send("EVENT", frame.Sub, live)
			close(done)
			p.Close()
			return
		}
	})
	finished(t, done, once(t, x.watch, url, 6*time.Second))
	isDue(t, due(x.watch), x.box)
}

// history answers the pages of the control stream like a real relay.
func history(p *peer, frame testkit.Frame, events []testkit.Event) {
	since, _ := frame.Number("since")
	until, bounded := frame.Number("until")
	limit, limited := frame.Number("limit")
	if !limited {
		limit = controlPage
	}
	for _, e := range events { // the newest first
		if e.CreatedAt < since || bounded && e.CreatedAt > until {
			continue
		}
		if limit--; limit < 0 {
			break
		}
		p.Send("EVENT", frame.Sub, e)
	}
	p.Send("EOSE", frame.Sub)
}

func TestControlPaginationBackfillAndLiveStaysOpen(t *testing.T) {
	x := newWorld(t)
	var events []testkit.Event
	var expected []string
	base := time.Now()
	for i := range controlPage + 10 {
		tag := random16()
		expected = append(expected, tag)
		// Strictly descending times for the pages.
		command := x.request(1, fields{"owner": owner(), "tag": tag})
		events = append(events,
			testkit.Sign(t, x.wid, command, base.Add(time.Duration(-i)*time.Second), nil))
	}
	liveTag := random16()
	liveEvent := x.control(x.request(1, fields{"owner": owner(), "tag": liveTag}))
	expected = append(expected, liveTag)
	var closed []string
	var older []testkit.Frame
	done := make(chan struct{})
	url := testkit.Relay(t, func(p *peer) {
		for {
			frame, open := p.Receive()
			if !open {
				return
			}
			if frame.Kind == "CLOSE" {
				closed = append(closed, frame.Sub)
				if frame.Sub == "control-older-1" {
					p.Send("EVENT", "control", liveEvent)
					close(done)
					p.Close()
					return
				}
			} else if frame.Kind == "REQ" && strings.HasPrefix(frame.Sub, "control") {
				if frame.Sub == "control-older-1" {
					older = append(older, frame)
				}
				history(p, frame, events)
			}
		}
	})
	finished(t, done, once(t, x.watch, url, 30*time.Second))
	if slices.Contains(closed, "control") {
		t.Error("the live stream was closed")
	}
	if len(older) != 1 {
		t.Fatalf("%d requests for the second page", len(older))
	}
	_, bounded := older[0].Number("until")
	if limit, _ := older[0].Number("limit"); !bounded || limit != controlPage {
		t.Errorf("wrong filter %v", older[0].Rest)
	}
	isLabels(t, x.watch, expected...)
}

func TestControlPaginationSameSecondDoublesAndClosedIsGraceful(t *testing.T) {
	// First the limit doubles when a single second fills a page.
	x := newWorld(t)
	var events []testkit.Event
	now := time.Now()
	for range controlPage + 10 {
		content := x.request(1, fields{"owner": owner(), "tag": random16()})
		events = append(events, testkit.Sign(t, x.wid, content, now, nil))
	}
	var asked, closed []string
	done := make(chan struct{})
	url := testkit.Relay(t, func(p *peer) {
		for {
			frame, open := p.Receive()
			if !open {
				return
			}
			if frame.Kind == "CLOSE" {
				closed = append(closed, frame.Sub)
				if frame.Sub == "control-older-2" {
					close(done)
					p.Close()
					return
				}
			} else if frame.Kind == "REQ" && strings.HasPrefix(frame.Sub, "control") {
				limit, _ := frame.Number("limit")
				asked = append(asked, fmt.Sprint(frame.Sub, " ", limit))
				for _, e := range events[:min(len(events), int(limit))] {
					p.Send("EVENT", frame.Sub, e)
				}
				p.Send("EOSE", frame.Sub)
			}
		}
	})
	finished(t, done, once(t, x.watch, url, 30*time.Second))
	if want := []string{"control 256", "control-older-1 256", "control-older-2 512"}; !slices.Equal(asked, want) {
		t.Errorf("asked for %v, want %v", asked, want)
	}
	if slices.Contains(closed, "control") {
		t.Error("the live stream was closed")
	}
	if n := len(x.watch.allLabels()); n != len(events) {
		t.Errorf("%d chats, want %d", n, len(events))
	}

	// A CLOSED for an older page stops paging and leaves the live stream open.
	liveTag := random16()
	liveEvent := x.control(x.request(1, fields{"owner": owner(), "tag": liveTag}))
	received := make(chan struct{})
	url = testkit.Relay(t, func(p *peer) {
		for {
			frame, open := p.Receive()
			if !open {
				return
			}
			if frame.Kind != "REQ" {
				continue
			}
			switch frame.Sub {
			case "control":
				for _, e := range events[:controlPage] {
					p.Send("EVENT", "control", e)
				}
				p.Send("EOSE", "control")
			case "control-older-1":
				p.Send("CLOSED", "control-older-1", "restricted: no backfill")
				p.Send("EVENT", "control", liveEvent)
				close(received)
				time.Sleep(50 * time.Millisecond)
				p.Close()
				return
			}
		}
	})
	second := x.newWatcher(memory)
	finished(t, received, once(t, second, url, 6*time.Second))
	if !slices.Contains(second.allLabels(), liveTag) {
		t.Error("the live command is lost")
	}
}

func TestShortClosedFrameReturnsCleanly(t *testing.T) {
	x := newWorld(t)
	url := testkit.Relay(t, func(p *peer) {
		for {
			frame, open := p.Receive()
			if !open {
				return
			}
			if frame.Kind == "REQ" && frame.Sub == "control" {
				p.Send("CLOSED", "control")
			}
		}
	})
	once(t, x.watch, url, 3*time.Second)
}

func TestControlPaginationSurvivesInvalidControlEvents(t *testing.T) {
	// The first page has invalid events too. Older valid subscriptions are on the second one.
	x := newWorld(t)
	var events []testkit.Event
	var expected []string
	base := time.Now()
	for i := range controlPage + 5 {
		var content string
		switch i {
		case 1:
			content = testkit.Prefix + "bm90LXZhbGlkLWhwa2UtY2lwaGVydGV4dA"
		case 2:
			content = x.request(1, fields{
				"owner": owner(), "tag": random16(), "gateway": strings.Repeat("0", 32),
			})
		case 3:
			content = "garbage-without-prefix"
		default:
			tag := random16()
			expected = append(expected, tag)
			content = x.request(1, fields{"owner": owner(), "tag": tag})
		}
		e := testkit.Sign(t, x.wid, content, base.Add(time.Duration(-i)*time.Second), nil)
		if i == 3 {
			e.Sig = strings.Repeat("0", 128)
		}
		events = append(events, e)
	}
	older := 0
	done := make(chan struct{})
	url := testkit.Relay(t, func(p *peer) {
		for {
			frame, open := p.Receive()
			if !open {
				return
			}
			if frame.Kind == "CLOSE" && frame.Sub == "control-older-1" {
				close(done)
				p.Close()
				return
			} else if frame.Kind == "REQ" && strings.HasPrefix(frame.Sub, "control") {
				if frame.Sub != "control" {
					older++
				}
				history(p, frame, events)
			}
		}
	})
	finished(t, done, once(t, x.watch, url, 30*time.Second))
	if older != 1 {
		t.Errorf("%d older pages", older)
	}
	isLabels(t, x.watch, expected...)
}

func TestTopicBatchClosedKeepsWebsocketAndOtherBatchesAlive(t *testing.T) {
	x := newWorld(t)
	x.watch.blocks = 2
	a, b, c, d := strings.Repeat("a", 32), strings.Repeat("b", 32), strings.Repeat("c", 32),
		strings.Repeat("d", 32)
	box := x.Grant(t)
	accepts(t, x.watch, x.request(1, fields{"owner": owner(), "tag": a, "box": box}))
	accepts(t, x.watch, x.request(1, fields{"owner": owner(), "tag": b}))
	accepts(t, x.watch, x.request(1, fields{"owner": owner(), "tag": c}))
	more := x.control(x.request(1, fields{"owner": owner(), "tag": d}))
	done := make(chan struct{})
	url := testkit.Relay(t, func(p *peer) {
		first := ""
		for {
			frame, open := p.Receive()
			switch {
			case !open:
				return
			case frame.Kind != "REQ":
			case frame.Sub == "control":
				p.Send("EOSE", "control")
			case first == "":
				first = frame.Sub
				p.Send("EOSE", first)
			default:
				// Reject the second block. The first one and control must stay open.
				p.Send("CLOSED", frame.Sub, "restricted: too many subscriptions")
				p.Send("EVENT", first, x.event(a, nil))
				p.Send("EVENT", "control", more)
				close(done)
				time.Sleep(50 * time.Millisecond)
				p.Close()
				return
			}
		}
	})
	finished(t, done, once(t, x.watch, url, 6*time.Second))
	isDue(t, due(x.watch), box)
	if !slices.Contains(x.watch.allLabels(), d) {
		t.Error("the live command is lost")
	}

	// If a relay closes the new block of a rollover, the old one with the same chats is restored.
	second := x.newWatcher(memory)
	accepts(t, second, x.request(1, fields{"owner": owner(), "tag": a, "box": box}))
	add := x.control(x.request(1, fields{"owner": owner(), "tag": b}))
	var closed []string
	done = make(chan struct{})
	url = testkit.Relay(t, func(p *peer) {
		first := ""
		for {
			frame, open := p.Receive()
			switch {
			case !open:
				return
			case frame.Kind == "CLOSE":
				closed = append(closed, frame.Sub)
			case frame.Kind != "REQ":
			case frame.Sub == "control":
				p.Send("EOSE", "control")
			case first == "":
				first = frame.Sub
				p.Send("EOSE", first)
				p.Send("EVENT", "control", add)
			default:
				p.Send("CLOSED", frame.Sub, "restricted: too many subscriptions")
				time.Sleep(50 * time.Millisecond)
				p.Send("EVENT", first, x.event(a, nil))
				close(done)
				time.Sleep(50 * time.Millisecond)
				p.Close()
				return
			}
		}
	})
	finished(t, done, once(t, second, url, 6*time.Second))
	if len(closed) > 0 {
		t.Errorf("the Watcher has closed %v", closed)
	}
	isDue(t, due(second), box)
}

// The tests below are not in testdata/behaviour.tsv.

func TestFramesOfARelayAreBounded(t *testing.T) {
	x := newWorld(t)
	accepts(t, x.watch, x.request(1))
	// The largest frame that a Watcher accepts, then one that ends the connection.
	for _, c := range []struct {
		size int
		kept bool
	}{{maxFrame - 1, true}, {maxFrame, false}} {
		e := x.event(x.tag, nil)
		ended := make(chan struct{})
		url := testkit.Relay(t, func(p *peer) {
			for {
				frame, open := p.Receive()
				if !open {
					return
				}
				if frame.Kind != "REQ" || frame.Sub == "control" {
					continue
				}
				p.Send("EOSE", frame.Sub)
				empty := testkit.JSON(t, []any{"NOTICE", ""})
				p.Raw(testkit.JSON(t, []any{"NOTICE", strings.Repeat("x", c.size-len(empty))}))
				p.Send("EVENT", frame.Sub, e)
				close(ended)
				time.Sleep(50 * time.Millisecond)
				p.Close()
				return
			}
		})
		finished(t, ended, once(t, x.watch, url, 6*time.Second))
		id, err := parseHash(e.ID)
		if got := x.watch.seen.has(must(t, id, err)); got != c.kept {
			t.Errorf("after a frame of %d bytes the next event is seen: %v", c.size, got)
		}
	}
}

func TestRelayRedirectsAreNotFollowed(t *testing.T) {
	x := newWorld(t)
	var reached atomic.Bool
	target := testkit.Relay(t, func(*peer) { reached.Store(true) })
	server := httptest.NewServer(http.RedirectHandler(
		"http"+strings.TrimPrefix(target, "ws"), http.StatusTemporaryRedirect))
	defer server.Close()
	once(t, x.watch, "ws"+strings.TrimPrefix(server.URL, "http"), 5*time.Second)
	if reached.Load() {
		t.Error("the Watcher has followed a redirect")
	}
}

func TestRunStopsWithSilentAndDeadRelays(t *testing.T) {
	x := newWorld(t)
	connected := make(chan struct{}, 1)
	silent := testkit.Relay(t, func(p *peer) {
		connected <- struct{}{}
		p.Receive()
		p.Receive() // never answers
	})
	// Accepts a connection and never becomes a WebSocket.
	stuck := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		<-r.Context().Done()
	}))
	defer stuck.Close()
	ctx, cancel := context.WithCancel(t.Context())
	ended := make(chan error, 1)
	go func() {
		ended <- x.watch.Run(ctx, []string{
			silent, "ws" + strings.TrimPrefix(stuck.URL, "http"), "ws://127.0.0.1:1",
		}, func(context.Context, string, string, string) error { return nil })
	}()
	<-connected
	// Whatever was accepted before the end is on disk.
	accepts(t, x.watch, x.request(1))
	cancel()
	select {
	case err := <-ended:
		if err != nil {
			t.Error(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("the Watcher does not stop")
	}
	if all, labels, _ := x.watch.records(t); all != 1 || labels != 1 {
		t.Error("a subscription is lost")
	}
}

func TestDatabaseFailureStopsTheWatcher(t *testing.T) {
	x := newWorld(t)
	accepts(t, x.watch, x.request(1))
	ended := make(chan error, 1)
	go func() {
		ended <- x.watch.Run(t.Context(), nil,
			func(context.Context, string, string, string) error { return nil })
	}()
	x.watch.mu.Lock()
	x.watch.store.conn.Close()
	x.watch.mu.Unlock()
	if _, err := x.watch.command(x.request(2), true); err == nil {
		t.Error("a command is accepted without a database")
	}
	select {
	case err := <-ended:
		if err == nil {
			t.Error("there is no error")
		}
	case <-time.After(3 * time.Second):
		t.Fatal("the Watcher goes on without a database")
	}
}

func TestEventIDHasTheFormOfNostr(t *testing.T) {
	x := newWorld(t)
	e := x.event(x.tag, nil)
	sum := sha256.Sum256(fmt.Appendf(nil, `[0,"%s",%d,445,[["h","%s"],["expiration","%s"]],"%s"]`,
		e.PubKey, e.CreatedAt, x.tag, e.Tags[1][1], e.Content))
	if e.ID != hex.EncodeToString(sum[:]) {
		t.Error("the tests make wrong events")
	}
}

// refusing is a relay that closes the subscriptions for chats. It returns when each one was asked.
func refusing(t *testing.T, w *Watcher, refuse func(asked int, frame testkit.Frame) (after time.Duration)) (
	asked func() []time.Duration, stop func(),
) {
	var mu sync.Mutex
	var times []time.Duration
	begin := time.Now()
	client := testkit.PipedRelay(t, func(p *peer) {
		for {
			frame, open := p.Receive()
			if !open {
				return
			}
			if frame.Kind != "REQ" {
				continue
			}
			after := time.Duration(-1)
			if frame.Sub != "control" {
				mu.Lock()
				times = append(times, time.Since(begin))
				count := len(times)
				mu.Unlock()
				after = refuse(count, frame)
			}
			// A pipe has no buffer, so the relay must read on.
			go p.Send("EOSE", frame.Sub)
			if after >= 0 {
				time.AfterFunc(after+time.Millisecond, func() {
					p.Send("CLOSED", frame.Sub, "error: try again later")
				})
			}
		}
	})
	ctx, cancel := context.WithCancel(t.Context())
	ended := make(chan struct{})
	go func() {
		defer close(ended)
		w.followOnce(ctx, client, "ws://relay.test")
	}()
	return func() []time.Duration {
		synctest.Wait()
		mu.Lock()
		defer mu.Unlock()
		return slices.Clone(times)
	}, func() { cancel(); <-ended }
}

func TestChatsAreAskedForAgainAfterClosed(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		accepts(t, x.watch, x.request(1))
		// The relay refuses twice, then it serves the chat.
		asked, stop := refusing(t, x.watch, func(count int, frame testkit.Frame) time.Duration {
			if !slices.Contains(frame.Labels(0), x.tag) {
				t.Errorf("request %d is about %v", count, frame.Labels(0))
			}
			if count <= 2 {
				return 0
			}
			return -1
		})
		defer stop()
		time.Sleep(time.Hour)
		times := asked()
		if len(times) != 3 {
			t.Fatalf("asked at %v", times)
		}
		for i, least := range []time.Duration{30 * time.Second, time.Minute} {
			if pause := times[i+1] - times[i]; pause < least || pause > least*5/4+3*time.Second {
				t.Errorf("pause %d is %v", i, pause)
			}
		}
	})
}

func TestARefusingRelayIsNotHammered(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		x.watch.blocks = 1
		for range 3 { // several blocks that end together
			accepts(t, x.watch, x.request(1, fields{"owner": owner(), "tag": random16()}))
		}
		asked, stop := refusing(t, x.watch, func(int, testkit.Frame) time.Duration { return 0 })
		defer stop()
		time.Sleep(24 * time.Hour)
		times := asked()
		if rounds := len(times) / 3; len(times)%3 != 0 || rounds < 24 || rounds > 60 {
			t.Errorf("%d requests in a day", len(times))
		}
		if last := times[len(times)-1] - times[len(times)-4]; last < longestPatience {
			t.Errorf("the last pause is %v", last)
		}
		// The set of chats changes all the time. Each new chat is asked for, but not each second.
		before := len(times)
		for range 600 {
			accepts(t, x.watch, x.request(1, fields{"owner": owner(), "tag": random16()}))
			time.Sleep(time.Second)
		}
		repeated := 0
		if now := asked(); len(now) > before {
			for i, at := range now[before:] {
				if i > 0 && at-now[before+i-1] > time.Second {
					repeated++
				}
			}
		}
		if repeated > 45 {
			t.Errorf("asked %d times in ten minutes", repeated)
		}
	})
}

// Some relays end every subscription after a while. That is no reason for a long pause.
func TestASubscriptionThatEndsRegularlyComesBackSoon(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		accepts(t, x.watch, x.request(1))
		asked, stop := refusing(t, x.watch, func(int, testkit.Frame) time.Duration { return 10 * time.Minute })
		defer stop()
		time.Sleep(6 * time.Hour)
		times := asked()
		for i := range len(times) - 1 {
			if pause := times[i+1] - times[i]; pause > 11*time.Minute {
				t.Errorf("pause %d is %v", i, pause)
			}
		}
		if len(times) < 30 {
			t.Errorf("asked %d times", len(times))
		}
	})
}
