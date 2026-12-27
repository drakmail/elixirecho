// Package tor writes the files of a Tor that belongs to this server alone, and tells it to read them
// again. It knows other servers only by their public addresses.
package tor

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha512"
	"errors"
	"fmt"
	"maps"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/proxy"

	"echo/push/internal/common"
)

// Proxy reads the address of the SOCKS proxy of Tor.
func Proxy(socks string) (address *url.URL, err error) {
	address, err = url.Parse(socks)
	if err != nil || address.Scheme != "socks5" || address.Hostname() == "" || address.Port() == "" {
		return nil, errors.New("the proxy must look like socks5://127.0.0.1:9050")
	}
	return address, nil
}

// Transport sends requests through the SOCKS proxy of Tor, which also resolves the names. There is no
// other way: neither the environment nor an error makes it connect directly.
func Transport(socks string) (*http.Transport, error) {
	address, err := Proxy(socks)
	if err != nil {
		return nil, err
	}
	var login *proxy.Auth
	if address.User != nil {
		password, _ := address.User.Password()
		login = &proxy.Auth{User: address.User.Username(), Password: password}
	}
	dialer, err := proxy.SOCKS5("tcp", address.Host, login, &net.Dialer{Timeout: 20 * time.Second})
	if err != nil {
		return nil, err
	}
	through, ok := dialer.(proxy.ContextDialer)
	if !ok {
		return nil, errors.New("the proxy does not support timeouts")
	}
	return &http.Transport{
		DialContext:            through.DialContext,
		TLSHandshakeTimeout:    30 * time.Second,
		IdleConnTimeout:        15 * time.Second,
		MaxIdleConnsPerHost:    20,
		MaxConnsPerHost:        20,
		MaxResponseHeaderBytes: 16384,
		DisableCompression:     true,
	}, nil
}

// Settings are what Tor has to do for this server.
type Settings struct {
	Socks   string             // where it accepts our connections
	Service ed25519.PrivateKey // the key of the onion service, nil if there is none
	Port    int                // of the Gateway on this computer
}

// Peers are the servers that Tor has to know. The names are ours and become names of files.
type Peers struct {
	Clients  map[string][]byte  // public X25519 keys of those who may reach our onion service
	Services map[string]Service // onion services that we reach
}

type Service struct {
	Host string
	Key  *ecdh.PrivateKey
}

const (
	ours   = "echo-" // files with other names belong to the operator
	nobody = ours + "nobody.auth"
)

// Tor is the folder with these files.
type Tor struct {
	folder  string
	socks   string
	service bool
	port    int // of the Gateway

	mu    sync.Mutex
	stale bool  // Tor has not read the latest files yet
	wire  *wire // to the control port, nil if there is none
}

func (t *Tor) path(parts ...string) string {
	return filepath.Join(append([]string{t.folder}, parts...)...)
}

// Open writes everything that Tor needs for its start. The names of the servers come later.
//
// An onion service without a single authorized client is open to everybody. So before anything else
// it gets a client that nobody can be: its secret key is thrown away at once. This file stays for
// good, and there is no moment without it.
func Open(folder string, settings Settings) (*Tor, error) {
	folder, err := filepath.Abs(folder)
	if err != nil {
		return nil, err
	}
	address, err := Proxy(settings.Socks)
	if err != nil {
		return nil, err
	}
	// A start before this one may have ended between a change and the signal for Tor.
	t := &Tor{
		folder: folder, socks: address.Host, service: settings.Service != nil, port: settings.Port, stale: true,
	}
	folders := []string{"", "data", "clients"}
	if t.service {
		folders = append(folders, "onion", "onion/authorized_clients")
	}
	for _, name := range folders {
		if err := os.MkdirAll(t.path(name), 0o700); err != nil {
			return nil, err
		}
	}
	if t.service {
		if err := t.writeService(settings.Service); err != nil {
			return nil, err
		}
	}
	return t, t.configure()
}

// configure writes the main file. It depends on the network of this computer.
func (t *Tor) configure() error {
	lines := []string{
		"# Written by echo-push, which also replaces it.",
		"DataDirectory " + quoted(t.path("data")),
		"SocksPort " + t.socks,
		"ControlPort 127.0.0.1:auto",
		"ControlPortWriteToFile " + quoted(t.path("control-port")),
		"CookieAuthentication 1",
		"CookieAuthFile " + quoted(t.path("control-cookie")),
		"ClientOnionAuthDir " + quoted(t.path("clients")),
		"# The countries of relays do not matter here, but they would take 30 MB of memory.",
		"GeoIPFile /dev/null",
		"GeoIPv6File /dev/null",
		"# Tor looks at the memory of the computer and not at the limit for this server.",
		"MaxMemInQueues 64 MB",
	}
	if t.service {
		lines = append(lines,
			"HiddenServiceDir "+quoted(t.path("onion")),
			fmt.Sprintf("HiddenServicePort 80 127.0.0.1:%d", t.port),
		)
	}
	if onlyIPv6() {
		lines = append(lines, "ClientUseIPv4 0")
	}
	changed, err := t.write([]byte(strings.Join(lines, "\n")+"\n"), "torrc")
	t.stale = t.stale || changed
	return err
}

