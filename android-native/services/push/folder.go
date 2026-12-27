package main

import (
	"crypto/ed25519"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"maps"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/gateway"
	"echo/push/internal/lists"
	"echo/push/internal/tor"
	"echo/push/internal/watcher"
)

// Everything about one server is in one folder: its keys, the database, the last accepted list and
// the files of Tor.
const (
	watcherFile = "watcher.key"
	gatewayFile = "gateway.key"
	dbFile      = "subscriptions.sqlite"
	listFile    = "servers.signed"
	statusFile  = "status.json"
	torFolder   = "tor"
)

// role is one of the two servers in a folder.
type role struct {
	keys *common.Keys
	link *common.Link
}

func (r *role) party() common.Party {
	return common.Party{ID: r.keys.Public.ID, Link: common.Encode(r.link.Agree.PublicKey().Bytes())}
}

// folder is a server with one role or with both.
type folder struct {
	path     string
	operator string
	watcher  *role
	gateway  *role
}

func (f *folder) file(name string) string { return filepath.Join(f.path, name) }

func (f *folder) kind() string {
	switch {
	case f.gateway == nil:
		return common.RoleWatcher
	case f.watcher == nil:
		return common.RoleGateway
	}
	return bothRoles
}

const bothRoles = "both"

var errNoKeys = errors.New("there are no keys")

func openFolder(path string) (*folder, error) {
	f := &folder{path: path}
	for _, one := range []struct {
		file, role string
		into       **role
	}{{watcherFile, common.RoleWatcher, &f.watcher}, {gatewayFile, common.RoleGateway, &f.gateway}} {
		keys, err := readKeys(f.file(one.file), one.role)
		if errors.Is(err, fs.ErrNotExist) {
			continue
		}
		if err != nil {
			return nil, err
		}
		link, err := keys.Link()
		if err != nil {
			return nil, err
		}
		*one.into = &role{keys, link}
		if f.operator != "" && !common.SameOperator(f.operator, keys.Public.Operator) {
			return nil, errors.New("both roles need the same name of the operator, or the app could pair them")
		}
		f.operator = keys.Public.Operator
	}
	if f.operator == "" {
		return nil, fmt.Errorf("%w in %s. The first start makes them if it gets --role and --operator, "+
			"or %sROLE and %sOPERATOR", errNoKeys, path, prefix, prefix)
	}
	return f, nil
}

// createFolder makes the keys. The other role can come later, but only under the same name.
func createFolder(path, kind, operator string) error {
	roles := map[string][]string{
		"watcher": {common.RoleWatcher}, "gateway": {common.RoleGateway},
		bothRoles: {common.RoleWatcher, common.RoleGateway},
	}[kind]
	if roles == nil {
		return usage("the role must be watcher, gateway or both")
	}
	files := map[string]string{common.RoleWatcher: watcherFile, common.RoleGateway: gatewayFile}
	for _, name := range roles {
		if err := errors.Join(
			isThere(filepath.Join(path, files[name])), isThere(filepath.Join(path, files[name]+".public")),
		); err != nil {
			return err
		}
	}
	if f, err := openFolder(path); err == nil && f.operator != operator {
		return fmt.Errorf("this folder belongs to the operator %q", f.operator)
	}
	made := map[string]*common.Keys{}
	for _, name := range roles {
		keys, err := common.NewKeys(name, operator)
		if err != nil {
			return err
		}
		made[name] = keys
	}
	if err := os.MkdirAll(path, 0o700); err != nil {
		return err
	}
	for _, name := range roles {
		if err := common.WritePair(filepath.Join(path, files[name]), made[name], made[name].Public); err != nil {
			return err
		}
	}
	return nil
}

