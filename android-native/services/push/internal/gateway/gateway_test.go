package gateway

import (
	"context"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"io"
	"math/big"
	"net/http"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/limits"
	"echo/push/internal/testkit"
)

// The names of the tests are those of test_push.py, see testdata/behaviour.tsv.

func TestWebpushPlaintextIsConstant(t *testing.T) {
	x := newWorld(t, 0, 10)
	sub, err := x.g.open(x.box)
	if err != nil {
		t.Fatal(err)
	}
	clear := func(code string) (body []byte, text string) {
		t.Helper()
		body, err := encryptedSignal(sub, code)
		if err != nil {
			t.Fatal(err)
		}
		plain, err := testkit.Decrypt(body, sub.auth, x.Phone)
		if err != nil {
			t.Fatal(err)
		}
		return body, string(plain)
	}
	first, text := clear("")
	second, _ := clear("")
	if string(first) == string(second) {
		t.Error("two signals are the same")
	}
	if text != "echo:v2"+strings.Repeat(" ", 57) {
		t.Errorf("wrong signal %q", text)
	}
	// Google sees the same size for a confirmation and for a message.
	confirmation, text := clear(someCode)
	if len(confirmation) != len(first) {
		t.Errorf("%d and %d bytes", len(confirmation), len(first))
	}
	if strings.TrimRight(text, " ") != "echo:v2:"+someCode || len(text) != 64 {
		t.Errorf("wrong confirmation %q", text)
	}
}

func TestCoalesceAndCapacity(t *testing.T) {
	simulated(t, 2*time.Second, 1, func(x *world) {
		x.accept(x.box, "")
		x.accept(x.Grant(x.t), "")
		other := x.other(2)
		var busy *limits.Busy
		if err := x.g.Accept(other, nil, ""); !errors.As(err, &busy) || busy.After != busyPause {
			x.t.Errorf("got %v", err)
		}
		// One Watcher cannot use up the places of another.
		x.accept(other, "second")
		time.Sleep(2 * time.Second)
		x.sent(2)
		x.stats(Stats{Sent: 2, Combined: 1})
		found := 0
		for _, r := range x.google.requests() {
			if r.endpoint == testkit.Endpoint && r.code == "" {
				found++
			}
		}
		if found != 1 {
			x.t.Error("the phone did not get its signal")
		}
	})
}

func TestExpiredStateIsRemovedBeforeRefusing(t *testing.T) {
	simulated(t, 0, 1, func(x *world) {
		x.accept(x.box, "")
		x.sent(1)
		other := x.other(2)
		time.Sleep(5 * time.Second)
		if x.g.Accept(other, nil, "") == nil {
			x.t.Error("there was no place")
		}
		// The cleanup every 15 seconds has not come yet.
		time.Sleep(116 * time.Second)
		x.g.mu.Lock()
		x.g.lastCleanup = x.g.clock() - 11*time.Second
		x.g.mu.Unlock()
		x.accept(other, "")
		x.stats(Stats{Sent: 2})
		if n := len(x.g.phones); n != 1 {
			x.t.Errorf("%d phones", n)
		}
	})
}

func TestOnePhoneHasABudgetAndLateSignalsAreNotLost(t *testing.T) {
	simulated(t, 0, 10, func(x *world) {
		box := x.Grant(x.t)
		for range 3550 {
			x.accept(box, "")
			time.Sleep(time.Second)
		}
		synctest.Wait()
		busy := x.google.count()
		time.Sleep(time.Minute)
		// Thirty in a row, then one a minute.
		if busy > 30+3600/60 || busy < 3600/60 {
			x.t.Errorf("%d signals in an hour", busy)
		}
		x.sent(busy + 1)
		sent := x.google.requests()
		for i := 1; i < len(sent); i++ {
			if pause := sent[i].at.Sub(sent[i-1].at); pause > 61*time.Second {
				x.t.Errorf("a pause of %v", pause)
			}
		}
	})
}

func TestConfirmationsHaveTheirOwnBudget(t *testing.T) {
	simulated(t, 0, 10, func(x *world) {
		for range 40 {
			x.confirm(x.Grant(x.t))
		}
		x.sent(32)
		x.stats(Stats{Sent: 32, Limited: 8})
		x.accept(x.box, "")
		x.sent(33)
		if last := x.google.requests()[32]; last.code != "" || last.endpoint != testkit.Endpoint {
			x.t.Error("the signal is wrong")
		}
	})
}

