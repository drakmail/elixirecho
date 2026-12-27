package lists

import (
	"encoding/json/v2"
	"errors"
	"fmt"
	"regexp"
	"strings"

	"echo/push/internal/common"
)

// MaxServers is the limit of the app for each kind.
const MaxServers = 64

// Watcher is what Gateways need to know about a Watcher. Every field is public.
type Watcher struct {
	common.Public
	Link string `json:"link"` // X25519, for the token
	Tor  string `json:"tor"`  // X25519, for the authorization of clients in Tor
}

// Gateway is what Watchers need to know about a Gateway. Every field is public.
type Gateway struct {
	common.Public
	Link string `json:"link"`
	Host string `json:"host"` // an onion service, or a name with HTTPS
}

// List is the content of the list for servers. The order of the fields is fixed.
type List struct {
	Watchers []Watcher `json:"watchers"`
	Gateways []Gateway `json:"gateways"`
}

func (w Watcher) Party() common.Party { return common.Party{ID: w.ID, Link: w.Link} }
func (g Gateway) Party() common.Party { return common.Party{ID: g.ID, Link: g.Link} }

// URL is where a Gateway takes envelopes.
func (g Gateway) URL() string {
	if common.IsOnionHost(g.Host) {
		return "http://" + g.Host + "/v2/push"
	}
	return "https://" + g.Host + "/v2/push"
}

// A public name in its only spelling. The last part has a letter, so an IP address does not pass.
var publicName = regexp.MustCompile(
	`^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$`)

// CheckHost accepts an onion service, or the name of a site for an operator who cannot run one.
func CheckHost(host string) error {
	if common.IsOnionHost(host) ||
		len(host) <= 253 && publicName.MatchString(host) && !strings.HasSuffix(host, ".onion") {
		return nil
	}
	return fmt.Errorf("%q is neither an onion service nor the name of a site", host)
}

// Check looks at one server.
func (w Watcher) Check() error {
	if err := w.Public.Check(false); err != nil {
		return err
	}
	_, err1 := common.ParseX25519(w.Link)
	_, err2 := common.ParseX25519(w.Tor)
	if err1 != nil || err2 != nil || w.VAPID != "" || w.Link == w.Tor {
		return fmt.Errorf("wrong access keys of %q", w.Operator)
	}
	return nil
}

func (g Gateway) Check() error {
	if err := g.Public.Check(true); err != nil {
		return err
	}
	if _, err := common.ParseX25519(g.Link); err != nil {
		return fmt.Errorf("wrong access key of %q", g.Operator)
	}
	return CheckHost(g.Host)
}

// Check looks at every server and at what must be unique. One mistake rejects the whole list, or
// some servers would have another view of it than others.
func (l *List) Check() error {
	if len(l.Watchers) > MaxServers || len(l.Gateways) > MaxServers {
		return fmt.Errorf("more than %d servers of one kind", MaxServers)
	}
	seen := map[string]bool{}
	unique := func(values ...string) error {
		for _, value := range values {
			if seen[value] {
				return errors.New("two servers have the same id, key or address")
			}
			seen[value] = true
		}
		return nil
	}
	for _, w := range l.Watchers {
		if err := errors.Join(w.Check(), unique(w.ID, w.Link, w.Tor)); err != nil {
			return err
		}
	}
	for _, g := range l.Gateways {
		if err := errors.Join(g.Check(), unique(g.ID, g.Link, g.Host, g.VAPID)); err != nil {
			return err
		}
	}
	return nil
}

// ParseList reads the text of a list. An empty list is a good one and means that no servers are left.
func ParseList(text []byte) (*List, error) {
	list := &List{}
	if err := json.Unmarshal(text, list, json.RejectUnknownMembers(true)); err != nil {
		return nil, errors.New("this is not a list of servers")
	}
	if err := list.Check(); err != nil {
		return nil, err
	}
	return list, oneSpelling(list, text)
}
