package watcher

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"github.com/btcsuite/btcd/btcec/v2/schnorr"

	"echo/push/internal/common"
	"echo/push/internal/golden"
	"echo/push/internal/limits"
	"echo/push/internal/testkit"
)

// The expected values are recorded, see the package golden.

func goldenWatcher(t *testing.T, file *golden.File, options Options) (*Watcher, *common.Keys, string) {
	t.Helper()
	var w, g common.Keys
	file.Read(t, file.Keys.Watcher, &w)
	file.Read(t, file.Keys.Gateway, &g)
	watch, err := New(&w, memory, []string{g.Public.ID}, options)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { watch.Close() })
	return watch, &w, g.Public.ID
}

// at runs a test at the simulated time of the records.
func at(t *testing.T, seconds int64, test func(t *testing.T)) {
	synctest.Test(t, func(t *testing.T) {
		time.Sleep(time.Until(time.Unix(seconds, 0)))
		test(t)
	})
}

func TestGoldenCodes(t *testing.T) {
	file := golden.Load(t)
	watch, _, _ := goldenWatcher(t, file, Defaults())
	golden.Each(t, file.Codes, func(in struct {
		Owner, Tag, Gateway, Box string
		Expires                  int64
	}, out *struct{ Owner, Lease, Code string }) {
		owner := ownerHash(t, in.Owner)
		chat, err := parseLabel(in.Tag)
		must(t, chat, err)
		if owner.String() != out.Owner {
			t.Errorf("owner %v, want %v", owner, out.Owner)
		}
		if got := leaseID(chat, in.Gateway, in.Expires, in.Box); got != out.Lease {
			t.Errorf("lease %v, want %v", got, out.Lease)
		}
		if got := watch.code(owner, chat, in.Gateway, in.Expires, in.Box); got != out.Code {
			t.Errorf("code %v, want %v", got, out.Code)
		}
	})
}

func TestGoldenMarks(t *testing.T) {
	hits := 0
	golden.Each(t, golden.Load(t).Marks, func(in struct{ Wake, Pubkey string }, out *struct{ Loud, Quiet bool }) {
		wake, err1 := parseHash(in.Wake)
		key, err2 := parseHash(in.Pubkey)
		if err := errors.Join(err1, err2); err != nil {
			t.Fatal(err)
		}
		if marked(&wake, &key, loud) != out.Loud || marked(&wake, &key, quiet) != out.Quiet {
			t.Errorf("%v %v: want %v", in.Wake, in.Pubkey, out)
		}
		if out.Loud || out.Quiet {
			hits++
		}
	})
	if hits < 8 {
		t.Errorf("only %d marks", hits)
	}
}

func TestGoldenMessages(t *testing.T) {
	golden.Each(t, golden.Load(t).Messages, func(in string, out *bool) {
		if isMessage(in) != *out {
			t.Errorf("%q: want %v", in, *out)
		}
	})
}

func TestGoldenEvents(t *testing.T) {
	file := golden.Load(t)
	golden.Each(t, file.Events, func(in map[string]jsontext.Value, out *string) {
		if value, found := in["repeat"]; found {
			var times int
			decodeJSON(t, value, &times)
			content, err := common.Text(in["content"])
			must(t, content, err)
			delete(in, "repeat")
			in["content"] = testkit.JSON(t, strings.Repeat(content, times))
		}
		text, err := json.Marshal(in)
		must(t, text, err)
		raw, err := parseEvent(text)
		var e *event
		if err == nil {
			e, err = raw.verify(file.Now, nil)
		}
		if (err == nil) != (out != nil) {
			t.Fatalf("%.300s: got %v", text, err)
		}
		if out != nil && e.label.String() != *out {
			t.Errorf("label %v, want %v", e.label, *out)
		}
	})
}