// firstStart makes the keys in an empty folder. It never touches a folder that has been in use: new
// keys are a new server, and the operator has to notice that.
func firstStart(out io.Writer, path string, a *arguments) error {
	kind, operator := a.one("role"), a.one("operator")
	f, err := openFolder(path)
	if err == nil {
		if operator != "" && operator != f.operator || kind != "" && kind != f.kind() {
			return fmt.Errorf("%s has the keys of %q with the role %s, which is not what --operator and --role say. "+
				"Keys are never changed: correct the settings, or take an empty folder for a new server",
				path, f.operator, f.kind())
		}
		return nil
	}
	if !errors.Is(err, errNoKeys) || kind == "" && operator == "" {
		return err
	}
	if kind == "" || operator == "" {
		return usage("the first start needs both --role and --operator")
	}
	for _, name := range []string{
		watcherFile + ".public", gatewayFile + ".public", dbFile, listFile, statusFile, torFolder,
	} {
		if isThere(filepath.Join(path, name)) != nil {
			return fmt.Errorf("%s was in use, but its keys are gone. Put the copies of the files *.key back, "+
				"or take an empty folder for a new server", path)
		}
	}
	if kind != common.RoleWatcher {
		if err := gateway.CheckContact(a.one("contact")); err != nil {
			return err
		}
	}
	if host := a.one("host"); host != "" {
		if err := lists.CheckHost(host); err != nil {
			return err
		}
	}
	if err := createFolder(path, kind, operator); err != nil {
		return err
	}
	join, status := advice(path, a)
	fmt.Fprintf(out, welcome, path, operator, join, status)
	return printRequests(out, path, lists.Join, a)
}

// advice returns two commands that the operator can type as they are. In a container they find the
// folder and the settings in the environment. That of a service does not reach a terminal.
func advice(path string, a *arguments) (join, status string) {
	join, status = a.one("command")+" join", a.one("command")+" status"
	if os.Getenv(prefix+"FOLDER") == path {
		return join, status
	}
	join, status = join+" "+shellWord(path), status+" "+shellWord(path)
	for _, name := range []string{"contact", "host"} {
		if value := a.one(name); value != "" {
			join += " --" + name + " " + shellWord(value)
		}
	}
	return join, status
}

var plainWord = regexp.MustCompile(`^[\w@%+=:,./-]+$`)

// shellWord is one word for a shell, with quotes only if it needs them.
func shellWord(text string) string {
	if plainWord.MatchString(text) {
		return text
	}
	return "'" + strings.ReplaceAll(text, "'", `'\''`) + "'"
}

const welcome = `NEW KEYS. %s was empty, so this is a new server of %q.

If this server has worked before, stop it now: its old folder or volume is missing. The other
servers do not know the new keys. Put the old folder back.

What to do now:
1. Send the text below to the owner of the list of servers. There are no secrets in it.
   To print it again: %s
2. Copy the files *.key to a safe place. Whoever has them can act as this server, and without them
   it has to join anew.
3. Wait. As soon as the owner has added this server, it finds the others by itself.
   To see how it is doing: %s

`

// onionHost is known before Tor has ever started.
func (f *folder) onionHost() string {
	return common.OnionHost(f.gateway.link.Onion.Public().(ed25519.PublicKey))
}

// entries describe the own servers for the list.
func (f *folder) entries(host string) (w *lists.Watcher, g *lists.Gateway) {
	if f.watcher != nil {
		w = &lists.Watcher{
			Public: f.watcher.keys.Public, Link: f.watcher.party().Link,
			Tor: common.Encode(f.watcher.link.Tor.PublicKey().Bytes()),
		}
	}
	if f.gateway != nil {
		if host == "" {
			host = f.onionHost()
		}
		g = &lists.Gateway{Public: f.gateway.keys.Public, Link: f.gateway.party().Link, Host: host}
	}
	return w, g
}

