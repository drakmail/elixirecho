package gateway

import (
	"context"
	"errors"
	"io"
	"log"
	"mime"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/limits"
)

const (
	maxBody = 8192

	// A Watcher opens at most 20 connections. Strangers have their own places, and the oldest of
	// them makes room for a new one.
	maxOwn       = 64
	maxStrangers = 256
)

// customer is a Watcher that may use this Gateway.
type customer struct {
	name          string
	heard         time.Time // the last request
	calls         *limits.Bucket
	confirmations *limits.Bucket
	connections   map[*connection]struct{}
}

// connection belongs to a stranger until a request has the token of a Watcher.
type connection struct {
	net.Conn
	order uint64
	owner *customer
	gone  bool
	once  sync.Once
	left  func(*connection)
}

func (c *connection) Close() error {
	c.once.Do(func() { c.left(c) })
	return c.Conn.Close()
}

// Acceptor takes the envelopes. The name says which Watcher has sent them. It returns *limits.Busy to
// make the Watcher wait, and another error if the request is wrong.
type Acceptor interface {
	Accept(box string, code *string, watcher string) error
}

// Server accepts envelopes over HTTP on this computer. Only Tor or a proxy talks to it.
type Server struct {
	gateway Acceptor
	http    *http.Server
	start   time.Time

	mu        sync.Mutex
	customers map[string]*customer // by the hash of the token
	strangers map[*connection]struct{}
	order     uint64
}

type connectionKey struct{}

// NewServer needs the hash of an access token for each Watcher and a name chosen by the operator.
func NewServer(g Acceptor, watchers map[string]string) (*Server, error) {
	if len(watchers) == 0 {
		return nil, errors.New("the Gateway needs at least one Watcher")
	}
	s := NewClosedServer(g)
	return s, s.Set(watchers)
}

// NewClosedServer refuses everybody until Set gives it Watchers.
func NewClosedServer(g Acceptor) *Server {
	s := &Server{
		gateway: g, start: time.Now(),
		customers: map[string]*customer{}, strangers: map[*connection]struct{}{},
	}
	s.http = &http.Server{
		Handler:           s,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      30 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    8192,
		// Its messages could have parts of a request.
		ErrorLog: log.New(io.Discard, "", 0),
		ConnContext: func(ctx context.Context, c net.Conn) context.Context {
			return context.WithValue(ctx, connectionKey{}, c)
		},
	}
	return s
}

// Set replaces the Watchers, also while the Server runs. Those that stay keep their connections and
// their limits. The others lose both at once.
func (s *Server) Set(watchers map[string]string) error {
	names := map[string]bool{}
	for token, name := range watchers {
		if !common.IsHex(token, 64) || names[name] {
			return errors.New("the access of a Watcher is damaged or used twice")
		}
		names[name] = true
	}
	var ended []*connection
	s.mu.Lock()
	for token, who := range s.customers {
		if name, stays := watchers[token]; stays && name == who.name {
			continue
		}
		delete(s.customers, token)
		for c := range who.connections {
			ended = append(ended, c)
		}
	}
	for token, name := range watchers {
		if s.customers[token] == nil {
			s.customers[token] = &customer{
				name:          name,
				calls:         limits.NewBucket(500, time.Second/40),
				confirmations: limits.NewBucket(300, 80*time.Millisecond),
				connections:   map[*connection]struct{}{},
			}
		}
	}
	s.mu.Unlock()
	for _, c := range ended {
		c.Close()
	}
	return nil
}

// Heard tells when each Watcher has sent its last request, and the zero time for a silent one.
func (s *Server) Heard() map[string]time.Time {
	s.mu.Lock()
	defer s.mu.Unlock()
	result := map[string]time.Time{}
	for _, who := range s.customers {
		result[who.name] = who.heard
	}
	return result
}

// Serve answers until Shutdown.
func (s *Server) Serve(listener net.Listener) error {
	err := s.http.Serve(&guard{listener, s})
	if errors.Is(err, http.ErrServerClosed) {
		return nil
	}
	return err
}

// Shutdown lets the current requests finish.
func (s *Server) Shutdown(ctx context.Context) error {
	return errors.Join(s.http.Shutdown(ctx), s.http.Close())
}

