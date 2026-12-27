package owner

import (
	"bytes"
	"crypto/ed25519"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"os"
	"slices"
	"strings"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/lists"
)

// How long the owner has to wait between the two lists.
const (
	// KnownAfter gives every server the time to fetch the list with a new one, see lists.Follower.
	// Only then may phones choose it.
	KnownAfter = 24 * time.Hour
	// ForgottenAfter is the life of a subscription and two days in which phones fetch their list. No
	// phone needs a server after that.
	ForgottenAfter = common.Lease*time.Second + 48*time.Hour
)

// State is the place of a server on its way through the two lists. The way is always the same:
// first the servers know it, then the phones, then the phones leave it, then the servers forget it.
type State string

const (
	Joining  State = "joining"  // in the list for servers
	Active   State = "active"   // in both
	Leaving  State = "leaving"  // in the list for servers
	Expelled State = "expelled" // in neither from now on
)

// Server is one entry of the source.
type Server struct {
	State   State          `json:"state"`
	Watcher *lists.Watcher `json:"watcher,omitzero"`
	Gateway *lists.Gateway `json:"gateway,omitzero"`
	// Check marks the servers of the owner that only test the others. Phones never hear of them.
	Check    bool      `json:"check,omitzero"`
	Contact  string    `json:"contact"`
	Proof    string    `json:"proof"`
	Asked    time.Time `json:"asked"` // when the last request was made
	Replaces string    `json:"replaces,omitzero"`
	Known    time.Time `json:"known,omitzero"` // the list for servers with it was seen in public
	Left     time.Time `json:"left,omitzero"`  // the list for phones without it was seen in public
}

func (s *Server) public() (common.Public, string) {
	r := lists.Request{Watcher: s.Watcher, Gateway: s.Gateway}
	return r.Server()
}

func (s *Server) entry() any {
	if s.Watcher != nil {
		return s.Watcher
	}
	return s.Gateway
}

func (s *Server) ID() string       { p, _ := s.public(); return p.ID }
func (s *Server) Operator() string { p, _ := s.public(); return p.Operator }
func (s *Server) Role() string     { _, role := s.public(); return role }

// String is the name of a server in messages.
func (s *Server) String() string {
	return fmt.Sprintf("%s %q (%s)", s.Role(), s.Operator(), s.ID()[:8])
}

// Record is a list that was signed. The numbers of versions must never repeat.
type Record struct {
	List      string    `json:"list"`
	Key       string    `json:"key"`
	Version   int64     `json:"version"`
	Digest    string    `json:"digest"`  // of the file
	Content   string    `json:"content"` // digest of what is in it
	Signed    time.Time `json:"signed"`
	Published time.Time `json:"published,omitzero"` // seen at all addresses
}

// Source is the plain file from which both lists are built. It has contacts, so it is not public.
type Source struct {
	Format  string    `json:"format"`
	Servers []*Server `json:"servers"`
	Records []*Record `json:"records"`
}

const sourceFormat = "echo-push-source 1"

// Load reads the file. If there is none yet, it returns an empty source.
func Load(path string) (*Source, error) {
	data, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return &Source{Format: sourceFormat}, nil
	}
	if err != nil {
		return nil, err
	}
	s := &Source{}
	if err := json.Unmarshal(data, s, json.RejectUnknownMembers(true)); err != nil {
		return nil, fmt.Errorf("%s has a mistake: %w", path, err)
	}
	if s.Format != sourceFormat {
		return nil, fmt.Errorf("%s is not a source of the lists", path)
	}
	for _, server := range s.Servers {
		if server == nil || (server.Watcher == nil) == (server.Gateway == nil) {
			return nil, fmt.Errorf("%s has an entry that is not one server", path)
		}
		if !slices.Contains([]State{Joining, Active, Leaving, Expelled}, server.State) {
			return nil, fmt.Errorf("the state %q is not known", server.State)
		}
	}
	for _, r := range s.Records {
		if r == nil || r.List != lists.Phones.Name && r.List != lists.Servers.Name || r.Version < 1 {
			return nil, fmt.Errorf("%s has a damaged record of a signed list", path)
		}
	}
	return s, s.list(func(*Server) bool { return true }).Check()
}

// Save replaces the file as a whole.
func (s *Source) Save(path string) error {
	data, err := json.Marshal(s, jsontext.WithIndent("  "))
	if err != nil {
		return err
	}
	return common.Replace(path, append(data, '\n'), 0o600)
}

func (s *Source) list(chosen func(*Server) bool) *lists.List {
	l := &lists.List{}
	for _, server := range s.Servers {
		switch {
		case !chosen(server):
		case server.Watcher != nil:
			l.Watchers = append(l.Watchers, *server.Watcher)
		default:
			l.Gateways = append(l.Gateways, *server.Gateway)
		}
	}
	return l
}

