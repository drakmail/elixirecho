package main

import (
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"maps"
	"os"
	"slices"
	"strings"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/lists"
)

// The status is a file in the folder of the server, so nothing has to listen for questions. It has
// numbers and names of other servers, but no chats, phones, tokens or keys.

type status struct {
	Written  time.Time      `json:"written"`
	Started  time.Time      `json:"started"`
	Version  string         `json:"version"`
	Operator string         `json:"operator"`
	Problems []string       `json:"problems"`
	Tor      torStatus      `json:"tor"`
	List     *listStatus    `json:"list,omitzero"`
	Watcher  *watcherStatus `json:"watcher,omitzero"`
	Gateway  *gatewayStatus `json:"gateway,omitzero"`
}

type torStatus struct {
	Runs     bool `json:"runs"`
	Progress int  `json:"progress"` // 100 with a connection to the network
}

type listStatus struct {
	Version  int64     `json:"version"`
	Key      string    `json:"key"`
	Accepted time.Time `json:"accepted,omitzero"`
	Answered time.Time `json:"answered,omitzero"` // the last good download
	Watchers int       `json:"watchers"`
	Gateways int       `json:"gateways"`
}

type watcherStatus struct {
	Relays        []relayStatus `json:"relays"`
	Chats         int           `json:"chats"`
	Subscriptions int           `json:"subscriptions"`
	Waiting       int           `json:"waiting"`
	Unreachable   int           `json:"unreachable"`
	Gateways      []peerStatus  `json:"gateways"`
}

type relayStatus struct {
	URL       string `json:"url"`
	Connected bool   `json:"connected"`
	Refused   int    `json:"refused"`
}

type gatewayStatus struct {
	Phones   int          `json:"phones"`
	Sent     int          `json:"sent"`
	Failed   int          `json:"failed"`
	Watchers []peerStatus `json:"watchers"`
}

type peerStatus struct {
	Name  string    `json:"name"`
	ID    string    `json:"id"`
	Seen  time.Time `json:"seen,omitzero"`
	Works bool      `json:"works"`
	Note  string    `json:"note"`
}

const (
	oldStatus = 3 * time.Minute
	// A Watcher asks at least every hour and a half, even without messages.
	quietPeer = 3 * time.Hour
	// Tor needs this at a start, and nobody has to worry.
	torStart   = 30 * time.Second
	torConnect = 2 * time.Minute
)

func (s *server) peer(id string) peerStatus {
	p := peerStatus{Name: s.names[id], ID: id}
	if common.IsHex(id, 32) {
		p.ID = id[:8]
	}
	return p
}

func byName(peers []peerStatus) []peerStatus {
	slices.SortFunc(peers, func(a, b peerStatus) int { return strings.Compare(a.Name+a.ID, b.Name+b.ID) })
	return peers
}

func (s *server) status(now time.Time) *status {
	r := &status{Written: now, Started: s.started, Version: version, Operator: s.operator}
	s.mu.Lock()
	defer s.mu.Unlock()
	r.Tor = torStatus{s.torProblem == nil, s.torWay}
	note := func(format string, args ...any) { r.Problems = append(r.Problems, fmt.Sprintf(format, args...)) }
	age := now.Sub(s.started)
	if s.torProblem != nil && (s.program == "" || age > torStart) {
		note("%v", s.torProblem)
	} else if s.torProblem == nil && s.torWay < 100 && age > torConnect {
		note("Tor has no connection to its network")
	}
	if s.problem != nil {
		note("the servers of the list are not all in use: %v", s.problem)
	}
	state := s.follower.State()
	if state.Problem != "" && len(s.remote.Addresses) > 0 {
		note("the list cannot be updated: %s", strings.ReplaceAll(state.Problem, "\n", "; "))
	}
	if list := s.follower.List(); list != nil {
		r.List = &listStatus{
			Version: state.Stamp.Version, Key: []string{"primary", "backup"}[min(state.Stamp.Key, 1)],
			Accepted: state.Accepted, Answered: state.Answered,
			Watchers: len(list.Watchers), Gateways: len(list.Gateways),
		}
		s.compare(list, note)
	}
	if s.watching != nil {
		counts := s.observer.Counts()
		w := &watcherStatus{
			Chats: counts.Chats, Subscriptions: counts.Subscriptions, Waiting: counts.Waiting,
			Unreachable: counts.Unreachable,
		}
		for _, url := range s.watching.relays {
			relay := counts.Relays[url]
			w.Relays = append(w.Relays, relayStatus{url, relay.Connected, relay.Refused})
		}
		for id, health := range s.links.Health() {
			p := s.peer(id)
			p.Seen = health.Answered
			switch {
			case health.Refused == 401:
				p.Note = "does not know this Watcher"
			case health.Refused != 0:
				p.Note = fmt.Sprintf("answers HTTP %d", health.Refused)
			case health.Failures > 0:
				p.Note = "does not answer"
			case health.Answered.IsZero():
				p.Note = "not asked yet"
			default:
				p.Works = true
			}
			w.Gateways = append(w.Gateways, p)
		}
		byName(w.Gateways)
		r.Watcher = w
	}
	if s.sending != nil {
		stats := s.door.sender.Stats()
		g := &gatewayStatus{Phones: s.door.sender.Phones(), Sent: stats.Sent, Failed: stats.Failed}
		for id, heard := range s.door.door.Heard() {
			p := s.peer(id)
			p.Seen = heard
			switch {
			case heard.IsZero() && now.Sub(s.started) < quietPeer:
				p.Note = "not heard yet"
			case heard.IsZero() || now.Sub(heard) > quietPeer:
				p.Note = "silent"
			default:
				p.Works = true
			}
			g.Watchers = append(g.Watchers, p)
		}
		byName(g.Watchers)
		r.Gateway = g
	}
	return r
}

