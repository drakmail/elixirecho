package testkit

import (
	"context"
	"net"
	"sync"
)

// Pipes is a network inside a test, so that the time of a server can be simulated too.
type Pipes struct {
	connections chan net.Conn
	closed      chan struct{}
	once        sync.Once
}

func NewPipes() *Pipes {
	return &Pipes{connections: make(chan net.Conn), closed: make(chan struct{})}
}

func (p *Pipes) Accept() (net.Conn, error) {
	select {
	case c := <-p.connections:
		return c, nil
	case <-p.closed:
		return nil, net.ErrClosed
	}
}

func (p *Pipes) Close() error { p.once.Do(func() { close(p.closed) }); return nil }

func (p *Pipes) Addr() net.Addr { return &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 1} }

func (p *Pipes) Dial(context.Context, string, string) (net.Conn, error) {
	client, server := net.Pipe()
	select {
	case p.connections <- server:
		return client, nil
	case <-p.closed:
		return nil, net.ErrClosed
	}
}
