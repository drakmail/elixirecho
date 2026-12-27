package testkit

import (
	"encoding/binary"
	"io"
	"net"
	"slices"
	"strconv"
	"sync"
	"testing"
)

// Tor is a SOCKS proxy that leads every name to one server and remembers the names.
type Tor struct {
	mu    sync.Mutex
	names []string
}

func (p *Tor) serve(conn net.Conn, target string) error {
	defer conn.Close()
	head := make([]byte, 2)
	if _, err := io.ReadFull(conn, head); err != nil {
		return err
	}
	if _, err := io.CopyN(io.Discard, conn, int64(head[1])); err != nil {
		return err
	}
	conn.Write([]byte{5, 0})
	ask := make([]byte, 5)
	if _, err := io.ReadFull(conn, ask); err != nil {
		return err
	}
	name := "an address and not a name"
	rest := make([]byte, int(ask[4])+2)
	if ask[3] == 3 {
		if _, err := io.ReadFull(conn, rest); err != nil {
			return err
		}
		port := binary.BigEndian.Uint16(rest[len(rest)-2:])
		name = net.JoinHostPort(string(rest[:len(rest)-2]), strconv.Itoa(int(port)))
	}
	p.mu.Lock()
	p.names = append(p.names, name)
	p.mu.Unlock()
	other, err := net.Dial("tcp", target)
	if err != nil {
		return err
	}
	defer other.Close()
	conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0})
	go io.Copy(other, conn)
	_, err = io.Copy(conn, other)
	return err
}

// NewTor starts a proxy and returns its address.
func NewTor(t testing.TB, target string) (*Tor, string) {
	t.Helper()
	p := &Tor{}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go p.serve(conn, target)
		}
	}()
	return p, "socks5://" + listener.Addr().String()
}

// Names are the hosts that somebody wanted to reach.
func (p *Tor) Names() []string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return slices.Clone(p.names)
}
