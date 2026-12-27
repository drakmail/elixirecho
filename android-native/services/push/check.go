package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"maps"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/gateway"
	"echo/push/internal/lists"
	"echo/push/internal/tor"
	"echo/push/internal/watcher"
)

// check finds servers of the list that do not work. It is for the owner of the list, whose folder has
// both roles. They are in the list for servers, so the others accept them, but never in that for
// phones.
//
// Each Gateway gets a request without an envelope. Each Watcher gets what a phone would send, but
// with an envelope of random bytes, and has to bring a code for it to the Gateway of the owner. That
// one is only a door here: it cannot open envelopes, and there is no way from it to Google.
type check struct {
	*folder
	out    io.Writer
	list   *lists.List
	socks  string
	port   int
	relays []string
	limits checkLimits
}

type checkLimits struct {
	tor, own, gateway, round time.Duration
	rounds                   int
}

var usualLimits = checkLimits{
	tor: 30 * time.Second, own: 4 * time.Minute, gateway: 3 * time.Minute, round: 75 * time.Second, rounds: 3,
}

var checkOptions = map[string]option{
	"port": {values: 1, standard: "8761"}, "relay": {values: 1, repeated: true},
	"socks": {values: 1, standard: "socks5://127.0.0.1:9050"}, "lists": {values: 1},
}

func runCheck(ctx context.Context, out io.Writer, a *arguments) error {
	f, err := openFolder(a.plain[0])
	if err != nil {
		return err
	}
	if f.watcher == nil || f.gateway == nil {
		return errors.New("a check needs a folder with both roles")
	}
	c := &check{folder: f, out: out, socks: a.one("socks"), relays: a.all("relay"), limits: usualLimits}
	if len(c.relays) == 0 {
		c.relays = defaultRelays
	}
	if err := checkRelays(c.relays); err != nil {
		return err
	}
	if c.port, err = a.number("port", 1, 65535); err != nil {
		return err
	}
	remote, err := readRemote(a.one("lists"), serversRemote)
	if err != nil {
		return err
	}
	if len(remote.Addresses) == 0 {
		return errors.New("there is no public list of servers yet")
	}
	files, err := tor.Open(f.file(torFolder), tor.Settings{Socks: c.socks, Service: f.gateway.link.Onion, Port: c.port})
	if err != nil {
		return err
	}
	transport, err := listTransport(c.socks)
	if err != nil {
		return err
	}
	follower, err := lists.NewFollower(remote, f.file(listFile), transport, func(*lists.List) {})
	if err != nil {
		return err
	}
	// The list comes through Tor too, and its settings may be new.
	if err := c.reload(ctx, files); err != nil {
		return err
	}
	if err := follower.Check(ctx); err != nil {
		if follower.List() == nil {
			return fmt.Errorf("the list cannot be downloaded: %w", err)
		}
		fmt.Fprintln(out, "The list cannot be updated:", err)
	}
	c.list = follower.List()
	fmt.Fprintf(out, "List of version %d\n", follower.State().Stamp.Version)
	return c.run(ctx, files)
}

// inbox is a Gateway that only remembers which codes have come.
type inbox struct {
	mu     sync.Mutex
	asked  map[string]string // the Watcher by the envelope that it got
	came   map[string]time.Time
	change chan struct{}
}

func (i *inbox) Accept(box string, code *string, from string) error {
	i.mu.Lock()
	defer i.mu.Unlock()
	// Real signals never come here, because phones do not know this Gateway.
	if code == nil || i.asked[box] != from {
		return common.ErrRejected
	}
	if i.came[from].IsZero() {
		i.came[from] = time.Now()
		select {
		case i.change <- struct{}{}:
		default:
		}
	}
	return nil
}

func (i *inbox) answered(id string) bool {
	i.mu.Lock()
	defer i.mu.Unlock()
	return !i.came[id].IsZero()
}

var _ gateway.Acceptor = (*inbox)(nil)

func (c *check) run(ctx context.Context, files *tor.Tor) error {
	own, sending := c.entries("")
	if !slices.Contains(c.list.Watchers, *own) || !slices.Contains(c.list.Gateways, *sending) {
		return errors.New("the servers of this folder are not in the list, so the others would refuse them")
	}
	p, err := c.peers(c.list, true)
	if err != nil {
		return err
	}
	listener, err := listen(c.port)
	if err != nil {
		return err
	}
	in := &inbox{asked: map[string]string{}, came: map[string]time.Time{}, change: make(chan struct{}, 1)}
	door := gateway.NewClosedServer(in)
	if err := errors.Join(door.Set(p.customers), files.Set(p.tor)); err != nil {
		listener.Close()
		return err
	}
	return together(ctx,
		func(ctx context.Context) error { return serve(ctx, door, listener) },
		func(ctx context.Context) error {
			if err := c.reload(ctx, files); err != nil {
				return err
			}
			return c.ask(ctx, p, door, in)
		},
	)
}

func (c *check) reload(ctx context.Context, files *tor.Tor) error {
	for end := time.Now().Add(c.limits.tor); ; {
		err := files.Reload(ctx)
		if err == nil || time.Now().After(end) {
			if err != nil {
				err = fmt.Errorf("%w. Start it with: tor -f %s", err, files.Config())
			}
			return err
		}
		if !pause(ctx, time.Second) {
			return ctx.Err()
		}
	}
}