// onlyIPv6 tells whether there is no way to the Internet with IPv4. Tor has to be told, or it keeps
// trying. Nothing is sent: connecting a UDP socket only looks for a way. The addresses are those for
// examples.
var onlyIPv6 = func() bool {
	way := func(network, address string) bool {
		conn, err := net.Dial(network, address)
		if err != nil {
			return false
		}
		conn.Close()
		return true
	}
	return !way("udp4", "192.0.2.1:9") && way("udp6", "[2001:db8::1]:9")
}

func quoted(path string) string {
	return `"` + strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(path) + `"`
}

// Config is the file to start Tor with.
func (t *Tor) Config() string { return t.path("torrc") }

func (t *Tor) writeService(key ed25519.PrivateKey) error {
	if current, err := os.ReadFile(t.path("onion/authorized_clients", nobody)); err != nil || !isClient(current) {
		random, err := ecdh.X25519().GenerateKey(rand.Reader)
		if err != nil {
			return err
		}
		if _, err := t.write(client(random.PublicKey().Bytes()), "onion/authorized_clients", nobody); err != nil {
			return err
		}
	}
	// The format of Tor has the hash of the seed, and the scalar in it is clamped.
	secret := sha512.Sum512(key.Seed())
	secret[0] &= 248
	secret[31] = secret[31]&63 | 64
	public := key.Public().(ed25519.PublicKey)
	for name, data := range map[string][]byte{
		"hs_ed25519_secret_key": append([]byte("== ed25519v1-secret: type0 ==\x00\x00\x00"), secret[:]...),
		"hs_ed25519_public_key": append([]byte("== ed25519v1-public: type0 ==\x00\x00\x00"), public...),
		"hostname":              []byte(common.OnionHost(public) + "\n"),
	} {
		if _, err := t.write(data, "onion", name); err != nil {
			return err
		}
	}
	return nil
}

func client(public []byte) []byte {
	return []byte("descriptor:x25519:" + common.Base32(public) + "\n")
}

func isClient(line []byte) bool {
	key, found := strings.CutPrefix(strings.TrimSuffix(string(line), "\n"), "descriptor:x25519:")
	return found && common.IsBase32Key(key)
}

// Set brings the files up to date with the peers. Reload has to follow.
func (t *Tor) Set(peers Peers) error {
	allowed, known := map[string][]byte{}, map[string][]byte{}
	for name, public := range peers.Clients {
		if len(public) != 32 {
			return errors.New("the key of a client for Tor is damaged")
		}
		allowed[ours+name+".auth"] = client(public)
	}
	for name, s := range peers.Services {
		if !common.IsOnionHost(s.Host) {
			return errors.New("the address of an onion service is damaged")
		}
		known[ours+name+".auth_private"] = []byte(
			s.Host[:56] + ":descriptor:x25519:" + common.Base32(s.Key.Bytes()) + "\n")
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.service {
		if _, taken := allowed[nobody]; taken {
			return errors.New("this name is reserved")
		}
		if err := t.fill("onion/authorized_clients", allowed); err != nil {
			return err
		}
	}
	return t.fill("clients", known)
}

// fill first writes the new files and then removes the old ones.
func (t *Tor) fill(folder string, files map[string][]byte) error {
	for _, name := range slices.Sorted(maps.Keys(files)) {
		changed, err := t.write(files[name], folder, name)
		if err != nil {
			return err
		}
		t.stale = t.stale || changed
	}
	entries, err := os.ReadDir(t.path(folder))
	if err != nil {
		return err
	}
	for _, entry := range entries {
		name := entry.Name()
		if _, wanted := files[name]; wanted || name == nobody || !strings.HasPrefix(name, ours) {
			continue
		}
		if err := os.Remove(t.path(folder, name)); err != nil {
			return err
		}
		t.stale = true
	}
	return nil
}

// write replaces a file as a whole and tells whether it was different.
func (t *Tor) write(data []byte, parts ...string) (changed bool, err error) {
	path := t.path(parts...)
	if old, err := os.ReadFile(path); err == nil && bytes.Equal(old, data) {
		return false, nil
	}
	return true, common.Replace(path, data, 0o600)
}

// Stale tells whether Tor still has to read the files again.
func (t *Tor) Stale() bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.stale
}

// Reload makes Tor read its files again if they or the network have changed.
func (t *Tor) Reload(ctx context.Context) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	if err := t.configure(); err != nil {
		return err
	}
	if !t.stale {
		return nil
	}
	if err := t.signal(ctx, "RELOAD"); err != nil {
		return err
	}
	t.stale = false
	return nil
}
