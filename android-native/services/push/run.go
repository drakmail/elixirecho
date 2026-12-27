package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"maps"
	"net"
	"net/http"
	"os/exec"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"echo/push/internal/lists"
	"echo/push/internal/tor"
	"echo/push/internal/watcher"
)

// server is a folder at work. It follows the public list and changes its peers without a restart.
type server struct {
	*folder
	out      io.Writer
	host     string // of a Gateway without an onion service
	started  time.Time
	watching *watcherRole // nil without this role
	sending  *gatewayRole
	remote   *lists.Remote
	fetch    http.RoundTripper // to the public list
	program  string            // Tor, if this server starts it

	files    *tor.Tor
	follower *lists.Follower
	observer *watcher.Watcher
	links    *watcher.Links
	door     *openGateway
	changed  chan struct{}
	online   chan struct{} // closed as soon as Tor has a connection

	mu         sync.Mutex
	names      map[string]string // of the present peers
	problem    error             // the present peers are not those of the list
	torProblem error             // Tor does not run or has not read its files
	torWay     int               // how far it has come, 100 is all the way
}

var runOptions = map[string]option{
	"contact": {values: 1}, "port": {values: 1, standard: "8761"}, "jitter": {values: 1, standard: "2"},
	"relay": {values: 1, repeated: true}, "socks": {values: 1}, "tor": {values: 1},
	"host": {values: 1}, "gateway": {values: 3, repeated: true}, "watcher": {values: 1, repeated: true},
	"lists": {values: 1}, "role": {values: 1}, "operator": {values: 1},
	// How the operator calls this program, for the advice at the first start.
	"command": {values: 1, standard: "echo-push"},
}

// The system may have its own Tor on the usual port, so ours takes another one.
const (
	usualSocks = "socks5://127.0.0.1:9050"
	ownSocks   = "socks5://127.0.0.1:8762"
)

func readServer(path string, a *arguments, out io.Writer) (*server, error) {
	f, err := openFolder(path)
	if err != nil {
		return nil, err
	}
	s := &server{
		folder: f, out: out, host: a.one("host"), changed: make(chan struct{}, 1), online: make(chan struct{}),
	}
	if s.remote, err = readRemote(a.one("lists"), serversRemote); err != nil {
		return nil, err
	}
	for name, exists := range map[string]bool{"gateway": f.watcher != nil, "relay": f.watcher != nil,
		"watcher": f.gateway != nil, "host": f.gateway != nil} {
		if a.has(name) && !exists {
			return nil, usage("--%s is for a role that this folder does not have", name)
		}
	}
	if !a.has("socks") {
		a.options["socks"] = [][]string{{usualSocks}}
		if a.has("tor") {
			a.options["socks"] = [][]string{{ownSocks}}
		}
	}
	if f.watcher != nil {
		a.options["db"] = [][]string{{f.file(dbFile)}}
		if s.watching, err = readWatcher(f.file(watcherFile), a); err != nil {
			return nil, err
		}
	}
	if f.gateway != nil {
		if !a.has("contact") {
			return nil, usage("--contact is missing. Google wants to know whom to write about a problem")
		}
		if s.host != "" {
			if err := lists.CheckHost(s.host); err != nil {
				return nil, err
			}
		}
		if s.sending, err = readGateway(f.file(gatewayFile), a); err != nil {
			return nil, err
		}
	}
	if s.watching != nil && s.sending != nil {
		if err := checkBoth(s.watching, s.sending); err != nil {
			return nil, err
		}
	}
	settings := tor.Settings{Socks: a.one("socks")}
	if s.sending != nil && s.host == "" {
		if s.sending.port == 0 {
			return nil, usage("--port 0 is only for a Gateway without an onion service")
		}
		settings.Service, settings.Port = f.gateway.link.Onion, s.sending.port
	}
	if a.has("tor") {
		if err := s.startsTor(a.one("tor"), settings.Socks); err != nil {
			return nil, err
		}
	}
	if s.files, err = tor.Open(f.file(torFolder), settings); err != nil {
		return nil, err
	}
	if s.fetch, err = listTransport(settings.Socks); err != nil {
		return nil, err
	}
	return s, nil
}

func (s *server) startsTor(program, socks string) (err error) {
	if s.program, err = exec.LookPath(program); err != nil {
		return fmt.Errorf("Tor is not installed: %w", err)
	}
	address, err := tor.Proxy(socks)
	if err != nil {
		return err
	}
	if ip := net.ParseIP(address.Hostname()); ip == nil || !ip.IsLoopback() {
		return usage("--socks must be a port of this computer, like %s. Everybody who reaches it can use Tor", ownSocks)
	}
	if s.sending != nil && address.Port() == strconv.Itoa(s.sending.port) {
		return usage("--port and --socks need two different ports")
	}
	return nil
}

