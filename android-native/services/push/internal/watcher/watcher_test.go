package watcher

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/limits"
	"echo/push/internal/testkit"
)

// The names of the tests are those of test_push.py, see testdata/behaviour.tsv. In synctest both
// the clock and the date are simulated, so nothing here depends on the speed of the computer.

func TestSignedLabelsHistoryReplayAndExpiry(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		x.expires = time.Now().Unix() + 3600
		w := x.watch
		sees(t, w, x.control(x.request(1)), false)
		isLabels(t, w, x.tag)
		sees(t, w, testkit.Sign(t, x.tag, testkit.MLS(1), time.Now().Add(-160*time.Second), nil), true)
		event := x.event(x.tag, nil)
		changed := event
		changed.Content = testkit.MLS(1)
		if observe(t, w, changed, true) == nil {
			t.Error("the content is not signed")
		}
		if observe(t, w, event, true, x.wid) == nil {
			t.Error("this chat was not asked for")
		}
		sees(t, w, event, false)
		isDue(t, due(w))
		sees(t, w, event, true)
		isDue(t, due(w), x.box)
		sees(t, w, event, true)
		isDue(t, due(w, time.Hour))
		time.Sleep(4000 * time.Second)
		w.cleanup()
		isLabels(t, w)
	})
}

func TestOnlyOwnerCanRotateAndDrop(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		w := x.watch
		first := x.request(1)
		accepts(t, w, first)
		// Another participant knows the tag but never receives the lease secret.
		accepts(t, w, x.drop(2, fields{"owner": owner()}))
		ignores(t, w, first)
		isLabels(t, w, x.tag)
		box := x.Grant(t)
		if box == x.box {
			t.Fatal("two envelopes are the same")
		}
		// A new envelope needs its own code. Until then the old one works.
		rejects(t, w, x.ask(2, fields{"box": box, "code": x.code()}))
		ignores(t, w, x.ask(2, fields{"box": box}))
		sees(t, w, x.event(x.tag, nil), true)
		isDue(t, due(w), x.box)
		accepts(t, w, x.request(3, fields{"box": box}))
		sees(t, w, x.event(x.tag, nil), true)
		isDue(t, due(w, 16*time.Second), box)
		accepts(t, w, x.drop(4, fields{"box": box}))
		ignores(t, w, x.request(3, fields{"box": box}))
		isLabels(t, w)
		rows, err := w.store.conn.QueryContext(t.Context(), "SELECT owner,label,gateway,box,wake FROM phones")
		must(t, rows, err)
		defer rows.Close()
		count := 0
		for ; rows.Next(); count++ {
			var owner string
			var rest [4]sql.NullString
			if err := rows.Scan(&owner, &rest[0], &rest[1], &rest[2], &rest[3]); err != nil {
				t.Fatal(err)
			}
			if owner == x.token || rest != [4]sql.NullString{} {
				t.Errorf("too much is known about a removed subscription: %v %v", owner, rest)
			}
		}
		if count != 2 {
			t.Errorf("%d records", count)
		}
	})
}

func TestDropFirstAndInvalidCommands(t *testing.T) {
	x := newWorld(t)
	w := x.watch
	accepts(t, w, x.drop(100))
	ignores(t, w, x.request(88))
	isLabels(t, w)
	now := time.Now().Unix()
	for _, invalid := range []fields{
		{"gateway": strings.Repeat("0", 32)},
		{"expires": now - 1},
		{"tag": x.wid},
		{"expires": now + common.Lease + 1000},
		{"owner": "wrong"},
		{"extra": "x"},
		{"wake": "AA"},
		{"pace": 60},
		{"pace": true},
		{"pace": "120"},
		{"code": strings.Repeat("x", 30)},
		{"code": nil},
	} {
		if _, err := w.command(x.ask(101, fields{"code": x.code()}, invalid), true); err == nil {
			t.Errorf("%v is not rejected", invalid)
		}
	}
	accepts(t, w, x.request(101)) // The rest of the command was good.
	if _, err := w.box.Open(x.box); err == nil {
		t.Error("the Watcher has opened an envelope for the Gateway")
	}
	gateway, err := x.G.Box(common.RoleGateway, leaseContext)
	if _, err := must(t, gateway, err).Open(x.box); err == nil {
		t.Error("an envelope is good for another purpose")
	}
}