// guard bounds the number of connections.
type guard struct {
	net.Listener
	server *Server
}

func (g *guard) Accept() (net.Conn, error) {
	conn, err := g.Listener.Accept()
	if err != nil {
		return nil, err
	}
	return g.server.meet(conn), nil
}

func (s *Server) meet(conn net.Conn) *connection {
	c := &connection{Conn: conn, left: s.leave}
	var oldest *connection
	s.mu.Lock()
	s.order++
	c.order = s.order
	if len(s.strangers) >= maxStrangers {
		for other := range s.strangers {
			if oldest == nil || other.order < oldest.order {
				oldest = other
			}
		}
		delete(s.strangers, oldest)
	}
	s.strangers[c] = struct{}{}
	s.mu.Unlock()
	if oldest != nil {
		oldest.Close()
	}
	return c
}

func (s *Server) leave(c *connection) {
	s.mu.Lock()
	defer s.mu.Unlock()
	c.gone = true
	delete(s.strangers, c)
	if c.owner != nil {
		delete(c.owner.connections, c)
	}
}

// identify finds the Watcher of a request. Strangers are rejected before their request is read.
func (s *Server) identify(r *http.Request) (*customer, bool) {
	scheme, token, _ := strings.Cut(r.Header.Get("Authorization"), " ")
	if scheme != "Bearer" {
		return nil, false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	who := s.customers[common.Digest([]byte(token))]
	if who == nil {
		return nil, false
	}
	who.heard = time.Now()
	c, _ := r.Context().Value(connectionKey{}).(*connection)
	if c != nil && !c.gone && c.owner != who {
		if len(who.connections) >= maxOwn {
			return who, false
		}
		delete(s.strangers, c)
		if c.owner != nil {
			delete(c.owner.connections, c)
		}
		c.owner = who
		who.connections[c] = struct{}{}
	}
	return who, true
}

func (s *Server) take(bucket *limits.Bucket) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return bucket.Take(time.Since(s.start))
}

func (s *Server) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	reply := func(status int) {
		w.Header().Set("Content-Length", "0")
		w.WriteHeader(status)
	}
	busy := func(after time.Duration) {
		w.Header().Set("Retry-After", strconv.Itoa(int(after/time.Second)))
		reply(http.StatusTooManyRequests)
	}
	if r.URL.Path != "/v2/push" {
		reply(http.StatusNotFound)
		return
	}
	if r.Method != http.MethodPost {
		w.Header().Set("Allow", http.MethodPost)
		reply(http.StatusMethodNotAllowed)
		return
	}
	who, welcome := s.identify(r)
	switch {
	case who == nil:
		w.Header().Set("Connection", "close")
		reply(http.StatusUnauthorized)
		return
	case !welcome:
		w.Header().Set("Connection", "close")
		busy(5 * time.Second)
		return
	case !s.take(who.calls):
		busy(5 * time.Second)
		return
	}
	if kind, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type")); kind != "application/json" {
		reply(http.StatusBadRequest)
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
	if err != nil {
		var large *http.MaxBytesError
		if errors.As(err, &large) {
			reply(http.StatusRequestEntityTooLarge)
		} else {
			reply(http.StatusBadRequest)
		}
		return
	}
	fields, err := common.Object(body)
	if err != nil {
		reply(http.StatusBadRequest)
		return
	}
	value, confirms := fields["code"]
	if confirms && !s.take(who.confirmations) {
		busy(30 * time.Second)
		return
	}
	var code *string
	names := 1
	if confirms {
		names = 2
		text, err := common.Text(value)
		if err != nil {
			reply(http.StatusBadRequest)
			return
		}
		code = &text
	}
	box, err := common.Text(fields["box"])
	if err != nil || len(fields) != names {
		reply(http.StatusBadRequest)
		return
	}
	var limit *limits.Busy
	switch err := s.gateway.Accept(box, code, who.name); {
	case errors.As(err, &limit):
		busy(limit.After)
	case err != nil:
		reply(http.StatusBadRequest)
	default:
		reply(http.StatusAccepted)
	}
}
