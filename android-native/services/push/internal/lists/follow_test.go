package lists

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"echo/push/internal/common"
)

const (
	first  = "https://lists.example.org/servers"
	second = "https://mirror.example.net/servers"
)

// site answers for both addresses.
type site struct {
	mu    sync.Mutex
	files map[string][]byte
	asked int
	head  http.Header
}

func (s *site) put(at string, file []byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.files == nil {
		s.files = map[string][]byte{}
	}
	s.files[at] = file
}

func (s *site) RoundTrip(r *http.Request) (*http.Response, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.asked, s.head = s.asked+1, r.Header
	file, found := s.files[r.URL.String()]
	if !found {
		return nil, errors.New("this address does not answer")
	}
	return &http.Response{StatusCode: 200, Body: io.NopCloser(bytes.NewReader(file)), Request: r}, nil
}

// count returns the number of requests since the last call.
func (s *site) count() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	asked := s.asked
	s.asked = 0
	return asked
}

type world struct {
	t       *testing.T
	site    *site
	remote  *Remote
	path    string
	applied []*List
}

func newWorld(t *testing.T) *world {
	return &world{
		t: t, site: &site{}, path: filepath.Join(t.TempDir(), "servers.signed"),
		remote: &Remote{Addresses: []string{first, second}, Keys: trusted},
	}
}

func (w *world) follower() *Follower {
	w.t.Helper()
	f, err := NewFollower(w.remote, w.path, w.site, func(l *List) { w.applied = append(w.applied, l) })
	must(w.t, err)
	return f
}

func (w *world) sign(key ed25519.PrivateKey, version int64, l *List) []byte {
	w.t.Helper()
	file, err := Servers.Sign(key, version, text(w.t, l))
	must(w.t, err)
	return file
}

func TestAServerFollowsOnlyBetterLists(t *testing.T) {
	w := newWorld(t)
	a, b, c := newList(t, 1, 0), newList(t, 0, 1), newList(t, 1, 1)
	f := w.follower()
	// step puts files at both addresses and names the list that must count after that.
	step := func(name string, one, two []byte, want *List, good bool) {
		t.Helper()
		w.site.put(first, one)
		w.site.put(second, two)
		if err := f.Check(t.Context()); (err == nil) != good {
			t.Errorf("%s: %v", name, err)
		}
		if got := f.List(); !bytes.Equal(text(t, got), text(t, want)) {
			t.Errorf("%s: another list counts", name)
		}
		// It survives a restart.
		if again := w.follower(); !bytes.Equal(text(t, again.List()), text(t, want)) ||
			again.State().Stamp != f.State().Stamp {
			t.Errorf("%s: the list is different after a restart", name)
		}
	}
	garbage := []byte("<html>404</html>")
	old := w.sign(primary, 5, a)
	step("the first list", old, garbage, a, true)
	step("the same again", old, old, a, true)
	step("a higher version at one address", old, w.sign(primary, 6, b), b, true)
	step("an old one", old, old, b, false)
	step("garbage", garbage, nil, b, false)
	step("a strange key", w.sign(next, 99, a), garbage, b, false)
	step("no servers", w.sign(primary, 7, &List{}), garbage, &List{}, true)
	step("servers again", w.sign(primary, 8, c), garbage, c, true)
	step("the backup key with a lower version", w.sign(primary, 99, a), w.sign(backup, 1, b), b, true)
	step("the primary key again", w.sign(primary, MaxVersion, a), w.sign(primary, 100, c), b, false)
	step("the backup key goes on", w.sign(primary, MaxVersion, a), w.sign(backup, 2, c), c, true)
	if len(w.applied) != 6 {
		t.Errorf("%d lists were applied", len(w.applied))
	}
	if got := w.site.head; got.Get("User-Agent") != "Echo" || got.Get("Accept-Encoding") != "identity" || len(got) != 2 {
		t.Errorf("a server tells more than the app: %v", got)
	}
}

func TestADamagedCopyGetsRepaired(t *testing.T) {
	w := newWorld(t)
	list := newList(t, 1, 1)
	file := w.sign(primary, 5, list)
	w.site.put(first, file)
	must(t, w.follower().Check(t.Context()))

	broken := append(bytes.Clone(file[:len(file)-1]), ' ')
	must(t, os.WriteFile(w.path, broken, 0o600))
	f := w.follower()
	if f.List() != nil || f.State().Problem == "" || f.State().Stamp != (Stamp{0, 5}) {
		t.Fatalf("a damaged list counts: %+v", f.State())
	}
	w.site.put(first, w.sign(primary, 4, &List{}))
	if f.Check(t.Context()) == nil || f.List() != nil {
		t.Error("the damage opens the way for an old list")
	}
	w.site.put(first, file)
	if err := f.Check(t.Context()); err != nil || f.List() == nil {
		t.Errorf("the same version does not repair the copy: %v", err)
	}
	if got, err := os.ReadFile(w.path); err != nil || !bytes.Equal(got, file) {
		t.Errorf("the copy is still damaged: %v", err)
	}

	// An unreadable file must not look like a server without a list.
	must(t, os.Remove(w.path))
	must(t, os.Mkdir(w.path, 0o700))
	if _, err := NewFollower(w.remote, w.path, w.site, nil); err == nil {
		t.Error("an unreadable file is ignored")
	}
}