func TestRegistrationWaitsForTheCode(t *testing.T) {
	x := newWorld(t)
	w := x.watch
	ignores(t, w, x.ask(1))
	// Nothing about an unconfirmed request is kept, on disk or as a label.
	isLabels(t, w)
	if all, _, _ := w.records(t); all != 0 {
		t.Error("there is a record")
	}
	found := codes(w)
	if len(found) != 1 || found[0].gateway.id != x.gid || found[0].box != x.box {
		t.Fatalf("wrong probes: %v", found)
	}
	code := found[0].code
	if len(code) != 30 || code != x.code() {
		t.Errorf("wrong code %q", code)
	}
	// The first part names the envelope and nothing else.
	sum := common.Digest([]byte(x.box))
	part := func(code string) string {
		raw, err := common.Decode(code)
		return hex.EncodeToString(must(t, raw, err)[:6])
	}
	if part(code) != sum[:12] || part(code) != part(x.code(fields{"tag": strings.Repeat("0", 32)})) {
		t.Error("wrong first part")
	}
	// It does not work for another chat, phone, lifetime or envelope.
	for _, other := range []fields{
		{"tag": random16()}, {"owner": owner()}, {"expires": x.expires + 1}, {"box": x.Grant(t)},
	} {
		rejects(t, w, x.ask(2, fields{"code": code}, other))
		rejects(t, w, x.dropWith(2, code, other))
	}
	accepts(t, w, x.ask(2, fields{"code": code}))
	isLabels(t, w, x.tag)
	// The secret of the chat can change without another code.
	wake := hash(testkit.Bytes(32))
	accepts(t, w, x.ask(3, fields{"code": code, "wake": common.Encode(wake[:])}))
	if g := w.lease(t, x.token).group; len(g.chat.groups) != 1 || g.wake != wake {
		t.Error("the old secret is still there")
	}
}

func TestOldRequestsInTheHistoryGetNoCode(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		aged := func(age time.Duration) testkit.Event {
			return testkit.Sign(t, x.wid, x.ask(1), time.Now().Add(-age), nil)
		}
		if observe(t, x.watch, aged(probeTTL+time.Minute), false) == nil {
			t.Error("an old request is not rejected")
		}
		if n := len(codes(x.watch)); n != 0 {
			t.Errorf("%d codes", n)
		}
		sees(t, x.watch, aged(probeTTL-time.Minute), false)
		if n := len(codes(x.watch)); n != 1 {
			t.Errorf("%d codes", n)
		}
		// A phone with a slow clock is heard while the Watcher is connected.
		sees(t, x.watch, aged(probeTTL+time.Minute), true)
		if n := len(codes(x.watch)); n != 1 {
			t.Errorf("%d codes", n)
		}
	})
}

func TestRestartKeepsGrantsAndReplacesTheFirstVersion(t *testing.T) {
	x := newWorld(t)
	// The path may have any characters.
	path := filepath.Join(t.TempDir(), "watcher ?mode=memory&#%41.db")
	old, err := sql.Open("sqlite", (&url.URL{Scheme: "file", Path: path}).String())
	must(t, old, err)
	for _, query := range []string{
		"CREATE TABLE leases (owner TEXT, label TEXT)",
		"INSERT INTO leases VALUES ('someone', '" + strings.Repeat("e", 32) + "')",
	} {
		_, err := old.Exec(query)
		must(t, 0, err)
	}
	old.Close()
	first := x.newWatcher(path)
	info, err := os.Stat(path)
	if must(t, info, err).Mode().Perm() != 0o600 {
		t.Error("others can read the database")
	}
	other := owner()
	accepts(t, first, x.request(1))
	otherTag := random16()
	accepts(t, first, x.request(1, fields{"owner": other, "tag": otherTag}))
	accepts(t, first, x.drop(2, fields{"owner": other, "tag": otherTag}))
	first.synced["relay"] = true
	first.cleanup()
	// Neither file keeps the label of a removed chat.
	if log, err := os.ReadFile(path + "-wal"); err != nil || len(log) > 0 {
		t.Errorf("the log has %d bytes, %v", len(log), err)
	}
	data, err := os.ReadFile(path)
	for _, removed := range []string{strings.Repeat("e", 32), otherTag} {
		if bytes.Contains(must(t, data, err), []byte(removed)) {
			t.Errorf("the label %v is still on disk", removed)
		}
	}
	if !bytes.Contains(data, []byte(x.tag)) {
		t.Error("the other label is not on disk")
	}
	if err := first.Close(); err != nil {
		t.Fatal(err)
	}
	second := x.newWatcher(path)
	if passed := time.Now().Unix() - second.alive; passed < 0 || passed > 2 {
		t.Errorf("alive %d s ago", passed)
	}
	isLabels(t, second, x.tag)
	ignores(t, second, x.request(1, fields{"owner": other}))
	sees(t, second, x.event(x.tag, testkit.MemberKey(t, x.wake, testkit.Loud)), true)
	if !second.lease(t, x.token).quick {
		t.Error("the secret of the chat is lost")
	}
	isDue(t, due(second), x.box)
}

