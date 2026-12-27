package tor

import (
	"bufio"
	"context"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/hex"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"

	"echo/push/internal/common"
)

func agree(t *testing.T) *ecdh.PrivateKey {
	t.Helper()
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

func onion(t *testing.T) (ed25519.PrivateKey, string) {
	t.Helper()
	public, key, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return key, common.OnionHost(public)
}

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func names(t *testing.T, folder string) (result []string) {
	t.Helper()
	entries, err := os.ReadDir(folder)
	must(t, err)
	for _, entry := range entries {
		result = append(result, entry.Name())
	}
	return result
}

func text(t *testing.T, parts ...string) string {
	t.Helper()
	data, err := os.ReadFile(filepath.Join(parts...))
	must(t, err)
	return string(data)
}

const socks = "socks5://127.0.0.1:9050"

func TestAnOnionServiceIsNeverOpenToEverybody(t *testing.T) {
	folder := filepath.Join(t.TempDir(), "tor")
	key, host := onion(t)
	settings := Settings{Socks: socks, Service: key, Port: 8761}
	first, err := Open(folder, settings)
	must(t, err)
	clients := filepath.Join(folder, "onion", "authorized_clients")
	line := regexp.MustCompile(`^descriptor:x25519:[A-Z2-7]{52}\n$`)
	if got := names(t, clients); !slices.Equal(got, []string{nobody}) || !line.MatchString(text(t, clients, nobody)) {
		t.Fatalf("clients %v", got)
	}
	placeholder := text(t, clients, nobody)
	a, b := agree(t), agree(t)
	peers := func(keys map[string]*ecdh.PrivateKey) Peers {
		p := Peers{Clients: map[string][]byte{}}
		for name, key := range keys {
			p.Clients[name] = key.PublicKey().Bytes()
		}
		return p
	}
	// A file of the operator is none of our business.
	must(t, os.WriteFile(filepath.Join(clients, "friend.auth"), []byte(placeholder), 0o600))
	for _, step := range []struct {
		peers Peers
		files []string
	}{
		{peers(map[string]*ecdh.PrivateKey{"a": a, "b": b}), []string{"echo-a.auth", "echo-b.auth", nobody, "friend.auth"}},
		{peers(map[string]*ecdh.PrivateKey{"b": b}), []string{"echo-b.auth", nobody, "friend.auth"}},
		{Peers{}, []string{nobody, "friend.auth"}},
	} {
		must(t, first.Set(step.peers))
		if got := names(t, clients); !slices.Equal(got, step.files) {
			t.Errorf("clients %v, not %v", got, step.files)
		}
		for name, key := range step.peers.Clients {
			if got := text(t, clients, "echo-"+name+".auth"); got != "descriptor:x25519:"+common.Base32(key)+"\n" {
				t.Errorf("%s has the line %q", name, got)
			}
		}
	}
	if err := first.Set(Peers{Clients: map[string][]byte{"nobody": a.PublicKey().Bytes()}}); err == nil {
		t.Error("a server takes the name of the placeholder")
	}
	if err := first.Set(Peers{Clients: map[string][]byte{"a": nil}}); err == nil {
		t.Error("an empty key is accepted")
	}
	// Another start keeps everything. A damaged placeholder gets replaced.
	must(t, first.Set(peers(map[string]*ecdh.PrivateKey{"a": a})))
	_, err = Open(folder, settings)
	must(t, err)
	if text(t, clients, nobody) != placeholder {
		t.Error("the placeholder has changed")
	}
	must(t, os.WriteFile(filepath.Join(clients, nobody), nil, 0o600))
	_, err = Open(folder, settings)
	must(t, err)
	if !line.MatchString(text(t, clients, nobody)) || text(t, clients, nobody) == placeholder {
		t.Error("the placeholder is still damaged")
	}
	if !slices.Contains(names(t, clients), "echo-a.auth") {
		t.Error("a start removes a client")
	}
	if text(t, folder, "onion", "hostname") != host+"\n" {
		t.Error("another address")
	}
	for name, size := range map[string]int{"hs_ed25519_secret_key": 96, "hs_ed25519_public_key": 64} {
		if got := len(text(t, folder, "onion", name)); got != size {
			t.Errorf("%s has %d bytes", name, got)
		}
	}
}

func TestTheFilesForAWatcher(t *testing.T) {
	folder := filepath.Join(t.TempDir(), `a "strange" folder`)
	must(t, os.MkdirAll(folder, 0o700))
	files, err := Open(folder, Settings{Socks: "socks5://127.0.0.1:9150"})
	must(t, err)
	config := text(t, files.Config())
	if strings.Contains(config, "HiddenService") || !strings.Contains(config, "SocksPort 127.0.0.1:9150\n") ||
		!strings.Contains(config, `a \"strange\" folder/clients"`) {
		t.Errorf("wrong settings\n%s", config)
	}
	if got := names(t, folder); slices.Contains(got, "onion") {
		t.Errorf("there is a folder for an onion service: %v", got)
	}
	key := agree(t)
	_, host := onion(t)
	must(t, files.Set(Peers{Services: map[string]Service{"g": {host, key}}}))
	want := host[:56] + ":descriptor:x25519:" + common.Base32(key.Bytes()) + "\n"
	if got := text(t, folder, "clients", "echo-g.auth_private"); got != want {
		t.Error("wrong key of a client")
	}
	info, err := os.Stat(filepath.Join(folder, "clients", "echo-g.auth_private"))
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Errorf("mode %v, %v", info.Mode(), err)
	}
	if err := files.Set(Peers{Services: map[string]Service{"g": {"push.example.org", key}}}); err == nil {
		t.Error("a site is an onion service")
	}
	must(t, files.Set(Peers{}))
	if got := names(t, filepath.Join(folder, "clients")); len(got) > 0 {
		t.Errorf("there are still keys: %v", got)
	}
}