func TestGoldenAuth(t *testing.T) {
	file := golden.Load(t)
	golden.Each(t, file.Auth, func(in struct {
		URL, Challenge string
		Event          testkit.Event
	}, _ *bool) {
		id, proof, err := authEvent(in.URL, in.Challenge, file.Now)
		if err != nil {
			t.Fatal(err)
		}
		var own testkit.Event
		decodeJSON(t, testkit.JSON(t, proof), &own)
		if own.ID != id {
			t.Error("the ID is not in the event")
		}
		// The same fields as recorded, and both signatures are good for the same check.
		for _, e := range []testkit.Event{in.Event, own} {
			sum := sha256.Sum256(testkit.JSON(t, []any{
				0, e.PubKey, file.Now, 22242,
				[][]string{{"relay", in.URL}, {"challenge", in.Challenge}}, "",
			}))
			if e.ID != hex.EncodeToString(sum[:]) || e.Kind != 22242 || e.CreatedAt != file.Now {
				t.Errorf("wrong event %v", e)
			}
			if !goodSignature(t, e) {
				t.Error("wrong signature")
			}
		}
	})
}

func TestGoldenBatches(t *testing.T) {
	short := func(names []string) (result []label) {
		for _, name := range names {
			l, err := parseLabel(strings.Repeat(name, 16))
			result = append(result, must(t, l, err))
		}
		return result
	}
	golden.Each(t, golden.Load(t).Batches, func(in struct {
		Size     int
		Previous [][]string
		Labels   []string
	}, out *[][]string) {
		var previous, want [][]label
		for _, block := range in.Previous {
			previous = append(previous, short(block))
		}
		for _, block := range *out {
			want = append(want, short(block))
		}
		got := batches(previous, short(in.Labels), in.Size)
		if fmt.Sprint(got) != fmt.Sprint(want) {
			t.Errorf("got %v, want %v", got, want)
		}
	})
}

func TestGoldenAddresses(t *testing.T) {
	golden.Each(t, golden.Load(t).Addresses, func(in string, good *bool) {
		if err := GatewayURL(in); (err == nil) != *good {
			t.Errorf("%q: got %v, want %v", in, err, *good)
		}
	})
}

func TestGoldenRates(t *testing.T) {
	rates := map[string]limits.Rate{
		"quick": quickRate, "pace120": paces[120], "pace900": paces[900], "pace3600": paces[3600],
		"long": longRate, "changes": changeRate, "renewals": renewalRate,
	}
	found := golden.CheckRates(t, rates)
	if found != len(rates) {
		t.Errorf("%d rates of %d", found, len(rates))
	}
}