func (s *Source) find(id string) *Server {
	for _, server := range s.Servers {
		if server.ID() == id {
			return server
		}
	}
	return nil
}

// Find takes an id or the beginning of one.
func (s *Source) Find(id string) (*Server, error) {
	var found *Server
	for _, server := range s.Servers {
		if len(id) >= 6 && strings.HasPrefix(server.ID(), id) {
			if found != nil {
				return nil, fmt.Errorf("%s fits more than one server", id)
			}
			found = server
		}
	}
	if found == nil {
		return nil, fmt.Errorf("there is no server %q. Take at least 6 characters of its id", id)
	}
	return found, nil
}

// Answers are what the owner has decided about a request.
type Answers struct {
	Check        bool // only for checks, see Server
	SameOperator bool // the name belongs to the same person
}

// Add carries out the requests of one message, all or none of them. The notes are worth a look.
func (s *Source) Add(requests []*lists.Received, answers Answers, now time.Time) (notes []string, err error) {
	var together []*Server // new servers in this message
	for _, r := range requests {
		public, role := r.Server()
		old := s.find(public.ID)
		if r.Made.After(now.Add(time.Hour)) {
			return nil, errors.New("the request comes from the future, so one of the clocks is wrong")
		}
		if r.Action == lists.Leave {
			if old == nil {
				return nil, fmt.Errorf("the %s %q is not in the source", role, public.Operator)
			}
			if !r.ComesFrom(old.Proof) {
				return nil, fmt.Errorf("the request to remove %s comes from somebody else", old)
			}
			if !r.Made.After(old.Asked) {
				return nil, fmt.Errorf("the request about %s is older than the last one", old)
			}
			old.Asked = r.Made
			notes = append(notes, s.Remove(old, false)...)
			continue
		}
		if old != nil {
			if !r.ComesFrom(old.Proof) || role != old.Role() {
				return nil, fmt.Errorf("%s is already there", old)
			}
			if !r.Made.After(old.Asked) {
				return nil, fmt.Errorf("the request about %s is not newer than the last one", old)
			}
			more, err := s.update(old, r)
			if err != nil {
				return nil, err
			}
			notes = append(notes, more...)
			continue
		}
		server := &Server{
			State: Joining, Watcher: r.Watcher, Gateway: r.Gateway, Check: answers.Check,
			Contact: r.Contact, Proof: r.Proof, Asked: r.Made, Replaces: r.Replaces,
		}
		owner := answers.SameOperator
		if r.Replaces != "" {
			replaced := s.find(r.Replaces)
			switch {
			case replaced == nil:
				return nil, fmt.Errorf("%s replaces a server that is not in the source", server)
			case !r.ComesFrom(replaced.Proof) || replaced.Role() != role:
				return nil, fmt.Errorf("%s has no right to replace %s", server, replaced)
			case !r.Made.After(replaced.Asked):
				return nil, fmt.Errorf("the request about %s is older than the last one", replaced)
			}
			owner = owner || common.SameOperator(replaced.Operator(), public.Operator)
			server.Check = server.Check || replaced.Check
			notes = append(notes, fmt.Sprintf("%s takes the place of %s as soon as phones may choose it", server, replaced))
		}
		// Two people under one name would never get paired with each other, and one of them could
		// speak for the other.
		for _, other := range s.Servers {
			if common.SameOperator(other.Operator(), public.Operator) && !owner && !slices.Contains(together, other) {
				return nil, fmt.Errorf("the name %q already belongs to %s, contact %q. "+
					"If this is the same person, repeat the command with --same-operator. "+
					"Otherwise ask for another name", public.Operator, other, other.Contact)
			}
			if r.Contact != "" && other.Contact == r.Contact && !common.SameOperator(other.Operator(), public.Operator) {
				notes = append(notes, fmt.Sprintf("the contact of %s also belongs to %s. "+
					"One person with a Watcher and a Gateway under two names can link chats to phones", server, other))
			}
		}
		s.Servers = append(s.Servers, server)
		together = append(together, server)
		notes = append(notes, fmt.Sprintf("new: %s, contact %q", server, r.Contact))
	}
	return notes, s.list(func(*Server) bool { return true }).Check()
}

// update takes another host or contact of the same server. A new host has to go through the list for
// servers, but phones do not know it, so nothing else changes.
func (s *Source) update(old *Server, r *lists.Received) (notes []string, err error) {
	public, _ := r.Server()
	if !common.SameOperator(public.Operator, old.Operator()) || public.Operator != old.Operator() {
		return nil, fmt.Errorf("%s wants another name. That needs new keys", old)
	}
	moved := old.Gateway != nil && old.Gateway.Host != r.Gateway.Host
	old.Watcher, old.Gateway, old.Contact, old.Asked = r.Watcher, r.Gateway, r.Contact, r.Made
	if old.State == Leaving && old.Left.IsZero() {
		old.State = Active // the published list for phones still has it
	} else if old.State == Leaving {
		old.State = Joining
	}
	if moved && old.State == Joining {
		old.Known = time.Time{} // the other servers have to learn the new address first
	}
	return []string{fmt.Sprintf("changed: %s, contact %q", old, r.Contact)}, nil
}

