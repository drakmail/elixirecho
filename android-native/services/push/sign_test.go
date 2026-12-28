package main

import (
	"bytes"
	"encoding/hex"
	"encoding/json/v2"
	"errors"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/lists"
	"echo/push/internal/owner"
	"echo/push/internal/testkit"
)

const testPassword = "only for tests, пароль"

// desk is the folder of the owner of the lists, with throwaway keys and the real commands.
type desk struct {
	t      *testing.T
	folder string
	source string
	remote string // instead of the built-in keys and addresses
}

func (d *desk) path(name string) string { return filepath.Join(d.folder, name) }

// python runs two small programs without other libraries: a person at a terminal and the check of a
// release of the app.
func python(t *testing.T) string {
	t.Helper()
	path, err := exec.LookPath("python3")
	if err != nil {
		t.Skip("this test needs python3")
	}
	return path
}

// typed runs a program at a terminal of its own. The texts are what somebody types at each question.
func (d *desk) typed(texts []string, command ...string) (string, error) {
	d.t.Helper()
	typist := exec.Command(python(d.t), slices.Concat([]string{"testdata/terminal.py", string(testkit.JSON(d.t, texts))}, command)...)
	typist.Env = append(os.Environ(), "ECHO_TEST_PROGRAM=1")
	text, err := typist.Output()
	if strings.Contains(string(text), testPassword) {
		d.t.Errorf("the password is on the screen: %s", text)
	}
	return string(text), err
}

func (d *desk) push(texts []string, args ...string) string {
	d.t.Helper()
	text, err := d.typed(texts, slices.Concat([]string{os.Args[0]}, args)...)
	if err != nil {
		d.t.Fatalf("%v: %v\n%s", args, err, text)
	}
	return text
}

const line = "\n"

func newDesk(t *testing.T) *desk {
	t.Helper()
	d := &desk{t: t, folder: t.TempDir()}
	d.source, d.remote = d.path("servers.json"), d.path("remote.json")
	twice := []string{testPassword + line, testPassword + line}
	for _, name := range []string{"primary", "backup"} {
		d.push(twice, "list", "key", d.path(name+".catalog-key"))
	}
	write(t, d.remote, lists.Remote{
		Addresses: []string{"https://one.example.org/servers", "https://two.example.org/servers"},
		Keys:      []string{d.key("primary"), d.key("backup")},
	})
	return d
}

func (d *desk) key(name string) string {
	d.t.Helper()
	text, err := os.ReadFile(d.path(name + ".catalog-key.public"))
	if err != nil {
		d.t.Fatal(err)
	}
	return strings.TrimSpace(string(text))
}

func (d *desk) joins(kind, operator string) string {
	d.t.Helper()
	path := d.path(operator)
	good(d.t, "create", path, kind, operator)
	message := d.path(operator + ".txt")
	text := good(d.t, "join", path, "--contact", operator+" at example")
	if err := os.WriteFile(message, []byte("Hi!\n"+text), 0o600); err != nil {
		d.t.Fatal(err)
	}
	good(d.t, "list", "add", d.source, message)
	return path
}