func TestGatewayWaitsWhenGoogleAsks(t *testing.T) {
	simulated(t, 0, 100, func(x *world) {
		x.google.answer(&limits.Busy{After: 30 * time.Second}, nil)
		x.accept(x.box, "")
		time.Sleep(29 * time.Second)
		x.sent(1)
		time.Sleep(7 * time.Second)
		x.sent(2)
		x.stats(Stats{Sent: 1})
		// After five refusals in a row everybody waits.
		x.google.answer(&limits.Busy{After: 1000 * time.Second})
		for i := range 5 {
			x.accept(x.other(i), "")
		}
		time.Sleep(time.Second)
		synctest.Wait()
		count := x.google.count()
		x.accept(x.other(99), "")
		time.Sleep(900 * time.Second)
		x.sent(count)
		x.google.answer(nil)
		time.Sleep(400 * time.Second)
		synctest.Wait()
		if x.google.count() <= count {
			x.t.Error("the pause does not end")
		}
	})
}

func TestFewConnectionsAndWaitingIsNotATimeout(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := testkit.NewServers(t)
		var running, most atomic.Int64
		g, err := New(s.G, func(context.Context, *Subscription, string) error {
			most.Store(max(most.Load(), running.Add(1)))
			time.Sleep(10 * time.Millisecond)
			running.Add(-1)
			return nil
		}, 0, 1000)
		if err != nil {
			t.Fatal(err)
		}
		defer g.Close()
		x := &world{Servers: s, t: t, g: g}
		for i := range 200 {
			x.accept(x.other(i), "")
		}
		time.Sleep(time.Second)
		x.stats(Stats{Sent: 200})
		if most.Load() != 32 {
			t.Errorf("%d requests at once", most.Load())
		}
	})
}

func TestGoneSuppressesOnlyTheRejectedEnvelope(t *testing.T) {
	simulated(t, 0, 2, func(x *world) {
		x.google.answer(ErrGone, nil)
		x.accept(x.box, "")
		x.stats(Stats{Failed: 1})
		if n := x.refused(); n != 1 {
			x.t.Fatalf("%d grants are refused", n)
		}
		time.Sleep(20 * time.Second)
		x.accept(x.box, "")
		x.sent(1)
		x.accept(x.Grant(x.t), "")
		x.sent(2)
		time.Sleep(581 * time.Second)
		x.accept(x.box, "")
		x.sent(3)
		if n := x.refused(); n != 0 {
			x.t.Errorf("%d grants are still refused", n)
		}
	})
}

func TestNewAddressIsConfirmedAfterAFirstRefusal(t *testing.T) {
	// Google answered 410 in the first seconds after a registration.
	simulated(t, 0, 10, func(x *world) {
		x.google.answer(ErrGone, nil)
		x.confirm(x.box)
		time.Sleep(5 * time.Second)
		x.sent(1)
		time.Sleep(8 * time.Second)
		x.stats(Stats{Sent: 1})
		// A dead address costs two attempts and does not block later ones.
		x.google.answer(ErrGone)
		x.confirm(x.box)
		time.Sleep(600 * time.Second)
		x.sent(4)
		if n := x.refused(); n != 0 {
			x.t.Errorf("%d grants are refused", n)
		}
		x.google.answer(nil)
		x.accept(x.box, "")
		time.Sleep(time.Second)
		x.sent(5)
		if len(x.g.jobs) > 0 || x.g.posting > 0 || len(x.g.codes) > 0 {
			x.t.Error("something is still waiting")
		}
	})
}

func TestGoneCacheCannotBlockAnotherPhone(t *testing.T) {
	simulated(t, 0, 1, func(x *world) {
		x.google.answer(ErrGone, ErrGone, nil)
		for i := range 3 {
			x.accept(x.other(i), "")
			if n := x.refused(); n > 1 {
				x.t.Errorf("%d grants are refused", n)
			}
			time.Sleep(130 * time.Second)
		}
		x.stats(Stats{Sent: 1, Failed: 2})
	})
}

type transport func(*http.Request) (*http.Response, error)