// Remove starts the way out. With now a server leaves both lists at once, because it does harm.
func (s *Source) Remove(server *Server, now bool) []string {
	if neverForPhones := server.Check || server.State == Joining && server.Left.IsZero(); now || neverForPhones {
		server.State = Expelled
		return []string{fmt.Sprintf("%s leaves with the next signature", server)}
	}
	if server.State != Leaving {
		server.State, server.Left = Leaving, time.Time{}
	}
	return []string{fmt.Sprintf("%s leaves the list for phones first, and that for servers %d days later",
		server, ForgottenAfter/(24*time.Hour))}
}

// Options change what Build would refuse.
type Options struct {
	Hurry    bool             // do not wait until all servers know a new one
	Empty    bool             // no servers are left
	Versions map[string]int64 // of a list, if the source does not know the last one
}

// Signed is a new file.
type Signed struct {
	Kind    *lists.Kind
	File    []byte
	Version int64
	Servers []string
}

// Name is a good one for the file.
func (s *Signed) Name() string { return fmt.Sprintf("%s-%d.signed", s.Kind.Name, s.Version) }

func (s *Source) last(kind *lists.Kind, key string) *Record {
	var found *Record
	for _, r := range s.Records {
		if r.List == kind.Name && r.Key == key && (found == nil || r.Version > found.Version) {
			found = r
		}
	}
	return found
}

// Plan is what a signature at this moment would do. The two sets have the servers of both lists.
type Plan struct {
	Phones  *common.Catalog // nil if there cannot be a list yet
	Servers *lists.List
	Notes   []string
	phones  map[*Server]bool
	servers map[*Server]bool
}

// Plan decides which server gets into which list.
func (s *Source) Plan(o Options, now time.Time) *Plan {
	p := &Plan{phones: map[*Server]bool{}, servers: map[*Server]bool{}}
	note := func(format string, args ...any) { p.Notes = append(p.Notes, fmt.Sprintf(format, args...)) }
	for _, server := range s.Servers {
		switch server.State {
		case Expelled:
			continue
		case Leaving:
			if !server.Left.IsZero() && now.Sub(server.Left) >= ForgottenAfter {
				note("%s is not needed by any phone and leaves the list for servers", server)
				continue
			}
			if server.Left.IsZero() {
				note("%s stays in the list for servers until phones have had %d days without it", server,
					ForgottenAfter/(24*time.Hour))
			}
		case Active:
			p.phones[server] = true
		case Joining:
			switch {
			case server.Check:
			case o.Hurry || !server.Known.IsZero() && now.Sub(server.Known) >= KnownAfter:
				p.phones[server] = true
			case server.Known.IsZero():
				note("%s is not in a published list for servers yet, so phones do not get it", server)
			default:
				note("%s can be given to phones after %s", server,
					server.Known.Add(KnownAfter).Local().Format("2006-01-02 15:04"))
			}
		}
		p.servers[server] = true
	}
	for _, server := range s.Servers {
		if old := s.find(server.Replaces); server.Replaces != "" && old != nil && p.phones[server] {
			delete(p.phones, old)
		}
	}
	p.Servers = s.list(func(server *Server) bool { return p.servers[server] })
	phones := s.list(func(server *Server) bool { return p.phones[server] })
	catalog := &common.Catalog{}
	for _, w := range phones.Watchers {
		catalog.Watchers = append(catalog.Watchers, w.Public)
	}
	for _, g := range phones.Gateways {
		catalog.Gateways = append(catalog.Gateways, g.Public)
	}
	if err := catalog.Check(); err == nil {
		p.Phones = catalog
	} else {
		if len(p.phones) > 0 {
			note("there can be no list for phones: %v", err)
		}
		clear(p.phones)
	}
	return p
}