// printRequests writes what the operator sends to the owner of the list.
func printRequests(out io.Writer, path, action string, a *arguments) error {
	f, err := openFolder(path)
	if err != nil {
		return err
	}
	var old *folder
	if other := a.one("replaces"); other != "" {
		if old, err = openFolder(other); err != nil {
			return err
		}
	}
	w, g := f.entries(a.one("host"))
	if a.one("host") != "" && g == nil {
		return usage("--host is only for a Gateway")
	}
	made := time.Now().UTC().Truncate(time.Second)
	var blocks []string
	replaced := false
	add := func(own, before *role, r *lists.Request) error {
		r.Action, r.Made, r.Contact = action, made, a.one("contact")
		var previous ed25519.PrivateKey
		if before != nil {
			r.Replaces, previous, replaced = before.keys.Public.ID, before.link.Request, true
		}
		block, err := r.Seal(own.link.Request, previous)
		blocks = append(blocks, block)
		return err
	}
	if w != nil {
		var before *role
		if old != nil {
			before = old.watcher
		}
		if err := add(f.watcher, before, &lists.Request{Watcher: w}); err != nil {
			return err
		}
	}
	if g != nil {
		var before *role
		if old != nil {
			before = old.gateway
		}
		if err := add(f.gateway, before, &lists.Request{Gateway: g}); err != nil {
			return err
		}
	}
	if old != nil && !replaced {
		return fmt.Errorf("%s has no server of the same role", a.one("replaces"))
	}
	for _, block := range blocks {
		fmt.Fprint(out, block)
	}
	return nil
}

// peers are the other servers, as the parts of this one need them.
type peers struct {
	gateways  map[string]watcher.Destination // by id, for the Watcher
	customers map[string]string              // the names by the hash of the token, for the Gateway
	tor       tor.Peers
	names     map[string]string // of the operators
}

func newPeers() *peers {
	return &peers{
		map[string]watcher.Destination{}, map[string]string{},
		tor.Peers{Clients: map[string][]byte{}, Services: map[string]tor.Service{}}, map[string]string{},
	}
}

// peers chooses from a list. Nobody works with servers of the same operator, except for a test of the
// own ones.
func (f *folder) peers(list *lists.List, own bool) (*peers, error) {
	p := newPeers()
	if list == nil {
		return p, nil
	}
	wanted := func(other common.Public, self *role) bool {
		return !common.SameOperator(f.operator, other.Operator) || own && self != nil && other.ID == self.keys.Public.ID
	}
	if f.watcher != nil {
		for _, g := range list.Gateways {
			if !wanted(g.Public, f.gateway) {
				continue
			}
			token, err := common.Token(f.watcher.link.Agree, f.watcher.party(), g.Party())
			if err != nil {
				return nil, err
			}
			p.gateways[g.ID] = watcher.Destination{URL: g.URL(), Token: token}
			if common.IsOnionHost(g.Host) {
				p.tor.Services[g.ID] = tor.Service{Host: g.Host, Key: f.watcher.link.Tor}
			}
			p.names[g.ID] = g.Operator
		}
	}
	if f.gateway != nil {
		for _, w := range list.Watchers {
			if !wanted(w.Public, f.watcher) {
				continue
			}
			token, err := common.Token(f.gateway.link.Agree, w.Party(), f.gateway.party())
			if err != nil {
				return nil, err
			}
			key, err := common.ParseX25519(w.Tor)
			if err != nil {
				return nil, err
			}
			p.customers[common.Digest([]byte(token))] = w.ID
			p.tor.Clients[w.ID] = key.Bytes()
			p.names[w.ID] = w.Operator
		}
	}
	return p, nil
}

// add takes servers of the operator's own files, which count more than the list.
func (p *peers) add(manual *peers) {
	maps.Copy(p.gateways, manual.gateways)
	maps.Copy(p.names, manual.names)
	maps.Copy(p.customers, manual.customers)
	for id := range manual.gateways {
		delete(p.tor.Services, id)
	}
	maps.Copy(p.tor.Services, manual.tor.Services)
	maps.Copy(p.tor.Clients, manual.tor.Clients)
}
