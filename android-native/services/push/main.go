// Echo's push servers in one program: Watcher, Gateway or both under one name of the operator.
//
// All configuration stays on this computer. The two roles are separate packages that don't know
// each other. Only this package can see both.
package main

import (
	"context"
	"encoding/json/v2"
	"fmt"
	"io"
	"maps"
	"os"
	"os/signal"
	"syscall"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/lists"
)

// The relays of shared-native/relays.txt without .onion, compared by a test. A module cannot embed
// files from outside its folder.
var defaultRelays = []string{
	"wss://nos.lol",
	"wss://relay.primal.net",
	"wss://nostr.mom",
	"wss://relay.snort.social",
	"wss://relay.nostr.net",
	"wss://nostr.girino.org",
}

// version is set by the build of a release.
var version = "unreleased"

const help = `A server in one folder that follows the public list of servers:
  echo-push run FOLDER [--role watcher|gateway|both] [--operator NAME] [--contact mailto:...]
                [--tor PROGRAM] [--port 8761] [--jitter 2] [--host NAME]
                [--relay wss://... ...] [--socks socks5://127.0.0.1:PORT]
                [--gateway PUBLIC ACCESS URL ...] [--watcher ACCESS.public ...]
  echo-push status FOLDER
  echo-push join FOLDER [--contact TEXT] [--host NAME] [--replaces OLD_FOLDER]
  echo-push leave FOLDER
  echo-push create FOLDER watcher|gateway|both OPERATOR

The first four also take the folder and the options from the environment, like ECHO_PUSH_FOLDER and
ECHO_PUSH_OPERATOR, but not --gateway, --watcher and --replaces. The command line counts more.
With --role and --operator the first start makes the keys. With --tor the server starts Tor itself,
and Tor listens on port 8762. Without it, start "tor -f FOLDER/tor/torrc" yourself. Port 9050 then.

Servers with files of their operators only:
  echo-push init watcher|gateway OPERATOR KEYS
  echo-push access ACCESS
  echo-push tor-watcher ACCESS ADDRESS.onion
  echo-push tor-gateway ACCESS.public
  echo-push watcher KEYS --db FILE --gateway PUBLIC ACCESS URL ... [--relay wss://... ...]
                    [--socks socks5://127.0.0.1:9050]
  echo-push gateway KEYS --contact mailto:... --watcher ACCESS.public ... [--port 8761] [--jitter 2]
  echo-push both WATCHER_KEYS GATEWAY_KEYS and the options of both roles
  echo-push catalog --watcher PUBLIC ... --gateway PUBLIC ...
  echo-push lab --contact mailto:...

  echo-push version
`

var (
	watcherOptions = map[string]option{
		"db":      {values: 1, required: true},
		"relay":   {values: 1, repeated: true},
		"gateway": {values: 3, repeated: true, required: true},
		"socks":   {values: 1, standard: "socks5://127.0.0.1:9050"},
	}
	gatewayOptions = map[string]option{
		"contact": {values: 1, required: true},
		"port":    {values: 1, standard: "8761"},
		"jitter":  {values: 1, standard: "2"},
		"watcher": {values: 1, repeated: true, required: true},
	}
)

func main() {
	syscall.Umask(0o077)
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	// A second signal ends the program at once.
	context.AfterFunc(ctx, stop)
	err := run(ctx, os.Stdout, os.Args[1:])
	stop()
	if err != nil {
		fmt.Fprintln(os.Stderr, "echo-push:", err)
		if isUsage(err) {
			fmt.Fprintln(os.Stderr, "All commands: echo-push help")
			os.Exit(2)
		}
		os.Exit(1)
	}
}