// Sign builds both lists and signs those that have changed since the last time with this key. The
// source changes too and has to be saved after the files.
func (s *Source) Sign(key ed25519.PrivateKey, trusted []string, o Options, now time.Time) ([]*Signed, []string, error) {
	public := PublicKey(key)
	if err := s.checkKey(public, trusted); err != nil {
		return nil, nil, err
	}
	plan := s.Plan(o, now)
	noServers := len(plan.Servers.Watchers)+len(plan.Servers.Gateways) == 0
	phones := plan.Phones
	if phones == nil {
		// Phones that know servers must not lose all of them by a mistake.
		phones = &common.Catalog{}
		known := slices.ContainsFunc(s.Records, func(r *Record) bool { return r.List == lists.Phones.Name })
		if (known || noServers) && !o.Empty {
			return nil, plan.Notes, errors.New("no pair of servers would be left for phones. " +
				"If this is right, repeat the command with --empty")
		}
		if !known && !o.Empty {
			phones = nil
		}
	} else if o.Empty {
		return nil, plan.Notes, errors.New("--empty is wrong, there are servers for phones")
	}
	var results []*Signed
	add := func(kind *lists.Kind, content any, names []string) error {
		payload, err := json.Marshal(content)
		if err != nil {
			return err
		}
		last := s.last(kind, public)
		if last != nil && last.Content == common.Digest(payload) {
			return nil
		}
		version, given := o.Versions[kind.Name]
		switch {
		case !given && last == nil:
			return fmt.Errorf("this source does not know a list for %s with this key. If there was none, add "+
				"--%s-version 1. Otherwise take a number above the last one", kind.Name, kind.Name)
		case !given:
			version = last.Version + 1
		case last != nil && version <= last.Version:
			return fmt.Errorf("version %d for %s is not above %d, so nobody would accept the list",
				version, kind.Name, last.Version)
		}
		file, err := kind.Sign(key, version, payload)
		if err != nil {
			return err
		}
		if kind == lists.Phones {
			_, _, err = lists.OpenPhones(file, []string{public})
		} else {
			_, _, err = lists.OpenServers(file, []string{public})
		}
		if err != nil {
			return err
		}
		s.Records = append(s.Records, &Record{
			List: kind.Name, Key: public, Version: version, Digest: common.Digest(file),
			Content: common.Digest(payload), Signed: now.UTC().Truncate(time.Second),
		})
		results = append(results, &Signed{kind, file, version, names})
		return nil
	}
	names := func(chosen map[*Server]bool) (all []string) {
		for _, server := range s.Servers {
			if chosen[server] {
				all = append(all, server.String())
			}
		}
		return all
	}
	// The order in which they have to be published.
	if err := add(lists.Servers, plan.Servers, names(plan.servers)); err != nil {
		return nil, plan.Notes, err
	}
	if phones != nil {
		if err := add(lists.Phones, phones, names(plan.phones)); err != nil {
			return nil, plan.Notes, err
		}
	}
	for _, server := range s.Servers {
		if plan.phones[server] {
			server.State, server.Left = Active, time.Time{}
			if old := s.find(server.Replaces); server.Replaces != "" && old != nil && old.State != Expelled {
				s.Remove(old, false)
			}
			server.Replaces = ""
		}
	}
	s.Servers = slices.DeleteFunc(s.Servers, func(server *Server) bool { return !plan.servers[server] })
	return results, plan.Notes, nil
}

// checkKey refuses a key that nobody accepts. The later one of two keys wins for good.
func (s *Source) checkKey(public string, trusted []string) error {
	if len(trusted) == 0 {
		return nil
	}
	place := slices.Index(trusted, public)
	if place < 0 {
		return errors.New("neither Echo nor the servers know this key")
	}
	for _, r := range s.Records {
		if slices.Index(trusted, r.Key) > place {
			return errors.New("the backup key has already signed a list, so nobody accepts the primary one any more")
		}
	}
	return nil
}

// Published notes that this file is at all addresses. It must be the newest one.
func (s *Source) Published(kind *lists.Kind, file []byte, keys []string, now time.Time) error {
	stamp, err := kind.Stamp(file, keys)
	if err != nil {
		return err
	}
	last := s.last(kind, keys[stamp.Key])
	if last == nil || last.Digest != common.Digest(file) {
		return fmt.Errorf("the published list for %s has version %d and is not the last one that was signed",
			kind.Name, stamp.Version)
	}
	for _, r := range s.Records {
		if r.List == kind.Name && slices.Index(keys, r.Key) > stamp.Key {
			return fmt.Errorf("the published list for %s has the signature of a key that was replaced", kind.Name)
		}
	}
	now = now.UTC().Truncate(time.Second)
	if last.Published.IsZero() {
		last.Published = now
	}
	for _, server := range s.Servers {
		switch {
		case kind == lists.Servers && server.Known.IsZero():
			// With its present address, which can be new.
			entry, err := json.Marshal(server.entry())
			if err != nil {
				return err
			}
			if bytes.Contains(file, entry) {
				server.Known = last.Published
			}
		case kind == lists.Phones && server.State == Leaving && server.Left.IsZero() &&
			!bytes.Contains(file, []byte(server.ID())):
			server.Left = last.Published
		}
	}
	return nil
}