func (f transport) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestServiceDistinguishesExpiredAndTemporaryFailures(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		s := testkit.NewServers(t)
		var status int
		var header http.Header
		calls := 0
		fcm := transport(func(r *http.Request) (*http.Response, error) {
			calls++
			body, err := io.ReadAll(r.Body)
			if err != nil {
				t.Error(err)
			}
			auth, err := common.Decode(s.Sub["auth"].(string))
			if err != nil {
				t.Error(err)
			}
			if text, err := testkit.Decrypt(body, auth, s.Phone); err != nil || !strings.HasPrefix(string(text), "echo:v2 ") {
				t.Errorf("wrong body: %q, %v", text, err)
			}
			if r.URL.String() != testkit.Endpoint || r.Method != "POST" {
				t.Errorf("%s %s", r.Method, r.URL)
			}
			for name, want := range map[string]string{
				"TTL": "90", "Urgency": "high", "Content-Encoding": "aes128gcm",
				"Content-Type": "application/octet-stream",
			} {
				if got := r.Header.Get(name); got != want {
					t.Errorf("%s: %q, want %q", name, got, want)
				}
			}
			return &http.Response{StatusCode: status, Header: header, Body: http.NoBody}, nil
		})
		var reports []int
		deliver, err := NewGoogle(s.G, "mailto:tests@example.org", fcm,
			func(status int) { reports = append(reports, status) })
		if err != nil {
			t.Fatal(err)
		}
		// A redirect is only one more refusal.
		header = http.Header{"Location": {"https://fcm.googleapis.com/wp/other"}}
		for _, status = range []int{404, 410, 400, 500, 307, 201} {
			reports, calls = nil, 0
			g, err := New(s.G, deliver, 0, 10)
			if err != nil {
				t.Fatal(err)
			}
			if err := g.Accept(s.Grant(t), nil, ""); err != nil {
				t.Fatal(err)
			}
			synctest.Wait()
			if !slices.Equal(reports, []int{status}) || calls != 1 {
				t.Errorf("status %d: reports %v after %d requests", status, reports, calls)
			}
			if gone := len(g.gone) > 0; gone != (status == 404 || status == 410) {
				t.Errorf("status %d: gone is %v", status, gone)
			}
			want := Stats{Failed: 1}
			if status == 201 {
				want = Stats{Sent: 1}
			}
			if got := g.Stats(); got != want {
				t.Errorf("status %d: %+v", status, got)
			}
			g.Close()
		}
		g, err := prepare(s.G, deliver, 0, 10)
		if err != nil {
			t.Fatal(err)
		}
		sub, err := g.open(s.Grant(t))
		if err != nil {
			t.Fatal(err)
		}
		header = http.Header{"Retry-After": {"77"}}
		for _, status = range []int{429, 503} {
			var busy *limits.Busy
			if err := deliver(t.Context(), sub, ""); !errors.As(err, &busy) || busy.After != 77*time.Second {
				t.Errorf("status %d: %v", status, err)
			}
		}
	})
}

// The tests below have no counterpart in Python.

func TestVAPIDSignature(t *testing.T) {
	s := testkit.NewServers(t)
	key, err := s.G.SigningKey()
	if err != nil {
		t.Fatal(err)
	}
	text, err := authorization(key, "mailto:tests@example.org", time.Now().Unix())
	if err != nil {
		t.Fatal(err)
	}
	token, public, _ := strings.Cut(strings.TrimPrefix(text, "vapid t="), ", k=")
	if public != s.G.Public.VAPID {
		t.Error("the key is not the one in the catalog")
	}
	last := strings.LastIndex(token, ".")
	signature, err := common.Decode(token[last+1:])
	if err != nil || len(signature) != 64 {
		t.Fatalf("wrong signature %q", token[last+1:])
	}
	sum := sha256.Sum256([]byte(token[:last]))
	if !ecdsa.Verify(&key.PublicKey, sum[:],
		new(big.Int).SetBytes(signature[:32]), new(big.Int).SetBytes(signature[32:])) {
		t.Error("the signature is wrong")
	}
}

func TestConfirmationsThatWaitAreBounded(t *testing.T) {
	simulated(t, 0, maxCodes+10, func(x *world) {
		x.google.answer(&limits.Busy{After: 50 * time.Second})
		// Many phones, as long as Google refuses.
		boxes := make([]string, maxCodes+5)
		for i := range boxes {
			boxes[i] = x.other(i)
		}
		for _, box := range boxes {
			x.confirm(box)
		}
		synctest.Wait()
		x.g.mu.Lock()
		waiting := len(x.g.jobs) + x.g.posting
		x.g.mu.Unlock()
		if waiting > maxCodes {
			x.t.Errorf("%d confirmations wait", waiting)
		}
		if got := x.g.Stats().Limited; got < 5 {
			x.t.Errorf("only %d were too many", got)
		}
		time.Sleep(time.Hour)
		x.google.answer(nil)
		time.Sleep(10 * time.Minute)
		synctest.Wait()
		if len(x.g.codes) > 0 || len(x.g.jobs) > 0 {
			x.t.Error("something is still waiting")
		}
	})
}

func TestCloseSendsWhatIsReadyAndForgetsTheRest(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t, 2*time.Second, 100)
		for i := range 20 {
			x.accept(x.other(i), "")
		}
		started := time.Now()
		x.g.Close()
		if passed := time.Since(started); passed > 3*time.Second {
			t.Errorf("closed after %v", passed)
		}
		x.sent(20)

		// Google hangs. The end does not wait for it.
		slow, err := New(x.G, func(ctx context.Context, _ *Subscription, _ string) error {
			<-ctx.Done()
			return ctx.Err()
		}, 0, 100)
		if err != nil {
			t.Fatal(err)
		}
		for i := range 50 {
			if err := slow.Accept(x.other(i), nil, ""); err != nil {
				t.Fatal(err)
			}
		}
		synctest.Wait()
		if slow.posting != maxPosts {
			t.Errorf("%d requests at once", slow.posting)
		}
		started = time.Now()
		slow.Close()
		if passed := time.Since(started); passed > 2*time.Second {
			t.Errorf("closed after %v", passed)
		}
	})
}