func TestTheOwnerSignsBothLists(t *testing.T) {
	d := newDesk(t)
	d.joins("both", "Alpha")
	d.joins("both", "Beta & <Co>")
	password := []string{testPassword + line}
	sign := []string{
		"list", "sign", d.source, d.path("backup.catalog-key"), d.path("out"), "--lists", d.remote,
		"--hurry", "--servers-version", "1", "--phones-version", "7",
	}
	// A file is never replaced, and then no number of a version is used up.
	write(t, filepath.Join(d.folder, "phones-7.signed"), "older")
	if text, err := d.typed(password, slices.Concat([]string{os.Args[0]}, slices.Replace(slices.Clone(sign), 4, 5, d.folder))...); err == nil ||
		!strings.Contains(text, "already exists") || read[string](t, d.path("phones-7.signed")) != "older" ||
		isThere(d.path("servers-1.signed")) != nil {
		t.Errorf("a file is replaced: %v\n%s", err, text)
	}
	text := d.push(password, sign...)
	const everybody = "Watchers Alpha, Beta & <Co>; Gateways Alpha, Beta & <Co>"
	for _, want := range []string{everybody, "servers-1.signed", "phones-7.signed"} {
		if !strings.Contains(text, want) {
			t.Errorf("%q is missing in\n%s", want, text)
		}
	}
	phones, servers := d.path("out/phones-7.signed"), d.path("out/servers-1.signed")
	public := func(name string) []string { return []string{"--key", d.path(name + ".catalog-key.public")} }
	for _, one := range []struct {
		file string
		args []string
		want string
	}{
		{phones, []string{"--app", d.remote}, "The list for phones, signed with the backup key\nVersion 7\n"},
		{phones, []string{"--lists", d.remote}, "The list for phones, signed with the backup key\nVersion 7\n"},
		{phones, slices.Concat(public("backup"), public("primary")), "The list for phones, signed with the primary key\nVersion 7\n"},
		{servers, []string{"--lists", d.remote}, "The list for servers, signed with the backup key\nVersion 1\n"},
	} {
		if text := good(t, slices.Concat([]string{"list", "verify", one.file}, one.args)...); text != one.want+everybody+"\n" {
			t.Errorf("%v: got %q", one.args, text)
		}
	}
	empty := write(t, d.path("empty.json"), lists.Remote{Addresses: []string{}, Keys: []string{}})
	for name, args := range map[string][]string{
		"another key":                 slices.Concat([]string{phones}, public("primary")),
		"the list of the other kind":  {servers, "--app", d.remote},
		"an app without keys":         {phones, "--app", empty},
		"nobody's key":                {phones},
		"two answers to one question": slices.Concat([]string{phones, "--app", d.remote}, public("backup")),
	} {
		if text, err := call(t, slices.Concat([]string{"list", "verify"}, args)...); err == nil {
			t.Errorf("%s is accepted\n%s", name, text)
		}
	}

	// Nothing has changed, so there is nothing to sign.
	if text := d.push(password, "list", "sign", d.source, d.path("backup.catalog-key"), d.path("out"), "--lists", d.remote); !strings.Contains(text, "Nothing has changed") {
		t.Errorf("got %s", text)
	}
	// The backup key has signed, so nobody would accept the primary one.
	if text, err := d.typed(password, os.Args[0], "list", "sign", d.source, d.path("primary.catalog-key"), d.path("out"), "--lists", d.remote); err == nil {
		t.Errorf("the primary key signs again\n%s", text)
	}
	if text := good(t, "list", "show", d.source); !strings.Contains(text, `active   watcher "Alpha"`) ||
		!strings.Contains(text, "version 7, not seen in public yet") || !strings.Contains(text, `contact "Alpha at example"`) {
		t.Errorf("got\n%s", text)
	}
}

// Before there are servers, both lists are empty. An app without a list would ask for it in vain.
func TestTheFirstListsMayBeEmpty(t *testing.T) {
	d := newDesk(t)
	password := []string{testPassword + line}
	sign := func(folder string, options ...string) (string, error) {
		return d.typed(password, slices.Concat([]string{
			os.Args[0], "list", "sign", d.source, d.path("primary.catalog-key"), d.path(folder), "--lists", d.remote,
		}, options)...)
	}
	first := []string{"--servers-version", "1", "--phones-version", "1"}
	if text, err := sign("out", first...); err == nil || !strings.Contains(text, "--empty") {
		t.Errorf("an empty list is signed by mistake: %v\n%s", err, text)
	}
	if text, err := sign("out", append(first, "--empty")...); err != nil {
		t.Fatalf("%v\n%s", err, text)
	}
	nobody := "signed with the primary key\nVersion 1\nWatchers none; Gateways none\n"
	if text := good(t, "list", "verify", d.path("out/phones-1.signed"), "--app", d.remote); text != "The list for phones, "+nobody {
		t.Errorf("got %q", text)
	}
	if text := good(t, "list", "verify", d.path("out/servers-1.signed"), "--lists", d.remote); text != "The list for servers, "+nobody {
		t.Errorf("got %q", text)
	}
	// The first servers need no options. Phones wait until all servers know them.
	d.joins("both", "Alpha")
	d.joins("both", "Beta")
	if text, err := sign("out"); err == nil || !strings.Contains(text, "--empty") {
		t.Errorf("the list for phones is empty without a question: %v\n%s", err, text)
	}
	if text, err := sign("out", "--empty"); err != nil || !strings.Contains(text, "servers-2.signed") || strings.Contains(text, "phones-2.signed") {
		t.Errorf("%v\n%s", err, text)
	}
}