func (s *server) run(ctx context.Context) error {
	s.started = time.Now()
	s.removeStatus() // from a sudden end
	s.introduce()
	var err error
	if s.follower, err = lists.NewFollower(s.remote, s.file(listFile), s.fetch, s.follow); err != nil {
		return err
	}
	parts := []func(context.Context) error{s.attend}
	if s.program != "" {
		if err := s.files.Vacant(ctx); ctx.Err() != nil {
			return nil
		} else if err != nil {
			return fmt.Errorf("%w. Choose another one with --socks", err)
		}
		parts = append(parts, func(ctx context.Context) error { return s.files.Run(ctx, s.program, warn) })
	}
	if s.watching != nil {
		if s.observer, s.links, err = s.watching.open(); err != nil {
			return err
		}
		defer func() { warnOf(s.observer.Close()) }()
		parts = append(parts, func(ctx context.Context) error {
			return s.observer.Run(ctx, s.watching.relays, s.links.Forward)
		}, s.throughTor(s.links.Watch))
	}
	if s.sending != nil {
		// The port comes first. Until then another program could get what Tor brings.
		if s.door, err = s.sending.open(s.out); err != nil {
			return err
		}
		defer s.door.sender.Close()
		parts = append(parts, func(ctx context.Context) error { return serve(ctx, s.door.door, s.door.listener) })
	}
	if err := s.update(); err != nil {
		return errors.Join(err, s.abandon())
	}
	if len(s.remote.Addresses) == 0 {
		fmt.Fprintln(s.out, "There is no public list of servers yet. Only the given files count")
	}
	parts = append(parts, s.throughTor(s.follower.Run))
	return together(ctx, parts...)
}

// throughTor is a part that asks other servers. Before Tor has a connection it would only fail and
// then wait. If Tor does not get one in a minute, the part has to see for itself.
func (s *server) throughTor(ask func(context.Context)) func(context.Context) error {
	return func(ctx context.Context) error {
		select {
		case <-s.online:
		case <-time.After(time.Minute):
		case <-ctx.Done():
		}
		ask(ctx)
		<-ctx.Done()
		return nil
	}
}

// introduce says who this is. After a loss of the keys the numbers are others.
func (s *server) introduce() {
	var roles []string
	if s.folder.watcher != nil {
		roles = append(roles, "Watcher "+s.folder.watcher.keys.Public.ID[:8])
	}
	if s.folder.gateway != nil {
		roles = append(roles, "Gateway "+s.folder.gateway.keys.Public.ID[:8])
	}
	fmt.Fprintf(s.out, "echo-push %s, %q: %s\n", version, s.operator, strings.Join(roles, ", "))
}

// abandon closes the port if the server cannot start.
func (s *server) abandon() error {
	if s.door == nil {
		return nil
	}
	return s.door.listener.Close()
}

func warnOf(err error) {
	if err != nil {
		warn(err.Error())
	}
}

// follow takes a new list.
func (s *server) follow(list *lists.List) {
	stamp := s.follower.State().Stamp
	fmt.Fprintf(s.out, "New list of servers, version %d: %d Watchers, %d Gateways\n",
		stamp.Version, len(list.Watchers), len(list.Gateways))
	warnOf(s.update())
}

// update changes the peers to those of the last accepted list. Whoever is in both sets does not
// notice it. The list is read under the lock, or an older one could come last.
//
// A list that is wrong by mistake can take away all peers. This server then waits for a better one
// with its subscriptions intact.
func (s *server) update() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	p, err := s.peers(s.follower.List(), false)
	if err == nil {
		err = s.connect(p)
	}
	s.problem = err
	select {
	case s.changed <- struct{}{}:
	default:
	}
	return err
}

func (s *server) connect(p *peers) error {
	var problems []error
	if s.watching != nil {
		p.add(s.watching.manual)
	}
	if s.sending != nil {
		p.add(s.sending.manual)
		// The token closes the door at once, even while Tor does not know about it yet.
		problems = append(problems, s.door.door.Set(p.customers))
	}
	problems = append(problems, s.files.Set(p.tor))
	if s.watching != nil {
		s.links.Set(p.gateways)
		problems = append(problems, s.observer.Connect(slices.Collect(maps.Keys(p.gateways))))
	}
	s.names = p.names
	return errors.Join(problems...)
}

const (
	attendPause = 20 * time.Second
	hastyPause  = 3 * time.Second // until Tor has a connection
)

// attend makes Tor read its files, repeats what has failed and writes the status. A new problem also
// goes to the log, once.
func (s *server) attend(ctx context.Context) error {
	defer s.removeStatus()
	var known []string
	for {
		s.mu.Lock()
		failed := s.problem != nil
		s.mu.Unlock()
		if failed {
			s.update()
		}
		pause := hastyPause
		if s.askTor(ctx) {
			pause = attendPause
		}
		if ctx.Err() != nil {
			return nil
		}
		now := s.status(time.Now().UTC().Truncate(time.Second))
		warnOf(s.writeStatus(now))
		for _, problem := range now.Problems {
			if !slices.Contains(known, problem) {
				warn("Problem: " + problem)
			}
		}
		known = now.Problems
		timer := time.NewTimer(pause)
		select {
		case <-ctx.Done():
			timer.Stop()
			return nil
		case <-timer.C:
		case <-s.changed:
			timer.Stop()
		}
	}
}

// askTor tells whether Tor has a connection.
func (s *server) askTor(ctx context.Context) bool {
	way := 0
	err := s.files.Reload(ctx)
	if err == nil {
		way, err = s.files.Progress(ctx)
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if way == 100 && s.torWay < 100 {
		fmt.Fprintln(s.out, "Tor is connected")
	}
	s.torWay, s.torProblem = way, err
	if way < 100 {
		return false
	}
	select {
	case <-s.online:
	default:
		close(s.online)
	}
	return true
}
