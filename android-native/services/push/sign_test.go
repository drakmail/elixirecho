package main

import (
	"bytes"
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

// typed runs a program at a terminal of its own. The texts are what somebody types at each question.
func (d *desk) typed(texts []string, command ...string) (string, error) {
	d.t.Helper()
	typist := exec.Command(python(d.t), slices.Concat([]string{"testdata/terminal.py", string(testkit.JSON(d.t, texts))}, command)...)
	typist.Env = append(os.Environ(), "ECHO_PUSH_TEST_PROGRAM=1")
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

func (d *desk) catalog(texts []string, args ...string) (string, error) {
	d.t.Helper()
	return d.typed(texts, slices.Concat([]string{python(d.t), "../catalog.py"}, args)...)
}

const line = "\n"

func newDesk(t *testing.T) *desk {
	t.Helper()
	d := &desk{t: t, folder: t.TempDir()}
	d.source, d.remote = d.path("servers.json"), d.path("remote.json")
	twice := []string{testPassword + line, testPassword + line}
	d.push(twice, "list", "key", d.path("go.catalog-key"))
	if text, err := d.catalog(twice, "key", d.path("python.catalog-key")); err != nil {
		t.Fatalf("%v\n%s", err, text)
	}
	write(t, d.remote, lists.Remote{
		Addresses: []string{"https://one.example.org/servers", "https://two.example.org/servers"},
		Keys:      []string{d.key("go"), d.key("python")},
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

func TestTheOwnerSignsLikeInPython(t *testing.T) {
	d := newDesk(t)
	isPrivate(t, d.path("go.catalog-key"))
	d.joins("both", "Alpha")
	d.joins("both", "Beta & <Co>")
	password := []string{testPassword + line}
	text := d.push(password, "list", "sign", d.source, d.path("python.catalog-key"), d.path("out"),
		"--lists", d.remote, "--hurry", "--servers-version", "1", "--phones-version", "7")
	for _, want := range []string{"Watchers Alpha, Beta & <Co>; Gateways Alpha, Beta & <Co>", "servers-1.signed", "phones-7.signed"} {
		if !strings.Contains(text, want) {
			t.Errorf("%q is missing in\n%s", want, text)
		}
	}
	// The key of Python has signed with Go, and Python accepts the list for phones, but not the other.
	phones, servers := d.path("out/phones-7.signed"), d.path("out/servers-1.signed")
	public := d.path("python.catalog-key.public")
	want := "Signed with the primary key\nVersion 7\nWatchers: Alpha, Beta & <Co>\nGateways: Alpha, Beta & <Co>\n"
	if text, err := d.catalog(nil, "verify", phones, "--key", public); err != nil || text != want {
		t.Errorf("%v\n%s", err, text)
	}
	if text, err := d.catalog(nil, "verify", servers, "--key", public); err == nil {
		t.Errorf("Python takes the list for servers for its own\n%s", text)
	}
	// The key of Go signs the same list with Python, byte for byte like Go.
	file, err := os.ReadFile(phones)
	if err != nil {
		t.Fatal(err)
	}
	_, payload, _ := bytes.Cut(file, []byte("\n\n"))
	plain := d.path("catalog.json")
	if err := os.WriteFile(plain, payload, 0o600); err != nil {
		t.Fatal(err)
	}
	signed := d.path("python.signed")
	if text, err := d.catalog(password, "sign", d.path("go.catalog-key"), plain, signed, "--version", "3"); err != nil {
		t.Fatalf("%v\n%s", err, text)
	}
	data, err := os.ReadFile(d.path("go.catalog-key"))
	if err != nil {
		t.Fatal(err)
	}
	key, err := owner.UnlockKey(data, []byte(testPassword))
	if err != nil {
		t.Fatal(err)
	}
	expected, err := lists.Phones.Sign(key, 3, payload)
	if err != nil {
		t.Fatal(err)
	}
	if got, err := os.ReadFile(signed); err != nil || !bytes.Equal(got, expected) {
		t.Errorf("Python and Go sign another text, %v", err)
	}
	for path, want := range map[string]string{
		signed:  "The list for phones, signed with the primary key\nVersion 3\nWatchers Alpha, Beta & <Co>; Gateways Alpha, Beta & <Co>\n",
		servers: "The list for servers, signed with the backup key\nVersion 1\nWatchers Alpha, Beta & <Co>; Gateways Alpha, Beta & <Co>\n",
	} {
		if text := good(t, "list", "verify", path, "--lists", d.remote); text != want {
			t.Errorf("got %q", text)
		}
	}
	if _, err := call(t, "list", "verify", signed, "--key", public); err == nil {
		t.Error("another key is accepted")
	}

	// Nothing has changed, so there is nothing to sign.
	if text := d.push(password, "list", "sign", d.source, d.path("python.catalog-key"), d.path("out"), "--lists", d.remote); !strings.Contains(text, "Nothing has changed") {
		t.Errorf("got %s", text)
	}
	// The backup key has signed, so nobody would accept the primary one.
	if text, err := d.typed(password, os.Args[0], "list", "sign", d.source, d.path("go.catalog-key"), d.path("out"), "--lists", d.remote); err == nil {
		t.Errorf("the primary key signs again\n%s", text)
	}
	if text := good(t, "list", "show", d.source); !strings.Contains(text, `active   watcher "Alpha"`) ||
		!strings.Contains(text, "version 7, not seen in public yet") || !strings.Contains(text, `contact "Alpha at example"`) {
		t.Errorf("got\n%s", text)
	}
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
		"list", "sign", d.source, d.path("go.catalog-key"), d.path("out"), "--lists", d.remote,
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
	if err != nil || !strings.Contains(text, "interrupted") || strings.Contains(text, "-echo ") || !strings.Contains(text, " echo ") {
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
	d.push(password, "list", "sign", d.source, d.path("go.catalog-key"), d.path("out"), "--lists", d.remote, "--servers-version", "1")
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
		command := exec.Command(python(t), "../../tools/check-push-remote")
		if strings.Contains(string(text), `"keys":[]`) {
			command.Args = append(command.Args, "--without-remote-catalog")
		}
		command.Stdin = bytes.NewReader(text)
		if out, err := command.CombinedOutput(); err != nil {
			t.Errorf("a release refuses %s: %v, %s", text, err, out)
		}
	}
}

func TestAFolderKeepsItsKeys(t *testing.T) {
	path := filepath.Join(t.TempDir(), "server")
	if _, err := call(t, "join", path); err == nil || !strings.Contains(err.Error(), "echo-push create") {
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
		{"join", other, "--host", "push.example.org"}, {"run", other, "--contact", "mailto:a@example.org"},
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
		return err == nil && strings.Contains(text, "List: none") && strings.Contains(text, `"Beta" (`) &&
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