func TestAListThatCannotBeKeptDoesNotCount(t *testing.T) {
	w := newWorld(t)
	w.path = filepath.Join(t.TempDir(), "missing", "servers.signed")
	w.site.put(first, w.sign(primary, 5, newList(t, 1, 0)))
	f := w.follower()
	if f.Check(t.Context()) == nil || f.List() != nil || len(w.applied) != 0 {
		t.Error("after a restart this server would accept an older list")
	}
}

func TestADownloadHasLimits(t *testing.T) {
	answer := func(status int, header http.Header, body io.Reader) error {
		_, err := Download(t.Context(), roundTrip(func(r *http.Request) (*http.Response, error) {
			if r.URL.String() != first {
				t.Errorf("a redirect to %s is followed", r.URL)
			}
			return &http.Response{StatusCode: status, Header: header, Body: io.NopCloser(body), Request: r}, nil
		}), first, 10)
		return err
	}
	must(t, answer(200, nil, strings.NewReader("0123456789")))
	if answer(200, nil, strings.NewReader("0123456789+")) == nil {
		t.Error("a long file is accepted")
	}
	for _, status := range []int{204, 206, 301, 302, 304, 307, 404, 500} {
		if answer(status, http.Header{"Location": {second}}, strings.NewReader("")) == nil {
			t.Errorf("HTTP %d is accepted", status)
		}
	}
	synctest.Test(t, func(t *testing.T) {
		begin := time.Now()
		_, err := Download(t.Context(), roundTrip(func(r *http.Request) (*http.Response, error) {
			<-r.Context().Done()
			return nil, r.Context().Err()
		}), first, 10)
		if err == nil || time.Since(begin) != fetchTime {
			t.Errorf("a slow address takes %v, %v", time.Since(begin), err)
		}
	})
}

type roundTrip func(*http.Request) (*http.Response, error)

func (f roundTrip) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestAServerAsksRegularly(t *testing.T) {
	w := newWorld(t)
	file := w.sign(primary, 1, newList(t, 1, 0))
	synctest.Test(t, func(t *testing.T) {
		f := w.follower()
		ctx, cancel := context.WithCancel(t.Context())
		go f.Run(ctx)
		time.Sleep(24 * time.Hour)
		synctest.Wait()
		// Twice for each check
		if got := w.site.count() / 2; got < 9 || got > 18 {
			t.Errorf("%d checks in a day without an answer", got)
		}
		w.site.put(second, file)
		time.Sleep(4 * time.Hour)
		synctest.Wait()
		if f.List() == nil {
			t.Fatal("there is still no list")
		}
		w.site.count()
		time.Sleep(48 * time.Hour)
		synctest.Wait()
		if got := w.site.count() / 2; got < 8 || got > 12 {
			t.Errorf("%d checks in two days", got)
		}
		cancel()
		synctest.Wait()
	})
}

func TestWhereTheListComesFrom(t *testing.T) {
	key := func() string {
		public, _, err := ed25519.GenerateKey(nil)
		must(t, err)
		return common.Encode(public)
	}
	a, b := key(), key()
	parse := func(addresses, keys []string) error {
		_, err := ParseRemote(text(t, Remote{addresses, keys}))
		return err
	}
	good := []string{first, second}
	must(t, parse(good, []string{a, b}))
	must(t, parse(nil, nil))
	for name, keys := range map[string][]string{
		"one": {a}, "same": {a, a}, "none": nil, "three": {a, b, key()}, "short": {a, "abc"}, "test key": {a, public(backup)},
		"padded": {a, b + "="},
	} {
		if parse(good, keys) == nil {
			t.Errorf("wrong keys are accepted: %s", name)
		}
	}
	for _, address := range []string{
		"http://lists.example.org/servers", "https://lists.example.org", "https://lists.example.org/",
		"https://lists.example.org:8443/x", "https://user@lists.example.org/x", "https://lists.example.org/x?y",
		"https://lists.example.org/x?", "https://lists.example.org/x#y", "https://10.0.0.1/x", "https://localhost/x",
		"https://Lists.example.org/x", "file:///etc/passwd", "", second,
	} {
		if parse([]string{address, second}, []string{a, b}) == nil {
			t.Errorf("%q is accepted", address)
		}
	}
	for _, wrong := range []string{
		"", "[]", "{}", `{"addresses":[]}`, `{"addresses":[],"keys":[],"more":1}`, `{"addresses":[],"addresses":[],"keys":[]}`,
	} {
		if _, err := ParseRemote([]byte(wrong)); err == nil {
			t.Errorf("%q is accepted", wrong)
		}
	}
}