func TestAKeyIsNeverReplacedOrShown(t *testing.T) {
	text, err := os.ReadFile("../../.gitignore")
	if err != nil || !slices.Contains(strings.Fields(string(text)), "*"+owner.Suffix) {
		t.Errorf("git does not ignore the keys, %v", err)
	}
	d := &desk{t: t, folder: t.TempDir()}
	path := d.path("primary.catalog-key")
	twice := []string{testPassword + line, testPassword + line}
	shown := d.push(twice, "list", "key", path)
	isPrivate(t, path)
	data, err1 := os.ReadFile(path)
	public, err2 := os.ReadFile(path + ".public")
	if err := errors.Join(err1, err2); err != nil {
		t.Fatal(err)
	}
	key, err := owner.UnlockKey(data, []byte(testPassword))
	if err != nil {
		t.Fatal(err)
	}
	if string(public) != owner.PublicKey(key)+"\n" || !strings.Contains(shown, owner.PublicKey(key)) {
		t.Errorf("another public key: %s\n%s", public, shown)
	}
	for name, text := range map[string]string{"key": string(data), "public": string(public), "output": shown} {
		for _, secret := range []string{testPassword, string(key.Seed()), common.Encode(key.Seed()), hex.EncodeToString(key.Seed())} {
			if strings.Contains(text, secret) {
				t.Errorf("a secret is in the %s", name)
			}
		}
	}
	// One of the two files is enough to refuse.
	for kept, removed := range map[string]string{path: path + ".public", path + ".public": path} {
		before, copied := content(t, kept), content(t, removed)
		if err := os.Remove(removed); err != nil {
			t.Fatal(err)
		}
		if text, err := d.typed(twice, os.Args[0], "list", "key", path); err == nil || !strings.Contains(text, "already exists") {
			t.Errorf("%v\n%s", err, text)
		}
		if content(t, kept) != before || isThere(removed) != nil {
			t.Error("the files have changed")
		}
		if err := os.WriteFile(removed, []byte(copied), 0o600); err != nil {
			t.Fatal(err)
		}
	}
}

func content(t *testing.T, path string) string {
	t.Helper()
	text, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return string(text)
}

func TestAPasswordComesOnlyFromATerminal(t *testing.T) {
	d := newDesk(t)
	path := d.path("other.catalog-key")
	for name, texts := range map[string][]string{
		"short": {"elevenchars" + line}, "different": {testPassword + line, testPassword + "x" + line},
	} {
		if text, err := d.typed(texts, os.Args[0], "list", "key", path); err == nil {
			t.Errorf("a password is accepted: %s\n%s", name, text)
		}
	}
	d.joins("both", "Alpha")
	d.joins("both", "Beta")
	sign := []string{
		"list", "sign", d.source, d.path("primary.catalog-key"), d.path("out"), "--lists", d.remote,
		"--servers-version", "1", "--phones-version", "1",
	}
	if text, err := d.typed([]string{"wrong password" + line}, slices.Concat([]string{os.Args[0]}, sign)...); err == nil ||
		!strings.Contains(text, "wrong password or damaged file") {
		t.Errorf("%v\n%s", err, text)
	}
	// Without a terminal nothing is read from a pipe.
	for _, args := range [][]string{{"list", "key", path}, sign} {
		command := program(t, args...)
		command.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
		command.Stdin = strings.NewReader(testPassword + line + testPassword + line)
		text, err := command.CombinedOutput()
		if err == nil || !strings.Contains(string(text), "only be typed in a terminal") {
			t.Errorf("%v: %v\n%s", args, err, text)
		}
	}
	for _, name := range []string{path, path + ".public", d.path("out")} {
		if _, err := os.Lstat(name); err == nil {
			t.Errorf("%s exists after an error", name)
		}
	}
	// After Ctrl+C the terminal shows what is typed again.
	text, err := d.typed([]string{"\x03"}, "sh", "-c", `trap : INT; "$0" list key "$1"; stty -a`, os.Args[0], path)
	words := strings.Fields(text) // stty may put every word on its own line
	if err != nil || !strings.Contains(text, "interrupted") || slices.Contains(words, "-echo") || !slices.Contains(words, "echo") {
		t.Errorf("%v\n%s", err, text)
	}
	if _, err := call(t, "list", "key", d.path("name")); err == nil || !strings.Contains(err.Error(), owner.Suffix) {
		t.Errorf("git would not ignore this name: %v", err)
	}
}

