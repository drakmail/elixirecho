package testkit

import (
	"bufio"
	"crypto/ecdh"
	"encoding/base32"
	"encoding/binary"
	"io"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"testing"
)

// Onions is a network of stand-ins for Tor. Each of them reads the files of one server like the real
// program does: at its start and after a signal at its control port. A client reaches an onion
// service only with a key that the service knows.
type Onions struct {
	t testing.TB

	mu       sync.Mutex
	services map[string]*Onion
	refused  int
}

// Onion is the stand-in for one server.
type Onion struct {
	net     *Onions
	folder  string
	socks   net.Listener
	control net.Listener

	mu      sync.Mutex
	host    string // of the own service
	port    string
	allowed map[string]bool
	keys    map[string]string // public keys of this client by the name of the service
	reloads int
}

func NewOnions(t testing.TB) *Onions {
	return &Onions{t: t, services: map[string]*Onion{}}
}

// Refused is the number of connections without a permission.
func (n *Onions) Refused() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.refused
}

// Listen opens the SOCKS port. The files can come later, before Start.
func (n *Onions) Listen(folder string) (o *Onion, socks string) {
	n.t.Helper()
	o = &Onion{net: n, folder: folder}
	for _, into := range []*net.Listener{&o.socks, &o.control} {
		listener, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			n.t.Fatal(err)
		}
		n.t.Cleanup(func() { listener.Close() })
		*into = listener
	}
	return o, "socks5://" + o.socks.Addr().String()
}

// Start does what starting Tor does.
func (o *Onion) Start() {
	o.net.t.Helper()
	port := "PORT=" + o.control.Addr().String() + "\n"
	for name, text := range map[string]string{"control-port": port, "control-cookie": strings.Repeat("\x07", 32)} {
		if err := os.WriteFile(filepath.Join(o.folder, name), []byte(text), 0o600); err != nil {
			o.net.t.Fatal(err)
		}
	}
	o.read()
	go accept(o.control, o.command)
	go accept(o.socks, o.connect)
}

func accept(listener net.Listener, serve func(net.Conn)) {
	for {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		go func() {
			defer conn.Close()
			serve(conn)
		}()
	}
}

// Reloads is how often the program has asked for it.
func (o *Onion) Reloads() int {
	o.mu.Lock()
	defer o.mu.Unlock()
	return o.reloads
}

func (o *Onion) command(conn net.Conn) {
	lines := bufio.NewScanner(conn)
	for lines.Scan() {
		switch lines.Text() {
		case "AUTHENTICATE " + strings.Repeat("07", 32):
		case "SIGNAL RELOAD":
			o.read()
			o.mu.Lock()
			o.reloads++
			o.mu.Unlock()
		case "GETINFO status/bootstrap-phase":
			io.WriteString(conn, "250-status/bootstrap-phase=NOTICE BOOTSTRAP PROGRESS=100 TAG=done SUMMARY=\"Done\"\r\n")
		default:
			o.net.t.Errorf("Tor gets the command %q", lines.Text())
			io.WriteString(conn, "510 Unrecognized command\r\n")
			return
		}
		io.WriteString(conn, "250 OK\r\n")
	}
}

var (
	servicePort = regexp.MustCompile(`(?m)^HiddenServicePort 80 127\.0\.0\.1:([0-9]+)$`)
	authorized  = regexp.MustCompile(`^descriptor:x25519:([A-Z2-7]{52})\n$`)
	clientKey   = regexp.MustCompile(`^([a-z2-7]{56}):descriptor:x25519:([A-Z2-7]{52})\n$`)
	noPadding   = base32.StdEncoding.WithPadding(base32.NoPadding)
)

func (o *Onion) read() {
	t := o.net.t
	config, err := os.ReadFile(filepath.Join(o.folder, "torrc"))
	if err != nil {
		t.Errorf("Tor cannot start: %v", err)
		return
	}
	files := func(folder, suffix string, form *regexp.Regexp) (found [][]string) {
		paths, _ := filepath.Glob(filepath.Join(o.folder, folder, "*"+suffix))
		for _, path := range paths {
			text, err := os.ReadFile(path)
			if err != nil {
				continue // removed at this moment
			}
			if parts := form.FindStringSubmatch(string(text)); parts != nil {
				found = append(found, parts)
			} else {
				t.Errorf("Tor cannot read %s", path)
			}
		}
		return found
	}
	keys := map[string]string{}
	for _, parts := range files("clients", ".auth_private", clientKey) {
		raw, _ := noPadding.DecodeString(parts[2])
		key, err := ecdh.X25519().NewPrivateKey(raw)
		if err != nil {
			t.Error(err)
			continue
		}
		keys[parts[1]+".onion"] = noPadding.EncodeToString(key.PublicKey().Bytes())
	}
	o.mu.Lock()
	o.keys = keys
	o.mu.Unlock()
	port := servicePort.FindSubmatch(config)
	if port == nil {
		return
	}
	allowed := map[string]bool{}
	for _, parts := range files("onion/authorized_clients", ".auth", authorized) {
		allowed[parts[1]] = true
	}
	if len(allowed) == 0 {
		t.Error("this onion service is open to everybody")
	}
	host, err := os.ReadFile(filepath.Join(o.folder, "onion", "hostname"))
	if err != nil {
		t.Error(err)
	}
	o.mu.Lock()
	o.allowed, o.port, o.host = allowed, string(port[1]), strings.TrimSpace(string(host))
	o.mu.Unlock()
	o.net.mu.Lock()
	o.net.services[o.host] = o
	o.net.mu.Unlock()
}

// way returns the address behind a name, or nothing.
func (o *Onion) way(host, port string) string {
	if !strings.HasSuffix(host, ".onion") {
		return net.JoinHostPort(host, port) // a relay on this computer
	}
	o.mu.Lock()
	key := o.keys[host]
	o.mu.Unlock()
	o.net.mu.Lock()
	defer o.net.mu.Unlock()
	service := o.net.services[host]
	if service == nil {
		return ""
	}
	service.mu.Lock()
	defer service.mu.Unlock()
	if !service.allowed[key] {
		o.net.refused++
		return ""
	}
	return "127.0.0.1:" + service.port
}

func (o *Onion) connect(conn net.Conn) {
	head := make([]byte, 2)
	if _, err := io.ReadFull(conn, head); err != nil {
		return
	}
	if _, err := io.CopyN(io.Discard, conn, int64(head[1])); err != nil {
		return
	}
	conn.Write([]byte{5, 0})
	ask := make([]byte, 5)
	if _, err := io.ReadFull(conn, ask); err != nil {
		return
	}
	var host string
	rest := make([]byte, int(ask[4])+2)
	if ask[3] == 1 { // an address of a relay on this computer
		rest = make([]byte, 5)
	}
	if _, err := io.ReadFull(conn, rest); err != nil {
		return
	}
	if ask[3] == 1 {
		host = net.IP{ask[4], rest[0], rest[1], rest[2]}.String()
	} else {
		host = string(rest[:len(rest)-2])
	}
	target := o.way(host, strconv.Itoa(int(binary.BigEndian.Uint16(rest[len(rest)-2:]))))
	if target == "" {
		conn.Write([]byte{5, 4, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	other, err := net.Dial("tcp", target)
	if err != nil {
		conn.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	defer other.Close()
	conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0})
	go func() {
		io.Copy(other, conn)
		other.Close()
	}()
	io.Copy(conn, other)
}