// The example of RFC 8291, section 5 and appendix A.
func TestWebPushVectorOfTheRFC(t *testing.T) {
	bytes := func(text string) []byte {
		data, err := common.Decode(text)
		if err != nil {
			t.Fatal(err)
		}
		return data
	}
	phone, err1 := ecdh.P256().NewPrivateKey(bytes("q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94"))
	server, err2 := ecdh.P256().NewPrivateKey(bytes("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"))
	if err := errors.Join(err1, err2); err != nil {
		t.Fatal(err)
	}
	auth := bytes("BTBZMqHH6r4Tts7J_aSIgg")
	body, err := encrypt([]byte("When I grow up, I want to be a watermelon"),
		phone.PublicKey(), auth, server, bytes("DGv6ra1nlYgDCS1FRnbzlw"))
	if err != nil {
		t.Fatal(err)
	}
	const want = "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIg" +
		"Dll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXL" +
		"WyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"
	if got := common.Encode(body); got != want {
		t.Errorf("got  %s\nwant %s", got, want)
	}
	if size := binary.BigEndian.Uint32(body[16:]); size != recordSize {
		t.Errorf("records of %d bytes", size)
	}
}

var errNetwork = errors.New("the connection has ended")

func TestASignalSurvivesErrorsOfTheNetwork(t *testing.T) {
	simulated(t, 0, 10, func(x *world) {
		x.google.answer(errNetwork, nil)
		x.accept(x.box, "")
		x.sent(1)
		time.Sleep(5 * time.Second)
		x.stats(Stats{Sent: 1})
		x.sent(2)

		// The same for a code, and a new address still gets its second chance.
		x.google.answer(errNetwork, ErrGone, nil)
		x.confirm(x.box)
		time.Sleep(20 * time.Second)
		x.stats(Stats{Sent: 2})
		x.sent(5)
		if last := x.google.requests()[4]; last.code != someCode {
			x.t.Error("the code is lost")
		}

		// It is given up while the signal is still of use.
		x.google.answer(errNetwork)
		x.accept(x.box, "")
		x.confirm(x.box)
		time.Sleep(70 * time.Second)
		x.stats(Stats{Sent: 2, Failed: 2})
		x.sent(5 + 2*(1+len(repeats)))
		time.Sleep(time.Hour)
		x.sent(5 + 2*(1+len(repeats)))
		x.g.mu.Lock()
		defer x.g.mu.Unlock()
		if len(x.g.jobs) > 0 || x.g.posting > 0 || len(x.g.codes) > 0 {
			x.t.Error("something is still waiting")
		}
	})
}

// Google may have got every request although nobody heard its answer.
func TestRepeatedSignalsStayWithinTheLimitsOfThePhone(t *testing.T) {
	simulated(t, 0, 10, func(x *world) {
		lost := true
		x.g.deliver = func(ctx context.Context, sub *Subscription, code string) error {
			x.google.deliver(ctx, sub, code)
			if lost = !lost; lost {
				return nil
			}
			return errNetwork // every other answer
		}
		for range 3600 {
			x.accept(x.box, "")
			time.Sleep(time.Second)
		}
		synctest.Wait()
		if got := x.google.count(); got > 30+3600/60+1 || got < 3600/60 {
			x.t.Errorf("%d signals in an hour", got)
		}
		codes := func() (n int) {
			for _, r := range x.google.requests() {
				if r.code != "" {
					n++
				}
			}
			return n
		}
		for range 60 {
			x.confirm(x.box)
			time.Sleep(time.Second)
		}
		time.Sleep(time.Minute)
		if got := codes(); got != 32 {
			x.t.Errorf("%d codes", got)
		}
	})
}

func TestNothingIsLostWhileGoogleCannotBeReached(t *testing.T) {
	simulated(t, 0, 1000, func(x *world) {
		x.google.answer(errNetwork)
		for i := range 200 {
			x.accept(x.other(i), "")
		}
		time.Sleep(10 * time.Minute)
		synctest.Wait()
		// All at once at first, then one a minute.
		if tries := x.google.count(); tries > maxPosts+throttled+20 {
			x.t.Errorf("%d requests for nothing", tries)
		}
		failed := x.g.Stats().Failed
		if failed > 10 {
			x.t.Errorf("%d signals are lost", failed)
		}
		x.google.answer(nil)
		time.Sleep(3 * time.Minute)
		x.stats(Stats{Sent: 200 - failed, Failed: failed})
	})
}