// control answers like the control port of Tor and remembers the commands.
func control(t *testing.T, folder string, answers ...string) chan string {
	t.Helper()
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	must(t, err)
	t.Cleanup(func() { listener.Close() })
	cookie := strings.Repeat("c", 32)
	must(t, os.WriteFile(filepath.Join(folder, "control-cookie"), []byte(cookie), 0o600))
	must(t, os.WriteFile(filepath.Join(folder, "control-port"), []byte("PORT="+listener.Addr().String()+"\n"), 0o600))
	commands := make(chan string, 9)
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			lines := bufio.NewScanner(conn)
			for _, answer := range answers {
				if !lines.Scan() {
					break
				}
				commands <- lines.Text()
				conn.Write([]byte(answer + "\r\n"))
			}
			conn.Close()
		}
	}()
	return commands
}

func TestTorReadsTheFilesOnlyAfterAChange(t *testing.T) {
	folder := t.TempDir()
	key, _ := onion(t)
	files, err := Open(folder, Settings{Socks: socks, Service: key, Port: 1})
	must(t, err)
	if err := files.Reload(t.Context()); err == nil || !strings.Contains(err.Error(), "not running") {
		t.Errorf("got %v", err)
	}
	commands := control(t, folder, "250 OK", "250 OK")
	must(t, files.Reload(t.Context()))
	want := "AUTHENTICATE " + hex.EncodeToString([]byte(strings.Repeat("c", 32)))
	if a, b := <-commands, <-commands; a != want || b != "SIGNAL RELOAD" {
		t.Errorf("commands %q and %q", a, b)
	}
	must(t, files.Reload(t.Context()))
	peers := Peers{Clients: map[string][]byte{"a": agree(t).PublicKey().Bytes()}}
	must(t, files.Set(peers))
	if !files.Stale() {
		t.Error("a new client changes nothing")
	}
	must(t, files.Reload(t.Context()))
	<-commands
	<-commands
	must(t, files.Set(peers))
	if files.Stale() || len(commands) > 0 {
		t.Error("the same client is news")
	}
	// A failure is remembered until it is repaired.
	must(t, files.Set(Peers{}))
	control(t, folder, "515 Authentication failed")
	if err := files.Reload(t.Context()); err == nil || !strings.Contains(err.Error(), "515") {
		t.Errorf("got %v", err)
	}
	control(t, folder, "250 OK", "250 OK")
	if !files.Stale() {
		t.Error("a failure is forgotten")
	}
	must(t, files.Reload(t.Context()))
	if files.Stale() {
		t.Error("Tor has to read the files again and again")
	}
	for _, wrong := range []string{"", "PORT=example.org:1", "UNIX_PORT=/tmp/x", "PORT=127.0.0.1"} {
		must(t, os.WriteFile(filepath.Join(folder, "control-port"), []byte(wrong), 0o600))
		must(t, files.Set(Peers{Clients: map[string][]byte{"b" + hex.EncodeToString([]byte(wrong)): make([]byte, 32)}}))
		if err := files.Reload(t.Context()); err == nil {
			t.Errorf("%q is a control port", wrong)
		}
	}
}

func TestNothingGoesAroundTheProxy(t *testing.T) {
	reached := false
	server := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { reached = true }))
	defer server.Close()
	closed, err := net.Listen("tcp", "127.0.0.1:0")
	must(t, err)
	closed.Close()
	t.Setenv("HTTP_PROXY", server.URL)
	t.Setenv("ALL_PROXY", "")
	transport, err := Transport("socks5://" + closed.Addr().String())
	must(t, err)
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, "GET", server.URL, nil)
	must(t, err)
	if _, err := transport.RoundTrip(request); err == nil || reached {
		t.Error("there is another way")
	}
	for _, wrong := range []string{"", "http://127.0.0.1:9050", "socks5://", "socks5://127.0.0.1", "127.0.0.1:9050"} {
		if _, err := Transport(wrong); err == nil {
			t.Errorf("%q is a proxy", wrong)
		}
	}
}