func TestExpiredLeaseCleanupFreesCapacityOnDemand(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t, func(o *Options) { o.Capacity = 1 })
		accepts(t, x.watch, x.request(1, fields{"expires": time.Now().Unix() + 60}))
		time.Sleep(2 * time.Minute)
		tag := random16()
		accepts(t, x.watch, x.request(1, fields{
			"owner": owner(), "tag": tag, "expires": time.Now().Unix() + 3600,
		}))
		isLabels(t, x.watch, tag)
	})
}

func TestNotesAboutRemovedSubscriptionsTakePlaces(t *testing.T) {
	x := newWorld(t, func(o *Options) { o.Capacity = 3 })
	w := x.watch
	accepts(t, w, x.request(1))
	others := []string{owner(), owner(), owner()}
	for _, other := range others[:2] {
		accepts(t, w, x.drop(2, fields{"owner": other}))
	}
	// There is no end of owners that never had a subscription here.
	rejects(t, w, x.drop(2, fields{"owner": others[2]}))
	if len(w.dropped) != 2 {
		t.Errorf("%d notes", len(w.dropped))
	}
	// Whoever has a place can always use it.
	accepts(t, w, x.drop(3, fields{"owner": others[0]}))
	accepts(t, w, x.drop(2))
	if len(w.dropped) != 3 {
		t.Errorf("%d notes", len(w.dropped))
	}
}

func TestRejectedControlEventsAreRememberedAfterSignatureCheck(t *testing.T) {
	x := newWorld(t)
	w := x.watch
	badHPKE := x.control(testkit.Prefix + common.Encode([]byte("corrupted-hpke")))
	badCommand := x.control(x.request(2, fields{"gateway": strings.Repeat("0", 32)}))
	good := x.control(x.request(1))
	forged := good
	forged.Sig = strings.Repeat("0", 128)

	// A forged signature must fail before the event is remembered, so it cannot poison that.
	if observe(t, w, forged, false) == nil {
		t.Error("a forged event is accepted")
	}
	sees(t, w, good, false)
	isLabels(t, w, x.tag)

	// A valid signature with a wrong envelope or command is remembered. Nothing opens it again, or
	// there would be another error.
	for _, bad := range []testkit.Event{badHPKE, badCommand} {
		if observe(t, w, bad, false) == nil {
			t.Error("a wrong command is accepted")
		}
		id, err := parseHash(bad.ID)
		if !w.seen.has(must(t, id, err)) {
			t.Error("a wrong command is not remembered")
		}
		sees(t, w, bad, false)
	}
}