func TestOnlyAPublicListStartsTheClock(t *testing.T) {
	d := newDesk(t)
	d.joins("both", "Alpha")
	d.joins("both", "Beta")
	password := []string{testPassword + line}
	d.push(password, "list", "sign", d.source, d.path("primary.catalog-key"), d.path("out"), "--lists", d.remote, "--servers-version", "1")
	servers, err := os.ReadFile(d.path("out/servers-1.signed"))
	if err != nil {
		t.Fatal(err)
	}
	files := map[string][]byte{"https://one.example.org/servers": servers}
	usual := listTransport
	defer func() { listTransport = usual }()
	listTransport = func(socks string) (http.RoundTripper, error) {
		if socks != "socks5://127.0.0.1:9050" {
			t.Errorf("another way to the lists: %s", socks)
		}
		return answers(files), nil
	}
	known := func() (count int) {
		s, err := owner.Load(d.source)
		if err != nil {
			t.Fatal(err)
		}
		for _, server := range s.Servers {
			if !server.Known.IsZero() {
				count++
			}
		}
		return count
	}
	args := []string{"list", "published", d.source, "--lists", d.remote}
	if text, err := call(t, args...); err == nil || known() != 0 {
		t.Errorf("one address is enough: %v\n%s", err, text)
	}
	files["https://two.example.org/servers"] = servers[:len(servers)-1]
	if text, err := call(t, args...); err == nil || known() != 0 {
		t.Errorf("different files are published: %v\n%s", err, text)
	}
	files["https://two.example.org/servers"] = servers
	text := good(t, args...)
	if known() != 4 || !strings.Contains(text, "both addresses have version 1 for servers") ||
		!strings.Contains(text, "can be given to phones after "+time.Now().Add(owner.KnownAfter).Format("2006-01-02")) ||
		!strings.Contains(text, "nobody knows an address of the list for phones") {
		t.Errorf("got\n%s", text)
	}
}

type answers map[string][]byte

func (a answers) RoundTrip(r *http.Request) (*http.Response, error) {
	file, found := a[r.URL.String()]
	if !found {
		return nil, errors.New("no answer")
	}
	return (&network{sites: map[string][]byte{r.URL.String(): file}}).RoundTrip(r)
}

// The app and the servers must know the same keys. Until there are real ones, all files are empty.
func TestTheAppAndTheServersHaveTheSameKeys(t *testing.T) {
	app, err := os.ReadFile("../../app/src/main/res/raw/push_remote.json")
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(app, phonesRemote) {
		t.Error("remote/phones.json must be a copy of push_remote.json in the app")
	}
	phones, err := lists.ParseRemote(phonesRemote)
	if err != nil {
		t.Fatal(err)
	}
	servers, err := lists.ParseRemote(serversRemote)
	if err != nil {
		t.Fatal(err)
	}
	if len(servers.Keys) > 0 && !slices.Equal(phones.Keys, servers.Keys) {
		t.Error("remote/servers.json has other keys than the app")
	}
	for _, address := range servers.Addresses {
		if slices.Contains(phones.Addresses, address) {
			t.Errorf("%s has both lists", address)
		}
	}
	// The check of a release of the app has the same opinion about these files.
	var files [][]byte
	for _, remote := range []*lists.Remote{phones, servers} {
		text, err := json.Marshal(remote)
		if err != nil {
			t.Fatal(err)
		}
		files = append(files, text)
	}
	for _, text := range files {
		var options []string
		if strings.Contains(string(text), `"keys":[]`) {
			options = []string{"--without-remote-catalog"}
		}
		if refused, output := refusesRelease(t, string(text), options...); refused {
			t.Errorf("a release refuses %s: %s", text, output)
		}
	}
}

