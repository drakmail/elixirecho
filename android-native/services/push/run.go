package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"maps"
	"net/http"
	"slices"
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

	files    *tor.Tor
	follower *lists.Follower
	observer *watcher.Watcher
	links    *watcher.Links
	door     *openGateway
	changed  chan struct{}

	mu      sync.Mutex
	names   map[string]string // of the present peers
	problem error             // the present peers are not those of the list
	torSays string            // why Tor has not read its files
}

var runOptions = map[string]option{
	"contact": {values: 1}, "port": {values: 1, standard: "8761"}, "jitter": {values: 1, standard: "2"},
	"relay": {values: 1, repeated: true}, "socks": {values: 1, standard: "socks5://127.0.0.1:9050"},
	"host": {values: 1}, "gateway": {values: 3, repeated: true}, "watcher": {values: 1, repeated: true},
	"lists": {values: 1},
}

func readServer(path string, a *arguments, out io.Writer) (*server, error) {
	f, err := openFolder(path)
	if err != nil {
		return nil, err
	}
	s := &server{folder: f, out: out, host: a.one("host"), changed: make(chan struct{}, 1)}
	if s.remote, err = readRemote(a.one("lists"), serversRemote); err != nil {
		return nil, err
	}
	for name, exists := range map[string]bool{"gateway": f.watcher != nil, "relay": f.watcher != nil,
		"watcher": f.gateway != nil, "contact": f.gateway != nil, "host": f.gateway != nil} {
		if a.has(name) && !exists {
			return nil, usage("--%s is for a role that this folder does not have", name)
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
	if s.files, err = tor.Open(f.file(torFolder), settings); err != nil {
		return nil, err
	}
	if s.fetch, err = listTransport(settings.Socks); err != nil {
		return nil, err
	}
	return s, nil
}

func (s *server) run(ctx context.Context) error {
	s.started = time.Now()
	var err error
	if s.follower, err = lists.NewFollower(s.remote, s.file(listFile), s.fetch, s.follow); err != nil {
		return err
	}
	parts := []func(context.Context) error{s.attend}
	if s.watching != nil {
		if s.observer, s.links, err = s.watching.open(); err != nil {
			return err
		}
		defer func() { warnOf(s.observer.Close()) }()
		parts = append(parts, func(ctx context.Context) error {
			return s.observer.Run(ctx, s.watching.relays, s.links.Forward)
		}, func(ctx context.Context) error {
			s.links.Watch(ctx)
			return nil
		})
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
	parts = append(parts, func(ctx context.Context) error {
		s.follower.Run(ctx)
		<-ctx.Done()
		return nil
	})
	return together(ctx, parts...)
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

const attendPause = 20 * time.Second

// attend makes Tor read its files, repeats what has failed and writes the status.
func (s *server) attend(ctx context.Context) error {
	defer s.removeStatus()
	for {
		s.mu.Lock()
		failed := s.problem != nil
		s.mu.Unlock()
		if failed {
			s.update()
		}
		s.reload(ctx)
		warnOf(s.writeStatus())
		timer := time.NewTimer(attendPause)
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

func (s *server) reload(ctx context.Context) {
	says := ""
	if err := s.files.Reload(ctx); err != nil {
		says = err.Error()
	}
	s.mu.Lock()
	news := says != s.torSays && ctx.Err() == nil
	s.torSays = says
	s.mu.Unlock()
	if news && says != "" {
		warn(says + ". Trying again")
	}
}
