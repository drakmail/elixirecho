package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"maps"
	"net"
	"net/http"
	"net/url"
	"os"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/gateway"
	"echo/push/internal/tor"
	"echo/push/internal/watcher"
)

func warn(text string) {
	fmt.Fprintln(os.Stderr, text)
}

// readKeys reads the private file of a role. A mistake here must not start the wrong role.
func readKeys(path, role string) (*common.Keys, error) {
	keys := &common.Keys{}
	if err := common.ReadFile(path, keys); err != nil {
		return nil, err
	}
	if keys.Role != role {
		return nil, fmt.Errorf("%s has no keys of a %s", path, role)
	}
	return keys, nil
}

type watcherRole struct {
	keys    *common.Keys
	db      string
	relays  []string
	manual  *peers // the Gateways of the files that the operator has got
	socks   string
	options watcher.Options
}

func readWatcher(path string, a *arguments) (*watcherRole, error) {
	keys, err := readKeys(path, common.RoleWatcher)
	if err != nil {
		return nil, err
	}
	r := &watcherRole{
		keys: keys, db: a.one("db"), relays: a.all("relay"), socks: a.one("socks"),
		manual: newPeers(), options: watcher.Defaults(),
	}
	if len(r.relays) == 0 {
		r.relays = defaultRelays
	}
	if err := checkRelays(r.relays); err != nil {
		return nil, err
	}
	for _, values := range a.options["gateway"] {
		var public common.Public
		var access common.Access
		if err := common.ReadFile(values[0], &public); err != nil {
			return nil, err
		}
		if err := common.ReadFile(values[1], &access); err != nil {
			return nil, err
		}
		if token, err := common.Decode(access.Token); err != nil || len(token) != 32 {
			return nil, fmt.Errorf("%s has no token. It must be your own private file", values[1])
		}
		if !common.IsHex(public.ID, 32) {
			return nil, fmt.Errorf("%s is damaged", values[0])
		}
		// The app never makes such a pair.
		if common.SameOperator(keys.Public.Operator, public.Operator) {
			return nil, fmt.Errorf("the Gateway in %s has the same operator", values[0])
		}
		if err := watcher.GatewayURL(values[2]); err != nil {
			return nil, err
		}
		r.manual.gateways[public.ID] = watcher.Destination{URL: values[2], Token: access.Token}
		r.manual.names[public.ID] = public.Operator
		if address, err := url.Parse(values[2]); err == nil && common.IsOnionHost(address.Host) {
			key, err := common.ParseOnionKey(access.Onion)
			if err != nil {
				return nil, fmt.Errorf("%s has no key for Tor", values[1])
			}
			r.manual.tor.Services[public.ID] = tor.Service{Host: address.Host, Key: key}
		}
	}
	return r, nil
}

func checkRelays(relays []string) error {
	for _, url := range relays {
		if !strings.HasPrefix(url, "wss://") {
			return fmt.Errorf("a relay must begin with wss://, not %q", url)
		}
	}
	return nil
}

func (r *watcherRole) open() (*watcher.Watcher, *watcher.Links, error) {
	links, err := watcher.NewLinks(r.socks, warn)
	if err != nil {
		return nil, nil, err
	}
	links.Set(r.manual.gateways)
	w, err := watcher.New(r.keys, r.db, slices.Collect(maps.Keys(r.manual.gateways)), r.options)
	return w, links, err
}

func (r *watcherRole) run(ctx context.Context, _ io.Writer) error {
	w, links, err := r.open()
	if err != nil {
		return err
	}
	err = w.Run(ctx, r.relays, links.Forward)
	return errors.Join(err, w.Close())
}

type gatewayRole struct {
	keys    *common.Keys
	contact string
	port    int
	jitter  time.Duration
	manual  *peers            // the Watchers of the files that the operator has got
	google  http.RoundTripper // only for tests
}

func readPublicAccess(path string) (*common.Access, error) {
	access := &common.Access{}
	if err := common.ReadFile(path, access); err != nil {
		return nil, err
	}
	if !common.IsHex(access.Token, 64) || !common.IsBase32Key(access.Onion) {
		return nil, fmt.Errorf("%s is not the public file of an access", path)
	}
	return access, nil
}