func TestAFolderKeepsItsKeys(t *testing.T) {
	path := filepath.Join(t.TempDir(), "server")
	if _, err := call(t, "join", path); err == nil || !strings.Contains(err.Error(), "no keys") {
		t.Errorf("got %v", err)
	}
	good(t, "create", path, "watcher", "Alpha")
	before, err := os.ReadFile(filepath.Join(path, watcherFile))
	if err != nil {
		t.Fatal(err)
	}
	isPrivate(t, filepath.Join(path, watcherFile))
	for _, args := range [][]string{{"watcher", "Alpha"}, {"both", "Alpha"}, {"gateway", "Beta"}, {"nothing", "Alpha"}} {
		if _, err := call(t, slices.Concat([]string{"create", path}, args)...); err == nil {
			t.Errorf("%v is accepted", args)
		}
	}
	good(t, "create", path, "gateway", "Alpha")
	if after, err := os.ReadFile(filepath.Join(path, watcherFile)); err != nil || !bytes.Equal(before, after) {
		t.Error("the keys have changed")
	}
	f, err := openFolder(path)
	if err != nil {
		t.Fatal(err)
	}
	message := good(t, "join", path, "--contact", "@alpha", "--host", "push.example.org")
	for _, secret := range []string{f.watcher.keys.Secret, f.gateway.keys.Secret, f.gateway.keys.Sign} {
		if strings.Contains(message, secret) {
			t.Error("a secret is in the request")
		}
	}
	found, err := lists.ReadRequests(message)
	if err != nil || len(found) != 2 || found[0].Watcher == nil || found[1].Gateway.Host != "push.example.org" ||
		found[1].Contact != "@alpha" {
		t.Fatalf("%d requests, %v", len(found), err)
	}
	text, err := json.Marshal(found[1].Gateway)
	if err != nil || strings.Contains(string(text), "@alpha") {
		t.Errorf("the contact is in the entry: %v", err)
	}
	leave, err := lists.ReadRequests(good(t, "leave", path))
	if err != nil || len(leave) != 2 || leave[0].Action != lists.Leave || !leave[1].ComesFrom(found[1].Proof) {
		t.Errorf("%d requests, %v", len(leave), err)
	}
	for _, args := range [][]string{
		{"join", path, "--host", "http://push.example.org"}, {"join", path, "--contact", "a\nb"},
		{"join", path, "--replaces", path + "-old"}, {"run", path}, {"run", path, "--contact", "me"},
		{"run", path, "--contact", "mailto:a@example.org", "--relay", "ws://relay.example.org"},
		{"run", path, "--contact", "mailto:a@example.org", "--socks", "none"}, {"check", path},
	} {
		if _, err := call(t, args...); err == nil {
			t.Errorf("%v is accepted", args)
		}
	}
	other := filepath.Join(t.TempDir(), "watcher")
	good(t, "create", other, "watcher", "Gamma")
	for _, args := range [][]string{
		{"join", other, "--host", "push.example.org"}, {"run", other, "--host", "push.example.org"},
		{"check", other}, {"join", other, "--replaces", other + "-old"},
	} {
		if _, err := call(t, args...); err == nil {
			t.Errorf("%v is accepted", args)
		}
	}
}

// Without a public list a server works with the files of its operator, now with files for Tor too.
func TestAServerInOneFolderStopsOnSIGTERM(t *testing.T) {
	s := newSetup(t)
	folder := filepath.Join(t.TempDir(), "server")
	good(t, "create", folder, "both", "Alpha")
	port := freePort(t)
	command := program(t, "run", folder, "--contact", "mailto:tests@example.org", "--port", strconv.Itoa(port),
		"--relay", "wss://127.0.0.1:1", "--socks", "socks5://127.0.0.1:1", "--watcher", s.path("beta-at-alpha.public"),
		"--gateway", s.path("beta-g.public"), s.access, "http://"+onion+"/v2/push")
	var out, problems locked
	command.Stdout, command.Stderr = &out, &problems
	if err := command.Start(); err != nil {
		t.Fatal(err)
	}
	defer command.Process.Kill()
	testkit.Eventually(t, "a status", 10*time.Second, func() bool {
		text, err := call(t, "status", folder)
		return err != nil && strings.Contains(text, "List: none") && strings.Contains(text, `"Beta" (`) &&
			strings.Contains(text, "Problem: Tor is not running")
	})
	access := read[common.Access](t, s.access)
	files, err := filepath.Glob(filepath.Join(folder, "tor", "clients", "*.auth_private"))
	if err != nil || len(files) != 1 {
		t.Fatalf("files for Tor: %v, %v", files, err)
	}
	if text, err := os.ReadFile(files[0]); err != nil || string(text) != onion[:56]+":descriptor:x25519:"+access.Onion+"\n" {
		t.Errorf("a wrong key for Tor, %v", err)
	}
	files, err = filepath.Glob(filepath.Join(folder, "tor", "onion", "authorized_clients", "*.auth"))
	if err != nil || len(files) != 2 {
		t.Errorf("clients for Tor: %v, %v", files, err)
	}
	if err := command.Process.Signal(syscall.SIGTERM); err != nil {
		t.Fatal(err)
	}
	if err := command.Wait(); err != nil {
		t.Errorf("%v: %s", err, problems.String())
	}
	if text := problems.String(); strings.Count(text, "\n") != 1 || !strings.Contains(text, "Tor is not running") {
		t.Errorf("messages:\n%s", text)
	}
}