func TestLimitsOfLabelsAndGroups(t *testing.T) {
	x := newWorld(t, func(o *Options) { o.MaxLabels, o.MaxGroups, o.MaxGroup = 2, 2, 2 })
	w := x.watch
	a, b, c := random16(), random16(), random16()
	mine, theirs, third := owner(), owner(), owner() // secrets of a chat look the same
	add := func(tag, wake string, rev int64, who string) string {
		return x.request(rev, fields{"owner": who, "tag": tag, "wake": wake})
	}
	mover := owner()
	accepts(t, w, add(a, theirs, 1, owner()))
	accepts(t, w, add(a, theirs, 1, owner()))
	rejects(t, w, add(a, theirs, 1, owner()))
	// A stranger can fill only a group of their own.
	accepts(t, w, add(a, mine, 1, mover))
	accepts(t, w, add(a, mine, 1, owner()))
	rejects(t, w, add(a, third, 1, owner()))
	// A member always keeps the place, also with a new secret.
	accepts(t, w, add(a, third, 2, mover))
	accepts(t, w, add(b, mine, 1, owner()))
	rejects(t, w, add(c, mine, 1, owner()))
	isLabels(t, w, a, b)
	// A request without room gets no code either.
	rejects(t, w, x.ask(1, fields{"owner": owner(), "tag": c}))
	if n := len(codes(w)); n != 0 {
		t.Errorf("%d codes", n)
	}
}

func TestMarksAreHiddenAndBelongToOneChat(t *testing.T) {
	wake := hash(testkit.Bytes(32))
	key := hash(testkit.PubKey(testkit.MemberKey(t, wake, testkit.Loud)))
	if !marked(&wake, &key, loud) {
		t.Error("a member is not recognized")
	}
	hits := 0
	for range 20 {
		if other := hash(testkit.Bytes(32)); marked(&other, &key, loud) {
			hits++
		}
	}
	if hits > 1 {
		t.Errorf("%d other chats see the mark", hits)
	}
	// The same values are in WakeTest.kt.
	fixed := hash(bytes.Repeat([]byte{7}, 32))
	known, err := parseHash("9d0ed57ff38d06ee9b7c85888387601bc599d14340258f4585285dfcdaee668f")
	must(t, known, err)
	if !marked(&fixed, &known, loud) {
		t.Error("the mark of the app is not recognized")
	}
	hits = 0
	for range 40000 {
		if other := hash(testkit.Bytes(32)); marked(&wake, &other, loud) {
			hits++
		}
	}
	if hits >= 40 { // 10 of 40 000 on average
		t.Errorf("%d marks by chance", hits)
	}
}

func TestOnlyMessagesWake(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		if !isMessage(testkit.MLS(1)) || !isMessage(`~blob {"x":"y"}`) {
			t.Error("a message is not recognized")
		}
		welcome := base64.StdEncoding.EncodeToString(append([]byte{0, 1, 0, 3}, make([]byte, 80)...))
		accepts(t, x.watch, x.request(1))
		for _, content := range []string{
			testkit.MLS(2), testkit.MLS(3), welcome, "", "AAEAAg==", "text", "~blob",
			strings.Repeat("é", 100),
		} {
			if isMessage(content) {
				t.Errorf("%q is not a message", content)
			}
			sees(t, x.watch, testkit.Sign(t, x.tag, content, time.Now(), nil), true)
		}
		isDue(t, due(x.watch, time.Hour))
	})
}

func TestMarkedAndUnmarkedLanes(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		w := x.watch
		accepts(t, w, x.request(1))
		start := time.Now()
		fire := func(at int) int {
			time.Sleep(time.Until(start.Add(time.Duration(at) * time.Second)))
			return len(due(w))
		}
		junk := func() { sees(t, w, x.event(x.tag, nil), true) }
		member := func() { sees(t, w, x.event(x.tag, testkit.MemberKey(t, x.wake, testkit.Loud)), true) }
		is := func(at, want int) {
			t.Helper()
			if got := fire(at); got != want {
				t.Fatalf("%d signals at %d s, want %d", got, at, want)
			}
		}
		// Twenty signals from strangers pass, then one in two minutes.
		passed := 0
		for i := range 40 {
			junk()
			passed += fire(i * 15)
		}
		if passed != 24 {
			t.Errorf("%d signals of strangers", passed)
		}
		// A message of a member does not wait for that.
		junk()
		key := testkit.MemberKey(t, x.wake, testkit.Loud)
		sees(t, w, x.event(x.tag, key), true)
		is(601, 1)
		// It covered the waiting signals too.
		is(5000, 0)
		// The next one comes 15 seconds after the last, once for all messages.
		member()
		is(5000, 1)
		for range 5 {
			member()
		}
		is(5014, 0)
		is(5016, 1)
		is(9000, 0)
		// A key works once. Someone who copies it gets the slow lane.
		sees(t, w, x.event(x.tag, key), true)
		if l := w.lease(t, x.token); l.quick || l.state == idle {
			t.Error("a copied key is in the quick lane")
		}
	})
}