// TestGoldenStory replays commands, events, failures and pauses of a month.
func TestGoldenStory(t *testing.T) {
	file := golden.Load(t)
	at(t, file.Now, func(t *testing.T) {
		options := Defaults()
		options.Jitter = 0
		options.Capacity, options.MaxLabels, options.MaxGroups, options.MaxGroup = 24, 5, 3, 4
		watch, keys, gid := goldenWatcher(t, file, options)
		numbers := map[string]int{}
		box := func(number int) string {
			half := testkit.Fake("box", number, 32)
			return common.Encode(append(half, half...))
		}
		for i := range 2000 {
			numbers[box(i)] = i
		}
		tag := func(number int) label { return label(testkit.Fake("tag", number, 16)) }
		type key struct {
			kind         string
			wake, number int
		}
		members := map[key]hash{}
		member := func(k key) hash {
			if found, known := members[k]; known {
				return found
			}
			mark := testkit.Loud
			if k.kind == "quiet" {
				mark = testkit.Quiet
			}
			for i := 0; ; i++ {
				name := fmt.Sprintf("%s%d.%d.", k.kind, k.wake, k.number)
				candidate := [32]byte(testkit.Fake(name, i, 32))
				if testkit.Marked([32]byte(testkit.Fake("wake", k.wake, 32)), candidate, mark) {
					members[k] = candidate
					return candidate
				}
			}
		}
		var want []jsontext.Value
		file.Read(t, file.Watcher.Result, &want)
		step := 0
		check := func(got any) {
			t.Helper()
			if text := string(testkit.JSON(t, got)); text != string(want[step]) {
				t.Fatalf("result %d is %.300s, want %.300s", step, text, want[step])
			}
			step++
		}
		o := watch.outboxes[gid]
		for number, value := range file.Watcher.Cases {
			var c struct {
				Op                        string
				Pause, Rev, Expires, Pace int64
				Owner, Tag, Wake, Box     int
				Answer                    string
				Events                    [][4]jsontext.Value
			}
			file.Read(t, value, &c)
			switch c.Op {
			case "wait":
				time.Sleep(time.Duration(c.Pause) * time.Second)
			case "events":
				for _, e := range c.Events {
					var chat, wake, n int
					var kind string
					file.Read(t, e[0], &chat)
					file.Read(t, e[1], &kind)
					file.Read(t, e[2], &wake)
					file.Read(t, e[3], &n)
					pubkey := hash(testkit.Fake("junk", n, 32))
					if kind != "junk" {
						pubkey = member(key{kind, wake, n})
					}
					watch.signal(tag(chat), pubkey)
				}
			case "send":
				sent := [][]any{}
				forward := func(_ context.Context, _, box, code string) error {
					entry := []any{numbers[box], nil}
					if code != "" {
						entry[1] = code
					}
					sent = append(sent, entry)
					switch c.Answer {
					case "busy":
						return &limits.Busy{After: 50 * time.Second}
					case "network":
						return errors.New("no connection")
					}
					return nil
				}
				for {
					item, _ := watch.nextSignal(o, watch.clock())
					if item == nil {
						break
					}
					watch.deliverSignal(t.Context(), o, item, forward)
				}
				if o.paused <= watch.clock() && c.Answer == "ok" {
					for _, p := range codes(watch) {
						watch.deliverProbe(t.Context(), p, forward)
					}
				}
				// The recorded entries are sorted by their text.
				slices.SortFunc(sent, func(a, b []any) int {
					text := func(e []any) string {
						if e[1] == nil {
							return fmt.Sprintf("[%d, None]", e[0])
						}
						return fmt.Sprintf("[%d, '%s']", e[0], e[1])
					}
					return strings.Compare(text(a), text(b))
				})
				check(sent)
			case "state":
				chats := []int{}
				for i := range 6 {
					if slices.Contains(watch.allLabels(), tag(i).String()) {
						chats = append(chats, i)
					}
				}
				all, labels, revisions := watch.records(t)
				var sum any = revisions
				if all == 0 {
					sum = nil
				}
				check([]any{chats, []int{len(watch.leases), len(watch.dropped)}, []any{all, labels, sum}})
			default:
				token := testkit.Fake("owner", c.Owner, 32)
				who := hash(sha256.Sum256(token))
				expires := file.Now + c.Expires
				code := watch.code(who, tag(c.Tag), gid, expires, box(c.Box))
				f := fields{
					"op": "set", "owner": common.Encode(token), "revision": c.Rev, "expires": expires,
				}
				if c.Op == "drop" {
					f["op"], f["code"] = "drop", code
					f["lease"] = leaseID(tag(c.Tag), gid, expires, box(c.Box))
				} else {
					f["tag"], f["gateway"], f["box"], f["pace"] = tag(c.Tag).String(), gid, box(c.Box), c.Pace
					f["wake"] = common.Encode(testkit.Fake("wake", c.Wake, 32))
					switch c.Op {
					case "set":
						f["code"] = code
					case "forged":
						last := "A"
						if strings.HasSuffix(code, "A") {
							last = "Q"
						}
						f["code"] = code[:29] + last
					}
				}
				body := prefix + testkit.Seal(t, keys.Public, f, leaseContext)
				changed, err := watch.command(body, true)
				if err != nil {
					check(nil)
				} else {
					check(changed)
				}
			}
			if t.Failed() {
				t.Fatalf("in case %d: %s", number, value)
			}
		}
		if step != len(want) || step < 1000 {
			t.Fatalf("%d results, want %d", step, len(want))
		}
	})
}

func goodSignature(t testing.TB, e testkit.Event) bool {
	t.Helper()
	id, err1 := hex.DecodeString(e.ID)
	key, err2 := hex.DecodeString(e.PubKey)
	sig, err3 := hex.DecodeString(e.Sig)
	if err := errors.Join(err1, err2, err3); err != nil {
		t.Fatal(err)
	}
	public, err := schnorr.ParsePubKey(key)
	must(t, public, err)
	signature, err := schnorr.ParseSignature(sig)
	return must(t, signature, err).Verify(id, public)
}
