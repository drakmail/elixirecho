package main

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"fmt"
	"go/build"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/gateway"
	"echo/push/internal/testkit"
	"echo/push/internal/watcher"
)

// The names of the tests are those of test_push.py, see testdata/behaviour.tsv.

// TestMain lets the tests start the program itself.
func TestMain(m *testing.M) {
	if os.Getenv("ECHO_TEST_TOR") != "" {
		if err := testTor(); err != nil {
			fmt.Println("Dec 27 12:00:00.000 [err]", err)
			os.Exit(1)
		}
		return
	}
	if os.Getenv("ECHO_TEST_PROGRAM") != "" {
		if relay := os.Getenv("ECHO_TEST_RELAY"); relay != "" {
			testWatcher(relay)
		} else {
			main()
		}
		return
	}
	syscall.Umask(0o077)
	os.Exit(m.Run())
}

// testWatcher is the command for a Watcher, but with a relay on this computer and no random delay.
func testWatcher(relay string) {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	a, err := parse(os.Args[2:], []string{"KEYS"}, watcherOptions)
	if err == nil {
		var role *watcherRole
		if role, err = readWatcher(a.plain[0], a); err == nil {
			role.relays, role.options.Jitter = []string{relay}, 0
			err = role.run(ctx, os.Stdout)
		}
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func program(t *testing.T, args ...string) *exec.Cmd {
	t.Helper()
	command := exec.Command(os.Args[0], args...)
	command.Env = append(os.Environ(), "ECHO_TEST_PROGRAM=1")
	return command
}

func call(t *testing.T, args ...string) (string, error) {
	t.Helper()
	var out bytes.Buffer
	err := run(t.Context(), &out, args)
	return out.String(), err
}

func good(t *testing.T, args ...string) string {
	t.Helper()
	text, err := call(t, args...)
	if err != nil {
		t.Fatalf("%v: %v", args, err)
	}
	return text
}

func read[T any](t *testing.T, path string) (value T) {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal(data, &value); err != nil {
		t.Fatal(err)
	}
	return value
}

func write(t *testing.T, path string, value any) string {
	t.Helper()
	if err := os.WriteFile(path, testkit.JSON(t, value), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func isPrivate(t *testing.T, path string) {
	t.Helper()
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Errorf("%s has the mode %v", path, info.Mode())
	}
}

func TestPrivateKeysNeverInCatalog(t *testing.T) {
	path := filepath.Join(t.TempDir(), "operator.key")
	good(t, "init", "gateway", "Beta", path)
	isPrivate(t, path)
	public := read[map[string]string](t, path+".public")
	if len(public) != 4 || public["operator"] != "Beta" || public["key"] == "" ||
		public["id"] == "" || public["vapid"] == "" {
		t.Errorf("wrong public file %v", public)
	}
	before, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := call(t, "init", "gateway", "Another", path); err == nil {
		t.Error("the keys are replaced")
	}
	if after, err := os.ReadFile(path); err != nil || !bytes.Equal(before, after) {
		t.Error("the keys have changed")
	}
}

func TestCatalogRejectsSameOperatorCaseAndDuplicateIDs(t *testing.T) {
	if !common.SameOperator("Alpha", " alpha ") || common.SameOperator("Alpha", "Beta") {
		t.Error("the names are compared in another way")
	}
	s := testkit.NewServers(t)
	folder := t.TempDir()
	newGateway := func(operator string) common.Public {
		keys, err := common.NewKeys(common.RoleGateway, operator)
		if err != nil {
			t.Fatal(err)
		}
		return keys.Public
	}
	twice := newGateway("Beta")
	twice.ID = s.W.Public.ID
	w := write(t, filepath.Join(folder, "w.public"), s.W.Public)
	same := write(t, filepath.Join(folder, "g_same.public"), newGateway("alpha"))
	double := write(t, filepath.Join(folder, "g_dup.public"), twice)
	other := write(t, filepath.Join(folder, "g_ok.public"), s.G.Public)
	for _, wrong := range []string{same, double} {
		if text, err := call(t, "catalog", "--watcher", w, "--gateway", wrong); err == nil || text != "" {
			t.Errorf("%s: %q, %v", wrong, text, err)
		}
	}
	text := good(t, "catalog", "--watcher", w, "--gateway", other)
	want := testkit.JSON(t, map[string]any{
		"watchers": []common.Public{s.W.Public}, "gateways": []common.Public{s.G.Public},
	})
	var got any
	if err := json.Unmarshal([]byte(text), &got); err != nil {
		t.Fatal(err)
	}
	var expected any
	if err := json.Unmarshal(want, &expected); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(testkit.JSON(t, got), testkit.JSON(t, expected)) {
		t.Errorf("catalog %s", text)
	}
	if _, err := common.ParseCatalog([]byte(text)); err != nil {
		t.Error(err)
	}
}

// PushPlanTest checks the client with the same names.
var (
	goodNames = []string{
		"B", "Оператор 1", "a\u00adb", strings.Repeat("b", 64), strings.Repeat("👋", 32),
		strings.Repeat("b", 62) + "👋",
	}
	badNames = []string{
		"", " ", "\u3000", " B", "B ", "\u00a0B", "B\u2003",
		"a\nb", "a\tb", "B\x00", "a\x7fb", "a\u0085b",
		"a\u200bb", "\u200eB", "a\u202eb", "B\u2060", "\ufeffB", "\u061cB", "\u200b",
		strings.Repeat("b", 65), strings.Repeat("👋", 33), strings.Repeat("b", 63) + "👋",
		strings.Repeat("b", 63) + "\xed\xa0\xbd", // half of a surrogate pair
	}
)

const rejectedName = "Rejected operator name "

func TestOperatorNameFollowsTheRulesOfTheClient(t *testing.T) {
	folder := t.TempDir()
	for i, name := range goodNames {
		path := filepath.Join(folder, "good", string(rune('a'+i)))
		if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
			t.Fatal(err)
		}
		good(t, "init", "watcher", name, path)
		if got := read[common.Public](t, path+".public").Operator; got != name {
			t.Errorf("%q has become %q", name, got)
		}
	}
	empty := t.TempDir()
	for _, name := range append(slices.Clone(badNames), "Beta ") {
		_, err := call(t, "init", "gateway", name, filepath.Join(empty, "keys"))
		if err == nil || !strings.HasPrefix(err.Error(), rejectedName) {
			t.Errorf("%q: %v", name, err)
		}
	}
	if files, err := os.ReadDir(empty); err != nil || len(files) > 0 {
		t.Errorf("there are files: %v, %v", files, err)
	}
}

func TestCatalogRejectsOperatorNamesThatTheClientRejects(t *testing.T) {
	s := testkit.NewServers(t)
	folder := t.TempDir()
	// The last name cannot be in a JSON text of Go, so it is written as Python does it.
	escape := strings.NewReplacer("\xed\xa0\xbd", `\ud83d`)
	for _, role := range []string{"watcher", "gateway"} {
		for _, name := range badNames {
			nodes := map[string]common.Public{"watcher": s.W.Public, "gateway": s.G.Public}
			args := []string{"catalog"}
			for _, other := range []string{"watcher", "gateway"} {
				node, path := nodes[other], filepath.Join(folder, other+".public")
				text := string(testkit.JSON(t, node))
				if other == role {
					quoted, err := json.Marshal(strings.TrimSuffix(name, "\xed\xa0\xbd"))
					if err != nil {
						t.Fatal(err)
					}
					value := string(quoted)
					if strings.HasSuffix(name, "\xed\xa0\xbd") {
						value = strings.TrimSuffix(value, `"`) + escape.Replace("\xed\xa0\xbd") + `"`
					}
					text = strings.Replace(text, `"operator":"`+node.Operator+`"`, `"operator":`+value, 1)
				}
				if err := os.WriteFile(path, []byte(text), 0o600); err != nil {
					t.Fatal(err)
				}
				args = append(args, "--"+other, path)
			}
			text, err := call(t, args...)
			if err == nil || text != "" {
				t.Errorf("%s %q: %q, %v", role, name, text, err)
			}
			// Half of a surrogate pair is not even a valid JSON text for Go.
			if err != nil && !strings.HasPrefix(err.Error(), rejectedName) && !strings.HasSuffix(name, "\xed\xa0\xbd") {
				t.Errorf("%s %q: %v", role, name, err)
			}
		}
	}
}

const onion = "duckduckgogg42xjoc72x3sjasowoarfbgcmvfimaftt6twagswzczad.onion"

func TestOperatorFilesForTor(t *testing.T) {
	access := filepath.Join(t.TempDir(), "access")
	good(t, "access", access)
	isPrivate(t, access)
	private, public := read[common.Access](t, access), read[common.Access](t, access+".public")
	if public.Token != common.Digest([]byte(private.Token)) || public.Onion == private.Onion {
		t.Error("the public file is wrong")
	}
	line := good(t, "tor-gateway", access+".public")
	if !regexp.MustCompile(`^descriptor:x25519:[A-Z2-7]{52}\n$`).MatchString(line) {
		t.Errorf("wrong line %q", line)
	}
	line = good(t, "tor-watcher", access, onion)
	if !regexp.MustCompile("^" + onion[:56] + `:descriptor:x25519:[A-Z2-7]{52}\n$`).MatchString(line) {
		t.Errorf("wrong line %q", line)
	}
	for _, wrong := range []string{strings.Repeat("a", 56) + ".onion", onion[:len(onion)-6] + ".org"} {
		if _, err := call(t, "tor-watcher", access, wrong); err == nil {
			t.Errorf("%s is accepted", wrong)
		}
	}
	// A private file where a public one belongs would be a leak.
	if _, err := call(t, "tor-gateway", access); err == nil {
		t.Error("the private file is accepted")
	}
	for _, url := range []string{"http://" + onion + "/v2/push", "https://push.example.org/v2/push"} {
		if err := watcher.GatewayURL(url); err != nil {
			t.Errorf("%s: %v", url, err)
		}
	}
	for _, url := range []string{
		"http://push.example.org/v2/push",
		"http://" + onion + "/v1/push",
		"http://" + onion + ":81/v2/push",
		"http://user@" + onion + "/v2/push",
		"http://" + strings.Repeat("a", 56) + ".onion/v2/push",
		"https://push.example.org/v2/push?x",
	} {
		if watcher.GatewayURL(url) == nil {
			t.Errorf("%s is accepted", url)
		}
	}
}

func TestDisposableLabUsesCatalogAndNeverLogsAddresses(t *testing.T) {
	s := testkit.NewServers(t)
	tag := common.Digest(testkit.Bytes(32))[:32]
	owner := common.Encode(testkit.Bytes(32))
	box := s.Grant(t)
	ask := func(revision int, code string) testkit.Event {
		f := testkit.Fields{
			"op": "set", "owner": owner, "revision": revision, "expires": time.Now().Unix() + 3600,
			"box": box, "gateway": s.G.Public.ID, "tag": tag, "pace": 120,
			"wake": common.Encode(make([]byte, 32)),
		}
		if code != "" {
			f["code"] = code
		}
		return testkit.Sign(t, s.W.Public.ID, s.Command(t, f), time.Now(), nil)
	}
	answers, sent := make(chan string, 9), make(chan struct{}, 9)
	sender, err := gateway.New(s.G, func(_ context.Context, sub *gateway.Subscription, code string) error {
		if sub.Endpoint != testkit.Endpoint {
			t.Error("another phone")
		}
		if code != "" {
			answers <- code
		} else {
			sent <- struct{}{}
		}
		return nil
	}, 0, gateway.Capacity)
	if err != nil {
		t.Fatal(err)
	}
	options := watcher.Defaults()
	options.Jitter = 0
	observer, err := watcher.New(s.W, ":memory:", []string{s.G.Public.ID}, options)
	if err != nil {
		t.Fatal(err)
	}
	url := testkit.Relay(t, func(p *testkit.Peer) {
		for {
			frame, open := p.Receive()
			switch {
			case !open:
				return
			case frame.Kind != "REQ":
			case frame.Sub == "control":
				p.Send("EVENT", "control", ask(1, ""))
				p.Send("EOSE", "control")
				select {
				case code := <-answers:
					p.Send("EVENT", "control", ask(2, code))
				case <-time.After(5 * time.Second):
					t.Error("there is no code")
				}
			case slices.Contains(frame.Labels(0), tag):
				p.Send("EOSE", frame.Sub)
				p.Send("EVENT", frame.Sub, testkit.Sign(t, tag, testkit.MLS(1), time.Now(), nil))
			}
		}
	})
	folder := t.TempDir()
	var output locked
	if err := writeCatalog(&output, folder, s.W, s.G); err != nil {
		t.Fatal(err)
	}
	text, err := os.ReadFile(filepath.Join(folder, "catalog.json"))
	if err != nil {
		t.Fatal(err)
	}
	catalog, err := common.ParseCatalog(text)
	if err != nil || catalog.Watchers[0] != s.W.Public || catalog.Gateways[0] != s.G.Public {
		t.Errorf("wrong catalog %s, %v", text, err)
	}
	if !strings.HasPrefix(output.String(), "Каталог для вставки в Echo — "+folder) {
		t.Errorf("wrong output %q", output.String())
	}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	ended := make(chan error, 1)
	go func() { ended <- operate(ctx, &output, observer, sender, []string{url}) }()
	select {
	case <-sent:
	case <-time.After(8 * time.Second):
		t.Fatal("there is no signal")
	}
	testkit.Eventually(t, "the numbers", 3*time.Second, func() bool {
		return strings.Contains(output.String(), "Чатов 1 · FCM принял 2 · Ошибок 0")
	})
	cancel()
	if err := <-ended; err != nil {
		t.Error(err)
	}
	sender.Close()
	if err := observer.Close(); err != nil {
		t.Error(err)
	}
	for _, secret := range []string{tag, box, testkit.Endpoint, s.Sub["auth"].(string), s.W.Secret, owner} {
		if strings.Contains(output.String(), secret) {
			t.Errorf("a secret is in the output: %s", output.String())
		}
	}
}

// locked is a buffer for several goroutines.
type locked struct {
	mu     sync.Mutex
	buffer bytes.Buffer
}

func (l *locked) Write(data []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buffer.Write(data)
}

func (l *locked) String() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buffer.String()
}

// The tests below have no counterpart in Python.

// The Watcher must not be able to read addresses, and the Gateway must not know chats.
func TestRolesDoNotKnowEachOther(t *testing.T) {
	const module = "echo/push/"
	allowed := map[string][]string{
		"internal/watcher": {"internal/common", "internal/limits", "internal/tor"},
		"internal/gateway": {"internal/common", "internal/limits"},
		"internal/common":  nil,
		"internal/limits":  nil,
		"internal/tor":     {"internal/common", "internal/limits"},
		"internal/lists":   {"internal/common"},
		"internal/owner":   {"internal/common", "internal/lists"},
	}
	for name, others := range allowed {
		found, err := build.ImportDir(name, 0)
		if err != nil {
			t.Fatal(err)
		}
		for _, path := range found.Imports {
			if other, own := strings.CutPrefix(path, module); own && !slices.Contains(others, other) {
				t.Errorf("%s imports %s", name, other)
			}
		}
		for _, file := range found.GoFiles {
			text, err := os.ReadFile(filepath.Join(name, file))
			if err != nil {
				t.Fatal(err)
			}
			for where, words := range map[string][]string{
				"internal/watcher": {testkit.DeliveryContext, "fcm.googleapis.com", "p256dh"},
				"internal/gateway": {testkit.LeaseContext, "#h", "nostr"},
				"internal/common":  {testkit.DeliveryContext, testkit.LeaseContext},
			} {
				for _, word := range words {
					if name == where && strings.Contains(string(text), word) {
						t.Errorf("%s/%s has %q", name, file, word)
					}
				}
			}
		}
	}
}

type setup struct {
	folder                 string
	watcher, gateway       string // keys
	access                 string // of the Watcher at the Gateway
	watcherArgs, otherArgs []string
}

// newSetup has the files of one operator with both roles and of another operator.
func newSetup(t *testing.T) *setup {
	t.Helper()
	folder := t.TempDir()
	path := func(name string) string { return filepath.Join(folder, name) }
	good(t, "init", "watcher", "Alpha", path("alpha-w"))
	good(t, "init", "gateway", "Alpha", path("alpha-g"))
	good(t, "init", "gateway", "Beta", path("beta-g"))
	good(t, "init", "watcher", "Beta", path("beta-w"))
	good(t, "access", path("alpha-at-beta"))
	good(t, "access", path("beta-at-alpha"))
	return &setup{
		folder: folder, watcher: path("alpha-w"), gateway: path("alpha-g"), access: path("alpha-at-beta"),
		watcherArgs: []string{
			"--db", path("db"), "--relay", "wss://127.0.0.1:1", "--socks", "socks5://127.0.0.1:1",
			"--gateway", path("beta-g.public"), path("alpha-at-beta"), "https://push.example.org/v2/push",
		},
		otherArgs: []string{
			"--contact", "mailto:tests@example.org", "--port", "0", "--watcher", path("beta-at-alpha.public"),
		},
	}
}

func (s *setup) path(name string) string { return filepath.Join(s.folder, name) }

func TestBothRolesInOneProcessStopOnSIGTERM(t *testing.T) {
	s := newSetup(t)
	for name, args := range map[string][]string{
		"both":    slices.Concat([]string{"both", s.watcher, s.gateway}, s.watcherArgs, s.otherArgs),
		"watcher": slices.Concat([]string{"watcher", s.watcher}, s.watcherArgs),
		"gateway": slices.Concat([]string{"gateway", s.gateway}, s.otherArgs),
	} {
		command := program(t, args...)
		var out, errors locked
		command.Stdout, command.Stderr = &out, &errors
		if err := command.Start(); err != nil {
			t.Fatal(err)
		}
		defer command.Process.Kill()
		if name == "watcher" {
			testkit.Eventually(t, "a database", 5*time.Second, func() bool {
				_, err := os.Stat(s.path("db"))
				return err == nil
			})
			time.Sleep(300 * time.Millisecond)
		} else {
			testkit.Eventually(t, "a port", 5*time.Second, func() bool {
				return strings.Contains(out.String(), "Gateway listens on 127.0.0.1:")
			})
		}
		started := time.Now()
		if err := command.Process.Signal(syscall.SIGTERM); err != nil {
			t.Fatal(err)
		}
		if err := command.Wait(); err != nil {
			t.Errorf("%s: %v, %s", name, err, errors.String())
		}
		if passed := time.Since(started); passed > 5*time.Second {
			t.Errorf("%s stops after %v", name, passed)
		}
		if errors.String() != "" {
			t.Errorf("%s: %s", name, errors.String())
		}
	}
}

func TestAnOperatorNeverUsesTheirOwnGateway(t *testing.T) {
	s := newSetup(t)
	refuses := func(what string, args ...string) {
		t.Helper()
		ctx, cancel := context.WithTimeout(t.Context(), time.Second)
		defer cancel()
		if err := run(ctx, &locked{}, args); err == nil {
			t.Errorf("%s is accepted", what)
		}
	}
	own := slices.Clone(s.watcherArgs)
	own[slices.Index(own, s.path("beta-g.public"))] = s.path("alpha-g.public")
	refuses("the own Gateway", slices.Concat([]string{"both", s.watcher, s.gateway}, own, s.otherArgs)...)
	refuses("the own Gateway of a single role", slices.Concat([]string{"watcher", s.watcher}, own)...)

	// The same Gateway, with another name in its public file.
	hidden := read[common.Public](t, s.path("alpha-g.public"))
	hidden.Operator = "Somebody"
	own[slices.Index(own, s.path("alpha-g.public"))] = write(t, s.path("hidden.public"), hidden)
	refuses("the own Gateway under another name",
		slices.Concat([]string{"both", s.watcher, s.gateway}, own, s.otherArgs)...)

	// The own Watcher among those that may use the own Gateway.
	same := slices.Clone(s.otherArgs)
	same[slices.Index(same, s.path("beta-at-alpha.public"))] = s.path("alpha-at-beta.public")
	refuses("the own Watcher", slices.Concat([]string{"both", s.watcher, s.gateway}, s.watcherArgs, same)...)

	refuses("two names", slices.Concat([]string{"both", s.path("beta-w"), s.gateway}, s.watcherArgs, s.otherArgs)...)
	refuses("keys of the other role", slices.Concat([]string{"both", s.gateway, s.watcher}, s.watcherArgs, s.otherArgs)...)
}

func TestArguments(t *testing.T) {
	s := newSetup(t)
	replaced := func(old, now string) []string {
		args := slices.Concat([]string{"watcher", s.watcher}, s.watcherArgs)
		args[slices.Index(args, old)] = now
		return args
	}
	contact := []string{"gateway", s.gateway, "--contact"}
	known := []string{"--watcher", s.path("beta-at-alpha.public")}
	for _, wrong := range [][]string{
		{}, {"unknown"}, {"init"}, {"init", "both", "Name", s.path("x")},
		{"init", "watcher", "Name", s.path("x"), "more"},
		{"watcher", s.watcher}, {"watcher", s.watcher, "--db"}, {"watcher", s.watcher, "--unknown", "x"},
		{"watcher", s.watcher, "--db", "x", "--db", "y"},
		replaced("wss://127.0.0.1:1", "ws://127.0.0.1:1"),
		replaced("socks5://127.0.0.1:1", "http://127.0.0.1:1"),
		replaced(s.path("alpha-at-beta"), s.path("alpha-at-beta.public")),
		replaced("https://push.example.org/v2/push", "https://push.example.org/"),
		slices.Concat(contact, []string{"tests@example.org"}, known),
		slices.Concat(contact, []string{"mailto:a@example.org", "--port", "x"}, known),
		slices.Concat(contact, []string{"mailto:a@example.org", "--port", "65536"}, known),
		slices.Concat(contact, []string{"mailto:a@example.org", "--jitter", "11"}, known),
		slices.Concat(contact, []string{"mailto:a@example.org"}),
		slices.Concat(contact, []string{"mailto:a@example.org"}, known, known),
		slices.Concat(contact, []string{"mailto:a@example.org", "--watcher", s.path("beta-at-alpha")}),
		{"lab"}, {"lab", "--contact", "nobody"},
	} {
		ctx, cancel := context.WithTimeout(t.Context(), time.Second)
		if err := run(ctx, &locked{}, wrong); err == nil {
			t.Errorf("%q is accepted", wrong)
		}
		cancel()
	}
	a, err := parse([]string{"keys", "--db=x=y", "--gateway", "a", "b", "c", "--gateway", "d", "e", "f"},
		[]string{"KEYS"}, watcherOptions)
	if err != nil {
		t.Fatal(err)
	}
	if a.one("db") != "x=y" || a.plain[0] != "keys" || a.one("socks") != "socks5://127.0.0.1:9050" ||
		len(a.options["gateway"]) != 2 || a.options["gateway"][1][2] != "f" || a.one("relay") != "" {
		t.Errorf("wrong arguments %+v", a)
	}
}

func TestMistakesDoNotShowSecrets(t *testing.T) {
	s := newSetup(t)
	private := read[common.Keys](t, s.gateway)
	access := read[common.Access](t, s.access)
	for _, args := range [][]string{
		{"tor-gateway", s.access}, {"tor-gateway", s.gateway},
		{"catalog", "--watcher", s.watcher, "--gateway", s.gateway},
		slices.Concat([]string{"watcher", s.access}, s.watcherArgs),
		slices.Concat([]string{"gateway", s.access}, s.otherArgs),
		{"access", s.access}, {"init", "gateway", "Alpha", s.gateway},
	} {
		command := program(t, args...)
		text, err := command.CombinedOutput()
		if err == nil {
			t.Errorf("%q is accepted", args)
		}
		for _, secret := range []string{private.Secret, private.Sign, access.Token, access.Onion} {
			if strings.Contains(string(text), secret) {
				t.Errorf("%q shows a secret", args)
			}
		}
	}
}

// Every test of the Python servers has a counterpart here, see testdata/behaviour.tsv.
func TestEveryPythonTestIsPorted(t *testing.T) {
	text, err := os.ReadFile("testdata/behaviour.tsv")
	if err != nil {
		t.Fatal(err)
	}
	listed := map[string]bool{}
	for line := range strings.Lines(string(text)) {
		if strings.HasPrefix(line, "#") {
			continue
		}
		cells := strings.Split(strings.TrimSpace(line), "\t")
		if len(cells) != 4 || listed[cells[0]] {
			t.Fatalf("wrong line %q", line)
		}
		listed[cells[0]] = true
		files, err := filepath.Glob(filepath.Join(cells[1], "*_test.go"))
		if err != nil {
			t.Fatal(err)
		}
		if !slices.ContainsFunc(files, func(file string) bool {
			text, err := os.ReadFile(file)
			return err == nil && bytes.Contains(text, []byte("\nfunc "+cells[2]+"(t *testing.T)"))
		}) {
			t.Errorf("there is no %s in %s", cells[2], cells[1])
		}
	}
	for _, name := range []string{"test_push", "test_abuse"} {
		text, err := os.ReadFile("../" + name + ".py")
		if os.IsNotExist(err) {
			t.Skip("the Python servers are gone")
		}
		if err != nil {
			t.Fatal(err)
		}
		found := regexp.MustCompile(`(?m)^    (?:async )?def (test_\w+)`).FindAllSubmatch(text, -1)
		if len(found) == 0 {
			t.Errorf("no tests in %s", name)
		}
		for _, match := range found {
			full := name + "." + string(match[1])
			if !listed[full] {
				t.Errorf("%s is not ported", full)
			}
			delete(listed, full)
		}
	}
	for name := range listed {
		t.Errorf("%s does not exist", name)
	}
}