func TestReceiptsOfMembersDoNotWake(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		accepts(t, x.watch, x.request(1))
		// The same values are in WakeTest.kt.
		fixed := hash(bytes.Repeat([]byte{7}, 32))
		known, err := parseHash("7bf55268f9048f6b8af0873f784a775374ac9bdaa98c85bd176e001eac1d97f5")
		must(t, known, err)
		if !marked(&fixed, &known, quiet) || marked(&fixed, &known, loud) {
			t.Error("the quiet mark of the app is not recognized")
		}
		for range 3 {
			sees(t, x.watch, x.event(x.tag, testkit.MemberKey(t, x.wake, testkit.Quiet)), true)
		}
		isDue(t, due(x.watch))
		// Someone else in the chat has another secret, so there it is an ordinary event.
		accepts(t, x.watch, x.request(1, fields{"owner": owner(), "wake": owner()}))
		sees(t, x.watch, x.event(x.tag, testkit.MemberKey(t, x.wake, testkit.Quiet)), true)
		isDue(t, due(x.watch), x.box)
	})
}

func TestPhoneChoosesASlowerPaceForAChatWithJunk(t *testing.T) {
	for _, c := range []struct {
		pace int64
		most int
	}{{120, 50}, {900, 9}, {3600, 2}} {
		synctest.Test(t, func(t *testing.T) {
			x := newWorld(t)
			w := x.watch
			hour := func() (count int) {
				for range 240 {
					time.Sleep(15 * time.Second)
					sees(t, w, x.event(x.tag, nil), true)
					count += len(due(w))
				}
				return count
			}
			accepts(t, w, x.request(1, fields{"pace": c.pace}))
			if got := hour(); got < c.most-1 || got > c.most+1 {
				t.Errorf("pace %d: %d signals in an hour, want about %d", c.pace, got, c.most)
			}
			// Members do not notice.
			time.Sleep(15 * time.Second)
			sees(t, w, x.event(x.tag, testkit.MemberKey(t, x.wake, testkit.Loud)), true)
			isDue(t, due(w), x.box)
			// The ordinary pace returns at once.
			accepts(t, w, x.request(2, fields{"pace": 120}))
			if got := hour(); got <= 28 {
				t.Errorf("only %d signals after pace %d", got, c.pace)
			}
		})
	}
}

func TestBudgetOfAChatThatNobodyOpens(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		accepts(t, x.watch, x.request(1))
		tag := x.watch.lease(t, x.token).group.chat.label
		count := 0
		for range 24 * 60 {
			time.Sleep(time.Minute)
			x.watch.signal(tag, hash(testkit.Bytes(32)))
			count += len(due(x.watch))
		}
		if count > 120+24*6+2 {
			t.Errorf("%d signals in a day", count)
		}
	})
}

func TestOwnerLimits(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		w := x.watch
		for i := range int64(10) {
			accepts(t, w, x.request(i+1))
		}
		rejects(t, w, x.request(11))
		// Removal always works, but switching back and forth is not a way out.
		accepts(t, w, x.drop(12))
		isLabels(t, w)
		rejects(t, w, x.drop(13))
		rejects(t, w, x.request(13))
		time.Sleep(1300 * time.Second)
		accepts(t, w, x.request(14))
		// The same for new codes of an active subscription.
		for i := range int64(3) {
			ignores(t, w, x.ask(15+i, fields{"box": x.Grant(t)}))
		}
		rejects(t, w, x.ask(18, fields{"box": x.Grant(t)}))
		if n := len(codes(w)); n != 1 {
			t.Errorf("%d codes", n)
		}
	})
}