func readGateway(path string, a *arguments) (*gatewayRole, error) {
	keys, err := readKeys(path, common.RoleGateway)
	if err != nil {
		return nil, err
	}
	r := &gatewayRole{keys: keys, contact: a.one("contact"), manual: newPeers()}
	if err := gateway.CheckContact(r.contact); err != nil {
		return nil, err
	}
	if r.port, err = a.number("port", 0, 65535); err != nil {
		return nil, err
	}
	jitter, err := a.number("jitter", 0, 10)
	if err != nil {
		return nil, err
	}
	r.jitter = time.Duration(jitter) * time.Second
	for _, path := range a.all("watcher") {
		access, err := readPublicAccess(path)
		if err != nil {
			return nil, err
		}
		if _, twice := r.manual.customers[access.Token]; twice {
			return nil, fmt.Errorf("%s is there twice", path)
		}
		key, err := common.ParseOnionClient(access.Onion)
		if err != nil {
			return nil, fmt.Errorf("%s has no key for Tor", path)
		}
		r.manual.customers[access.Token] = path
		r.manual.names[path] = path
		r.manual.tor.Clients["file-"+access.Token[:32]] = key.Bytes()
	}
	return r, nil
}

// openGateway takes requests as soon as serve runs.
type openGateway struct {
	sender   *gateway.Gateway
	door     *gateway.Server
	listener net.Listener
}

func (r *gatewayRole) open(out io.Writer) (*openGateway, error) {
	google := r.google
	if google == nil {
		google = gateway.Direct()
	}
	deliver, err := gateway.NewGoogle(r.keys, r.contact, google, nil)
	if err != nil {
		return nil, err
	}
	listener, err := listen(r.port)
	if err != nil {
		return nil, err
	}
	g, err := gateway.New(r.keys, deliver, r.jitter, gateway.Capacity)
	if err != nil {
		listener.Close()
		return nil, err
	}
	fmt.Fprintln(out, "Gateway listens on", listener.Addr())
	return &openGateway{g, gateway.NewClosedServer(g), listener}, nil
}

// listen opens the port for this computer alone. Tor or a proxy is on the same one.
func listen(port int) (net.Listener, error) {
	listener, err := net.Listen("tcp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
	if errors.Is(err, syscall.EADDRINUSE) {
		return nil, fmt.Errorf("the port %d for the Gateway is taken by another program. Choose another one with --port", port)
	}
	return listener, err
}

func serve(ctx context.Context, door *gateway.Server, listener net.Listener) error {
	failed := make(chan error, 1)
	go func() { failed <- door.Serve(listener) }()
	select {
	case err := <-failed:
		return err
	case <-ctx.Done():
		limit, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		// Whoever is still talking after that has to come again.
		_ = door.Shutdown(limit)
		return <-failed
	}
}

func (r *gatewayRole) run(ctx context.Context, out io.Writer) error {
	if len(r.manual.customers) == 0 {
		return errors.New("the Gateway needs at least one Watcher")
	}
	g, err := r.open(out)
	if err != nil {
		return err
	}
	defer g.sender.Close()
	if err := g.door.Set(r.manual.customers); err != nil {
		g.listener.Close()
		return err
	}
	return serve(ctx, g.door, g.listener)
}

// checkBoth refuses files with which the two roles of one operator would work together.
func checkBoth(w *watcherRole, g *gatewayRole) error {
	if !common.SameOperator(w.keys.Public.Operator, g.keys.Public.Operator) {
		return errors.New("both roles need the same name of the operator, or the app could pair them")
	}
	_, paired := w.manual.gateways[g.keys.Public.ID]
	for _, destination := range w.manual.gateways {
		_, own := g.manual.customers[common.Digest([]byte(destination.Token))]
		paired = paired || own
	}
	if paired {
		return errors.New("the Watcher must not use the Gateway of the same operator")
	}
	return nil
}

// runBoth keeps the two roles of one operator apart. They share nothing but the process.
func runBoth(ctx context.Context, out io.Writer, w *watcherRole, g *gatewayRole) error {
	if err := checkBoth(w, g); err != nil {
		return err
	}
	return together(ctx,
		func(ctx context.Context) error { return w.run(ctx, out) },
		func(ctx context.Context) error { return g.run(ctx, out) },
	)
}

// together runs all parts until the first one ends. If one role fails, the other one stops too, and
// something outside can start both again.
func together(ctx context.Context, parts ...func(context.Context) error) error {
	ctx, stop := context.WithCancel(ctx)
	defer stop()
	results := make(chan error, len(parts))
	for _, part := range parts {
		go func() { results <- part(ctx) }()
	}
	first := <-results
	stop()
	all := []error{first}
	for range parts[1:] {
		all = append(all, <-results)
	}
	return errors.Join(all...)
}