func run(ctx context.Context, out io.Writer, args []string) error {
	if len(args) == 0 {
		return usage("no command")
	}
	mode, args := args[0], args[1:]
	switch mode {
	case "init":
		a, err := parse(args, []string{"watcher|gateway", "OPERATOR", "KEYS"}, nil)
		if err != nil {
			return err
		}
		keys, err := common.NewKeys(a.plain[0], a.plain[1])
		if err != nil {
			return err
		}
		return common.WritePair(a.plain[2], keys, keys.Public)
	case "access":
		a, err := parse(args, []string{"ACCESS"}, nil)
		if err != nil {
			return err
		}
		private, public, err := common.NewAccess()
		if err != nil {
			return err
		}
		return common.WritePair(a.plain[0], private, public)
	case "tor-watcher":
		a, err := parse(args, []string{"ACCESS", "ADDRESS.onion"}, nil)
		if err != nil {
			return err
		}
		return torWatcher(out, a.plain[0], a.plain[1])
	case "tor-gateway":
		a, err := parse(args, []string{"ACCESS.public"}, nil)
		if err != nil {
			return err
		}
		return torGateway(out, a.plain[0])
	case "catalog":
		a, err := parse(args, nil, map[string]option{
			"watcher": {values: 1, repeated: true, required: true},
			"gateway": {values: 1, repeated: true, required: true},
		})
		if err != nil {
			return err
		}
		return printCatalog(out, a.all("watcher"), a.all("gateway"))
	case "watcher":
		a, err := parse(args, []string{"KEYS"}, watcherOptions)
		if err != nil {
			return err
		}
		role, err := readWatcher(a.plain[0], a)
		if err != nil {
			return err
		}
		return role.run(ctx, out)
	case "gateway":
		a, err := parse(args, []string{"KEYS"}, gatewayOptions)
		if err != nil {
			return err
		}
		role, err := readGateway(a.plain[0], a)
		if err != nil {
			return err
		}
		return role.run(ctx, out)
	case "both":
		options := maps.Clone(watcherOptions)
		maps.Copy(options, gatewayOptions)
		a, err := parse(args, []string{"WATCHER_KEYS", "GATEWAY_KEYS"}, options)
		if err != nil {
			return err
		}
		w, err := readWatcher(a.plain[0], a)
		if err != nil {
			return err
		}
		g, err := readGateway(a.plain[1], a)
		if err != nil {
			return err
		}
		return runBoth(ctx, out, w, g)
	case "lab":
		a, err := parse(args, nil, map[string]option{"contact": {values: 1, required: true}})
		if err != nil {
			return err
		}
		return lab(ctx, out, a.one("contact"), defaultRelays)
	case "create":
		a, err := parse(args, []string{"FOLDER", "watcher|gateway|both", "OPERATOR"}, nil)
		if err != nil {
			return err
		}
		return createFolder(a.plain[0], a.plain[1], a.plain[2])
	case "join":
		a, err := parseServer(args, map[string]option{
			"contact": {values: 1}, "host": {values: 1}, "replaces": {values: 1},
		})
		if err != nil {
			return err
		}
		return printRequests(out, a.plain[0], lists.Join, a)
	case "leave":
		a, err := parseServer(args, nil)
		if err != nil {
			return err
		}
		return printRequests(out, a.plain[0], lists.Leave, a)
	case "run":
		a, err := parseServer(args, runOptions)
		if err != nil {
			return err
		}
		if err := firstStart(out, a.plain[0], a); err != nil {
			return err
		}
		s, err := readServer(a.plain[0], a, out)
		if err != nil {
			return err
		}
		return s.run(ctx)
	case "status":
		a, err := parseServer(args, nil)
		if err != nil {
			return err
		}
		return printStatus(out, a.plain[0], time.Now())
	case "check":
		a, err := parse(args, []string{"FOLDER"}, checkOptions)
		if err != nil {
			return err
		}
		return runCheck(ctx, out, a)
	case "list":
		return runList(ctx, out, args)
	case "version":
		fmt.Fprintln(out, version)
		return nil
	case "help", "-h", "--help":
		fmt.Fprint(out, help+ownerHelp)
		return nil
	}
	return usage("unknown command %q", mode)
}

func torWatcher(out io.Writer, path, host string) error {
	if !common.IsOnionHost(host) {
		return fmt.Errorf("%q is not the address of an onion service", host)
	}
	var access common.Access
	if err := common.ReadFile(path, &access); err != nil {
		return err
	}
	fmt.Fprintf(out, "%s:descriptor:x25519:%s\n", host[:56], access.Onion)
	return nil
}

func torGateway(out io.Writer, path string) error {
	access, err := readPublicAccess(path)
	if err != nil {
		return err
	}
	fmt.Fprintf(out, "descriptor:x25519:%s\n", access.Onion)
	return nil
}

func printCatalog(out io.Writer, watchers, gateways []string) error {
	catalog := &common.Catalog{}
	for _, role := range []struct {
		paths []string
		into  *[]common.Public
	}{{watchers, &catalog.Watchers}, {gateways, &catalog.Gateways}} {
		for _, path := range role.paths {
			var public common.Public
			if err := common.ReadFile(path, &public); err != nil {
				return err
			}
			*role.into = append(*role.into, public)
		}
	}
	if err := catalog.Check(); err != nil {
		return err
	}
	text, err := json.Marshal(catalog)
	if err != nil {
		return err
	}
	fmt.Fprintln(out, string(text))
	return nil
}