// Echo renews a subscription early about once a day, see PushHealth.kt in the app.
func TestDailyChecksOfThePhone(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		w := x.watch
		revision := int64(0)
		next := func() int64 { revision++; return revision }
		grant := func() fields {
			expires := time.Now().Unix() + 12*86400
			return fields{"expires": expires, "box": x.Grant(t, fields{"expires": expires})}
		}
		live := grant()
		tag, err := parseLabel(x.tag)
		must(t, tag, err)
		works := func() {
			t.Helper()
			time.Sleep(200 * time.Second)
			w.signal(tag, hash(testkit.PubKey(x.stranger())))
			isDue(t, due(w), live["box"].(string))
		}
		accepts(t, w, x.request(next(), live))
		for day := range 60 {
			ask := grant()
			pauses := []time.Duration{0}
			if day%4 == 3 {
				// Every fourth day the first answers are lost. The pauses are the shortest ones.
				pauses = append(pauses, 20*time.Minute, 2*time.Hour, 9*time.Hour, 9*time.Hour)
			}
			for _, pause := range pauses {
				time.Sleep(pause)
				// The Watcher sees a renewal like any other and answers it.
				ignores(t, w, x.ask(next(), ask))
				found := codes(w)
				if len(found) != 1 || found[0].box != ask["box"] || found[0].code != x.code(ask) {
					t.Fatalf("day %d: wrong codes %v", day, found)
				}
				// The old subscription stays as it is.
				works()
			}
			time.Sleep(time.Hour) // the user has closed Echo before the answer came
			works()
			live = ask
			accepts(t, w, x.request(next(), live))
			works()
			time.Sleep(16*time.Hour - 1000*time.Second)
		}
		isLabels(t, w, x.tag)
		// A check does not bring more signals than the chat may have.
		before := *w.lease(t, x.token)
		ask := grant()
		ignores(t, w, x.ask(next(), ask))
		accepts(t, w, x.request(next(), ask))
		after := w.lease(t, x.token)
		if after.long != before.long || after.slow != before.slow {
			t.Error("a check has changed the budget")
		}
	})
}

func TestFailedSignalsAreRepeated(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		x := newWorld(t)
		w := x.watch
		o := w.outboxes[x.gid]
		accepts(t, w, x.request(1))
		var answers []error
		calls := 0
		forward := func(context.Context, string, string, string) error {
			calls++
			err := answers[0]
			if len(answers) > 1 {
				answers = answers[1:]
			}
			return err
		}
		next := func(later time.Duration) *signal {
			w.mu.Lock()
			defer w.mu.Unlock()
			item, _ := w.nextSignal(o, w.clock()+later)
			return item
		}
		deliver := func() {
			t.Helper()
			item := next(0)
			if item == nil {
				t.Fatal("nothing to send")
			}
			w.deliverSignal(t.Context(), o, item, forward)
		}
		answers = []error{errors.New("no connection"), &limits.Busy{After: 100 * time.Second}, nil}
		sees(t, w, x.event(x.tag, nil), true)
		for _, pause := range []time.Duration{10 * time.Second, 100 * time.Second} {
			deliver()
			if next(pause-time.Second) != nil {
				t.Error("a signal comes too early")
			}
			time.Sleep(pause + time.Second)
		}
		deliver()
		if calls != 3 {
			t.Errorf("%d requests", calls)
		}
		isDue(t, due(w, 9000*time.Second))
		// A broken connection is tried three times.
		answers = []error{errors.New("no connection")}
		sees(t, w, x.event(x.tag, nil), true)
		for range 3 {
			time.Sleep(1000 * time.Second)
			deliver()
		}
		isDue(t, due(w, 9000*time.Second))
	})
}

func TestManyChatsKeepUnchangedBlocks(t *testing.T) {
	labels := make([]label, 49999)
	for i := range labels {
		l, err := parseLabel(fmt.Sprintf("%032x", i))
		labels[i] = must(t, l, err)
	}
	blocks := batches(nil, labels, 1000)
	if len(blocks) != 50 {
		t.Fatalf("%d blocks", len(blocks))
	}
	last := label(bytes.Repeat([]byte{0xff}, 16))
	changed := batches(blocks, append(slices.Clone(labels[1:]), last), 1000)
	if len(changed) != 50 {
		t.Fatalf("%d blocks after a change", len(changed))
	}
	for i := 1; i < 50; i++ {
		if !slices.Equal(blocks[i], changed[i]) {
			t.Errorf("block %d has changed", i)
		}
	}
	if slices.Contains(changed[0], labels[0]) || !slices.Contains(changed[0], last) {
		t.Error("the first block is wrong")
	}
}