func pause(ctx context.Context, length time.Duration) bool {
	timer := time.NewTimer(length)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

func (c *check) ask(ctx context.Context, p *peers, door *gateway.Server, in *inbox) error {
	links, err := watcher.NewLinks(c.socks, func(string) {})
	if err != nil {
		return err
	}
	links.Set(p.gateways)
	ownID := c.gateway.keys.Public.ID
	// Without a way to the own Gateway every Watcher would look broken.
	if problem := c.reach(ctx, links, ownID, c.limits.own); problem != "" {
		return fmt.Errorf("the own Gateway %s, so this check cannot tell anything about the others", problem)
	}
	bad := 0
	report := func(role, id, problem string) {
		if problem == "" {
			problem = "works"
		} else {
			bad++
		}
		fmt.Fprintf(c.out, "%s %q (%s) %s\n", role, p.names[id], id[:8], problem)
	}

	var tasks sync.WaitGroup
	found := make([]string, len(c.list.Gateways))
	places := make(chan struct{}, 8)
	for i, g := range c.list.Gateways {
		if g.ID != ownID {
			tasks.Go(func() {
				places <- struct{}{}
				defer func() { <-places }()
				found[i] = c.reach(ctx, links, g.ID, c.limits.gateway)
			})
		}
	}
	silent, asked := c.question(ctx, in)
	tasks.Wait()
	if ctx.Err() != nil {
		return ctx.Err()
	}
	for i, g := range c.list.Gateways {
		if g.ID != ownID {
			report("Gateway", g.ID, found[i])
		}
	}
	heard := door.Heard()
	for _, w := range c.list.Watchers {
		if w.ID == c.watcher.keys.Public.ID {
			continue
		}
		switch {
		case !silent[w.ID]:
			report("Watcher", w.ID, "")
		case !asked:
			fmt.Fprintf(c.out, "Watcher %q (%s) is not checked\n", p.names[w.ID], w.ID[:8])
		case !heard[w.ID].IsZero():
			report("Watcher", w.ID, "reaches Gateways, but does not answer a request. Perhaps it has no relay")
		default:
			report("Watcher", w.ID, "does not answer")
		}
	}
	if bad > 0 {
		fmt.Fprintln(c.out, "A server that has not taken the present list yet looks like one that does not answer.")
	}
	fmt.Fprintln(c.out, "This does not show whether Google takes the signals of a Gateway, whether a Watcher sees "+
		"every message, or whether an operator is honest.")
	if bad > 0 {
		return fmt.Errorf("%d servers do not work", bad)
	}
	if !asked && len(silent) > 0 {
		return errors.New("no relay has taken the requests to the Watchers")
	}
	return nil
}

// reach asks a Gateway until it answers or the time is over. It returns what is wrong.
func (c *check) reach(ctx context.Context, links *watcher.Links, id string, limit time.Duration) string {
	for end := time.Now().Add(limit); ; {
		status, err := links.Ask(ctx, id)
		if err == nil && watcher.Works(status) {
			return ""
		}
		if time.Now().After(end) || !pause(ctx, min(5*time.Second, limit/4)) {
			switch {
			case err != nil:
				return "does not answer"
			case status == http.StatusUnauthorized:
				return "does not know the Watcher of this check"
			}
			return fmt.Sprintf("answers HTTP %d", status)
		}
	}
}

// question asks all Watchers, and those that do not answer again. It returns the silent ones, and
// whether any relay has taken the requests. Without that the silence means nothing.
func (c *check) question(ctx context.Context, in *inbox) (silent map[string]bool, asked bool) {
	silent = map[string]bool{}
	waiting := map[string]common.Public{}
	for _, w := range c.list.Watchers {
		if w.ID != c.watcher.keys.Public.ID {
			silent[w.ID], waiting[w.ID] = true, w.Public
		}
	}
	transport, err := tor.Transport(c.socks)
	if err != nil {
		return silent, false
	}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport}
	refused := map[string]string{}
	for round := 0; round < c.limits.rounds && len(waiting) > 0 && ctx.Err() == nil; round++ {
		var questions []*watcher.Question
		for _, id := range slices.Sorted(maps.Keys(waiting)) {
			q, err := watcher.NewQuestion(waiting[id], c.gateway.keys.Public.ID)
			if err != nil {
				continue
			}
			in.mu.Lock()
			in.asked[q.Box] = id
			in.mu.Unlock()
			questions = append(questions, q)
		}
		var tasks sync.WaitGroup
		var mu sync.Mutex
		for _, relay := range c.relays {
			tasks.Go(func() {
				_, err := watcher.Publish(ctx, client, relay, questions)
				mu.Lock()
				defer mu.Unlock()
				delete(refused, relay)
				if err != nil {
					refused[relay] = err.Error()
				} else {
					asked = true
				}
			})
		}
		end := time.NewTimer(c.limits.round)
		for over := false; !over && len(waiting) > 0; {
			select {
			case <-ctx.Done():
				over = true
			case <-end.C:
				over = true
			case <-in.change:
			}
			for id := range waiting {
				if in.answered(id) {
					delete(waiting, id)
					delete(silent, id)
				}
			}
		}
		end.Stop()
		tasks.Wait()
	}
	if len(refused) > 0 {
		var lines []string
		for _, relay := range slices.Sorted(maps.Keys(refused)) {
			lines = append(lines, relay+": "+refused[relay])
		}
		fmt.Fprintf(c.out, "%d of %d relays did not take the requests: %s\n", len(refused), len(c.relays), strings.Join(lines, ", "))
	}
	return silent, asked
}
