package testkit

import (
	"context"
	"net"
	"sync"
	"time"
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
	case p.connections <- &socket{Conn: server}:
		return &socket{Conn: client}, nil
	case <-p.closed:
		return nil, net.ErrClosed
	}
}

// socket is an end of a pipe that takes data before the other end reads it, as a real socket does.
// Without that the ends of a WebSocket can wait for each other for good: one writes a request while
// the other one writes the answer to a ping.
type socket struct {
	net.Conn
	mu      sync.Mutex
	waiting []byte
	writing bool // flush is running
	closed  bool
}

func (s *socket) Write(data []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return 0, net.ErrClosed
	}
	s.waiting = append(s.waiting, data...)
	if !s.writing {
		s.writing = true
		go s.flush()
	}
	return len(data), nil
}

func (s *socket) flush() {
	s.mu.Lock()
	defer s.mu.Unlock()
	var err error
	for err == nil && len(s.waiting) > 0 {
		data := s.waiting
		s.waiting = nil
		s.mu.Unlock()
		_, err = s.Conn.Write(data)
		s.mu.Lock()
	}
	s.writing = false
	if s.closed {
		s.Conn.Close()
	}
	s.closed = s.closed || err != nil
}

// Close lets the other end read the rest for a while.
func (s *socket) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.closed = true
	if !s.writing {
		return s.Conn.Close()
	}
	now := time.Now()
	s.Conn.SetReadDeadline(now)
	return s.Conn.SetWriteDeadline(now.Add(time.Second))
}
