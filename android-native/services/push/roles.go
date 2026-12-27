package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/gateway"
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
	keys     *common.Keys
	db       string
	relays   []string
	gateways map[string]watcher.Destination
	socks    string
	options  watcher.Options
}

func readWatcher(path string, a *arguments) (*watcherRole, error) {
	keys, err := readKeys(path, common.RoleWatcher)
	if err != nil {
		return nil, err
	}
	r := &watcherRole{
		keys: keys, db: a.one("db"), relays: a.all("relay"), socks: a.one("socks"),
		gateways: map[string]watcher.Destination{}, options: watcher.Defaults(),
	}
	if len(r.relays) == 0 {
		r.relays = defaultRelays
	}
	for _, url := range r.relays {
		if !strings.HasPrefix(url, "wss://") {
			return nil, fmt.Errorf("a relay must begin with wss://, not %q", url)
		}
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
		r.gateways[public.ID] = watcher.Destination{URL: values[2], Token: access.Token}
	}
	return r, nil
}

func (r *watcherRole) run(ctx context.Context, _ io.Writer) error {
	forward, err := watcher.NewForward(r.gateways, r.socks, warn)
	if err != nil {
		return err
	}
	var ids []string
	for id := range r.gateways {
		ids = append(ids, id)
	}
	w, err := watcher.New(r.keys, r.db, ids, r.options)
	if err != nil {
		return err
	}
	err = w.Run(ctx, r.relays, forward)
	return errors.Join(err, w.Close())
}

type gatewayRole struct {
	keys     *common.Keys
	contact  string
	port     int
	jitter   time.Duration
	watchers map[string]string
	google   http.RoundTripper // only for tests
}

var onionKey = regexp.MustCompile("^[A-Z2-7]{52}$")

func readPublicAccess(path string) (*common.Access, error) {
	access := &common.Access{}
	if err := common.ReadFile(path, access); err != nil {
		return nil, err
	}
	if !common.IsHex(access.Token, 64) || !onionKey.MatchString(access.Onion) {
		return nil, fmt.Errorf("%s is not the public file of an access", path)
	}
	return access, nil
}

func readGateway(path string, a *arguments) (*gatewayRole, error) {
	keys, err := readKeys(path, common.RoleGateway)
	if err != nil {
		return nil, err
	}
	r := &gatewayRole{keys: keys, contact: a.one("contact"), watchers: map[string]string{}}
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
		if _, twice := r.watchers[access.Token]; twice {
			return nil, fmt.Errorf("%s is there twice", path)
		}
		r.watchers[access.Token] = path
	}
	return r, nil
}

func (r *gatewayRole) run(ctx context.Context, out io.Writer) error {
	google := r.google
	if google == nil {
		google = gateway.Direct()
	}
	deliver, err := gateway.NewGoogle(r.keys, r.contact, google, nil)
	if err != nil {
		return err
	}
	// Nobody else may reach the port. Tor or a proxy is on the same computer.
	listener, err := net.Listen("tcp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(r.port)))
	if err != nil {
		return err
	}
	g, err := gateway.New(r.keys, deliver, r.jitter, gateway.Capacity)
	if err != nil {
		listener.Close()
		return err
	}
	defer g.Close()
	server, err := gateway.NewServer(g, r.watchers)
	if err != nil {
		listener.Close()
		return err
	}
	fmt.Fprintln(out, "Gateway listens on", listener.Addr())
	failed := make(chan error, 1)
	go func() { failed <- server.Serve(listener) }()
	select {
	case err = <-failed:
	case <-ctx.Done():
		limit, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		// Whoever is still talking after that has to come again.
		_ = server.Shutdown(limit)
		err = <-failed
	}
	return err
}

// runBoth keeps the two roles of one operator apart. They share nothing but the process.
func runBoth(ctx context.Context, out io.Writer, w *watcherRole, g *gatewayRole) error {
	if !common.SameOperator(w.keys.Public.Operator, g.keys.Public.Operator) {
		return errors.New("both roles need the same name of the operator, or the app could pair them")
	}
	_, paired := w.gateways[g.keys.Public.ID]
	for _, destination := range w.gateways {
		_, own := g.watchers[common.Digest([]byte(destination.Token))]
		paired = paired || own
	}
	if paired {
		return errors.New("the Watcher must not use the Gateway of the same operator")
	}
	ctx, stop := context.WithCancel(ctx)
	defer stop()
	results := make(chan error, 2)
	for _, role := range []func(context.Context, io.Writer) error{w.run, g.run} {
		go func() { results <- role(ctx, out) }()
	}
	// If one role fails, the other one stops too, and something outside can start both again.
	first := <-results
	stop()
	return errors.Join(first, <-results)
}