// compare looks for this server in the list.
func (s *server) compare(list *lists.List, note func(string, ...any)) {
	own, sending := s.entries(s.host)
	// Perhaps the folder was lost, and new keys were made without the operator noticing it.
	same := func(role string, other common.Public) {
		if common.SameOperator(other.Operator, s.operator) {
			note("the list has a %s of %q with other keys (%s). If the folder of that server is lost, "+
				"put its copy back or write to the owner of the list", role, other.Operator, other.ID[:8])
		}
	}
	if own != nil && !slices.Contains(list.Watchers, *own) {
		note("this Watcher is not in the list, so Gateways refuse it")
		for _, w := range list.Watchers {
			same("Watcher", w.Public)
		}
	}
	if sending != nil {
		at := slices.IndexFunc(list.Gateways, func(g lists.Gateway) bool { return g.ID == sending.ID })
		if at < 0 {
			note("this Gateway is not in the list, so no Watcher knows it")
			for _, g := range list.Gateways {
				same("Gateway", g.Public)
			}
		} else if list.Gateways[at] != *sending {
			note("the list has another address for this Gateway. Send a new request to its owner")
		}
	}
}

func (s *server) writeStatus(now *status) error {
	data, err := json.Marshal(now, jsontext.WithIndent("  "))
	if err != nil {
		return err
	}
	// After a crash nobody needs this file, so the disk does not have to hurry.
	next := s.file(statusFile) + ".new"
	if err := os.WriteFile(next, append(data, '\n'), 0o600); err != nil {
		return err
	}
	return os.Rename(next, s.file(statusFile))
}

func (s *server) removeStatus() { os.Remove(s.file(statusFile)) }

func ago(now, then time.Time) string {
	if then.IsZero() {
		return "never"
	}
	passed := now.Sub(then)
	switch {
	case passed < 2*time.Minute:
		return "just now"
	case passed < 2*time.Hour:
		return fmt.Sprintf("%d minutes ago", int(passed.Minutes()))
	case passed < 48*time.Hour:
		return fmt.Sprintf("%d hours ago", int(passed.Hours()))
	}
	return fmt.Sprintf("%d days ago", int(passed.Hours()/24))
}

// printStatus fails if this server itself does not work. Other servers do not matter for that, or one
// of them could make all others restart.
func printStatus(out io.Writer, path string, now time.Time) error {
	f, err := openFolder(path)
	if err != nil {
		return err
	}
	var r status
	err = common.ReadFile(f.file(statusFile), &r)
	if errors.Is(err, fs.ErrNotExist) {
		return errors.New("the server is not running")
	}
	if err != nil {
		return err
	}
	if now.Sub(r.Written) > oldStatus {
		return fmt.Errorf("the server is not running. Its last sign was %s", ago(now, r.Written))
	}
	fmt.Fprintf(out, "%s, started %s, version %s\n", r.Operator, ago(now, r.Started), r.Version)
	switch {
	case !r.Tor.Runs:
		fmt.Fprintln(out, "Tor: does not run")
	case r.Tor.Progress < 100:
		fmt.Fprintf(out, "Tor: connecting, %d%% done\n", r.Tor.Progress)
	default:
		fmt.Fprintln(out, "Tor: connected")
	}
	if r.List == nil {
		fmt.Fprintln(out, "List: none")
	} else {
		fmt.Fprintf(out, "List: version %d of the %s key, %d Watchers and %d Gateways, checked %s\n",
			r.List.Version, r.List.Key, r.List.Watchers, r.List.Gateways, ago(now, r.List.Answered))
	}
	show := func(title string, peers []peerStatus) {
		works := 0
		for _, p := range peers {
			if p.Works {
				works++
			}
		}
		fmt.Fprintf(out, "  %s: %d of %d work\n", title, works, len(peers))
		for _, p := range peers {
			if !p.Works {
				fmt.Fprintf(out, "    %q (%s) %s, last time %s\n", p.Name, p.ID, p.Note, ago(now, p.Seen))
			}
		}
	}
	if w := r.Watcher; w != nil {
		connected := map[string]string{}
		good := 0
		for _, relay := range w.Relays {
			switch {
			case !relay.Connected:
				connected[relay.URL] = "no connection"
			case relay.Refused > 0:
				connected[relay.URL] = fmt.Sprintf("refuses %d chats", relay.Refused)
			default:
				good++
			}
		}
		fmt.Fprintf(out, "Watcher: %d chats, %d subscriptions, %d signals waiting\n", w.Chats, w.Subscriptions, w.Waiting)
		fmt.Fprintf(out, "  Relays: %d of %d work\n", good, len(w.Relays))
		for _, url := range slices.Sorted(maps.Keys(connected)) {
			fmt.Fprintf(out, "    %s %s\n", url, connected[url])
		}
		show("Gateways", w.Gateways)
		if w.Unreachable > 0 {
			fmt.Fprintf(out, "  %d subscriptions wait for Gateways that are not in use now\n", w.Unreachable)
		}
	}
	if g := r.Gateway; g != nil {
		fmt.Fprintf(out, "Gateway: %d phones lately, %d signals sent, %d failed since the start\n", g.Phones, g.Sent, g.Failed)
		show("Watchers", g.Watchers)
	}
	for _, problem := range r.Problems {
		fmt.Fprintln(out, "Problem:", problem)
	}
	if !r.Tor.Runs {
		return errors.New("the server does not work without Tor")
	}
	return nil
}
