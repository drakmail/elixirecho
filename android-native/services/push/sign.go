package main

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	_ "embed"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"time"

	"golang.org/x/term"

	"echo/push/internal/common"
	"echo/push/internal/lists"
	"echo/push/internal/owner"
	"echo/push/internal/tor"
)

// The commands for the owner of the lists. They never run on a server.

// Where the lists are published and which keys may sign them. The first file is a copy of
// push_remote.json in the app. A test compares both files and their keys. While they are empty, there
// are no public lists.
var (
	//go:embed remote/phones.json
	phonesRemote []byte
	//go:embed remote/servers.json
	serversRemote []byte
)

// readRemote takes the file of an option instead of the built-in text.
func readRemote(path string, standard []byte) (*lists.Remote, error) {
	if path != "" {
		text, err := os.ReadFile(path)
		if err != nil {
			return nil, err
		}
		standard = text
	}
	remote, err := lists.ParseRemote(standard)
	if err != nil && path != "" {
		err = fmt.Errorf("%s: %w", path, err)
	}
	return remote, err
}

const ownerHelp = `
For the owner of the lists of servers:
  echo-push list key NAME.catalog-key
  echo-push list add SOURCE MESSAGE [--same-operator] [--check]
  echo-push list remove SOURCE ID [--now]
  echo-push list show SOURCE
  echo-push list sign SOURCE KEY FOLDER [--servers-version N] [--phones-version N] [--hurry] [--empty]
  echo-push list published SOURCE [--socks socks5://127.0.0.1:9050]
  echo-push list verify SIGNED [--key PUBLIC ... | --app push_remote.json]
  echo-push check FOLDER [--relay wss://... ...] [--socks socks5://127.0.0.1:9050] [--port 8761]
MESSAGE is a file with the text of an operator, or - to paste it. With --app a list gets the same
checks as in the app.
`

func runList(ctx context.Context, out io.Writer, args []string) error {
	if len(args) == 0 {
		return usage("list needs a command")
	}
	mode, args := args[0], args[1:]
	switch mode {
	case "key":
		a, err := parse(args, []string{"NAME" + owner.Suffix}, nil)
		if err != nil {
			return err
		}
		return makeKey(ctx, out, a.plain[0])
	case "add":
		a, err := parse(args, []string{"SOURCE", "MESSAGE"}, map[string]option{"same-operator": {}, "check": {}})
		if err != nil {
			return err
		}
		return addServers(out, a)
	case "remove":
		a, err := parse(args, []string{"SOURCE", "ID"}, map[string]option{"now": {}})
		if err != nil {
			return err
		}
		return change(out, a.plain[0], func(s *owner.Source) ([]string, error) {
			server, err := s.Find(a.plain[1])
			if err != nil {
				return nil, err
			}
			return s.Remove(server, a.has("now")), nil
		})
	case "show":
		a, err := parse(args, []string{"SOURCE"}, nil)
		if err != nil {
			return err
		}
		return showSource(out, a.plain[0])
	case "sign":
		a, err := parse(args, []string{"SOURCE", "KEY", "FOLDER"}, map[string]option{
			"servers-version": {values: 1}, "phones-version": {values: 1}, "hurry": {}, "empty": {},
			"lists": {values: 1},
		})
		if err != nil {
			return err
		}
		return signLists(ctx, out, a)
	case "published":
		a, err := parse(args, []string{"SOURCE"}, map[string]option{
			"socks": {values: 1, standard: "socks5://127.0.0.1:9050"}, "lists": {values: 1}, "app": {values: 1},
		})
		if err != nil {
			return err
		}
		return published(ctx, out, a)
	case "verify":
		a, err := parse(args, []string{"SIGNED"}, map[string]option{
			"key": {values: 1, repeated: true}, "app": {values: 1}, "lists": {values: 1},
		})
		if err != nil {
			return err
		}
		return verifyList(out, a)
	}
	return usage("unknown command list %q", mode)
}

// ask reads a password from the terminal and nowhere else: a pipe, an argument or the environment
// could show it to somebody.
func ask(ctx context.Context, prompt string) ([]byte, error) {
	refused := errors.New("the password can only be typed in a terminal")
	terminal, err := os.OpenFile("/dev/tty", os.O_RDWR, 0)
	if err != nil {
		return nil, refused
	}
	before, err := term.GetState(int(terminal.Fd()))
	if err != nil {
		return nil, refused
	}
	fmt.Fprint(terminal, prompt)
	type answer struct {
		text []byte
		err  error
	}
	typed := make(chan answer, 1)
	go func() {
		text, err := term.ReadPassword(int(terminal.Fd()))
		typed <- answer{text, err}
	}()
	select {
	case a := <-typed:
		fmt.Fprintln(terminal)
		terminal.Close()
		return a.text, a.err
	case <-ctx.Done():
		// The program ends now, and the terminal must show what is typed again.
		err := term.Restore(int(terminal.Fd()), before)
		fmt.Fprintln(terminal)
		return nil, errors.Join(errors.New("interrupted"), err)
	}
}

func isThere(path string) error {
	if _, err := os.Lstat(path); err == nil {
		return fmt.Errorf("%s already exists", path)
	} else if !os.IsNotExist(err) {
		return err
	}
	return nil
}

func makeKey(ctx context.Context, out io.Writer, path string) error {
	if !strings.HasSuffix(path, owner.Suffix) {
		return fmt.Errorf("the name must end with %s, so that git ignores it", owner.Suffix)
	}
	if err := errors.Join(isThere(path), isThere(path+".public")); err != nil {
		return err
	}
	password, err := ask(ctx, "New password: ")
	if err != nil {
		return err
	}
	if err := owner.CheckPassword(password); err != nil {
		return err
	}
	again, err := ask(ctx, "Repeat the password: ")
	if err != nil {
		return err
	}
	if !bytes.Equal(password, again) {
		return errors.New("the passwords are different")
	}
	_, key, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	data, err := owner.LockKey(key, password)
	if err != nil {
		return err
	}
	// Do not leave a file that nobody can open.
	if _, err := owner.UnlockKey(data, password); err != nil {
		return err
	}
	if err := common.Create(path, data, 0o600); err != nil {
		return err
	}
	public := owner.PublicKey(key)
	if err := common.Create(path+".public", []byte(public+"\n"), 0o644); err != nil {
		return err
	}
	fmt.Fprintf(out, "Private key: %s\nPublic key:  %s.public\n%s\n", path, path, public)
	return nil
}

func print(out io.Writer, lines []string) {
	for _, line := range lines {
		fmt.Fprintln(out, "- "+line)
	}
}

// change loads the source, changes it and saves it if nothing went wrong.
func change(out io.Writer, path string, with func(*owner.Source) ([]string, error)) error {
	s, err := owner.Load(path)
	if err != nil {
		return err
	}
	notes, err := with(s)
	if err != nil {
		return err
	}
	if err := s.Save(path); err != nil {
		return err
	}
	print(out, notes)
	return nil
}

const maxMessage = 1 << 20

func addServers(out io.Writer, a *arguments) error {
	input := io.Reader(os.Stdin)
	if path := a.plain[1]; path != "-" {
		file, err := os.Open(path)
		if err != nil {
			return err
		}
		defer file.Close()
		input = file
	}
	message, err := io.ReadAll(io.LimitReader(input, maxMessage))
	if err != nil {
		return err
	}
	requests, err := lists.ReadRequests(string(message))
	if err != nil {
		return err
	}
	return change(out, a.plain[0], func(s *owner.Source) ([]string, error) {
		return s.Add(requests, owner.Answers{Check: a.has("check"), SameOperator: a.has("same-operator")}, time.Now())
	})
}

func showSource(out io.Writer, path string) error {
	s, err := owner.Load(path)
	if err != nil {
		return err
	}
	for _, server := range s.Servers {
		note := ""
		if server.Check {
			note = ", only for checks"
		}
		if server.Gateway != nil {
			note += ", " + server.Gateway.Host
		}
		fmt.Fprintf(out, "%-8s %s%s, contact %q\n", server.State, server, note, server.Contact)
	}
	for _, kind := range []*lists.Kind{lists.Servers, lists.Phones} {
		for _, r := range s.Records {
			if r.List != kind.Name || slices.ContainsFunc(s.Records, func(o *owner.Record) bool {
				return o.List == r.List && o.Key == r.Key && o.Version > r.Version
			}) {
				continue
			}
			when := "not seen in public yet"
			if !r.Published.IsZero() {
				when = "in public since " + r.Published.Local().Format("2006-01-02 15:04")
			}
			fmt.Fprintf(out, "The list for %s, key %s…: version %d, %s\n", r.List, r.Key[:8], r.Version, when)
		}
	}
	print(out, s.Plan(owner.Options{}, time.Now()).Notes)
	return nil
}

func signLists(ctx context.Context, out io.Writer, a *arguments) error {
	path, keyPath, folder := a.plain[0], a.plain[1], a.plain[2]
	options := owner.Options{Hurry: a.has("hurry"), Empty: a.has("empty"), Versions: map[string]int64{}}
	for _, kind := range []*lists.Kind{lists.Servers, lists.Phones} {
		if text := a.one(kind.Name + "-version"); text != "" {
			version, err := strconv.ParseInt(text, 10, 64)
			if err != nil || version < 1 || version > lists.MaxVersion {
				return usage("--%s-version must be from 1 to %d", kind.Name, int64(lists.MaxVersion))
			}
			options.Versions[kind.Name] = version
		}
	}
	remote, err := readRemote(a.one("lists"), serversRemote)
	if err != nil {
		return err
	}
	s, err := owner.Load(path)
	if err != nil {
		return err
	}
	data, err := os.ReadFile(keyPath)
	if err != nil {
		return err
	}
	if _, err := owner.PublicOf(data); err != nil {
		return err
	}
	// Everything can be read before the password is typed.
	plan := s.Plan(options, time.Now())
	phones := phoneNames(plan.Phones)
	if plan.Phones == nil && options.Empty {
		phones = "an empty list, all of them lose their servers"
	}
	fmt.Fprintf(out, "For servers: %s\nFor phones:  %s\n", names(plan.Servers), phones)
	print(out, plan.Notes)
	if options.Hurry {
		fmt.Fprintln(out, "--hurry: phones may choose a new server before all other servers know it")
	}
	if len(remote.Keys) == 0 {
		fmt.Fprintln(out, "This program does not know the keys of the owner yet, so it cannot tell whether this is one of them")
	}
	password, err := ask(ctx, fmt.Sprintf("Password for %s: ", keyPath))
	if err != nil {
		return err
	}
	key, err := owner.UnlockKey(data, password)
	if err != nil {
		return err
	}
	signed, _, err := s.Sign(key, remote.Keys, options, time.Now())
	if err != nil {
		return err
	}
	if len(signed) == 0 {
		fmt.Fprintln(out, "Nothing has changed")
		return nil
	}
	if err := os.MkdirAll(folder, 0o755); err != nil {
		return err
	}
	for _, one := range signed {
		if err := isThere(filepath.Join(folder, one.Name())); err != nil {
			return err
		}
	}
	for _, one := range signed {
		if err := common.Create(filepath.Join(folder, one.Name()), one.File, 0o644); err != nil {
			return err
		}
	}
	// The numbers of the versions are used up now, even if nobody publishes the files.
	if err := s.Save(path); err != nil {
		return err
	}
	for _, one := range signed {
		fmt.Fprintf(out, "Signed: %s\n", filepath.Join(folder, one.Name()))
	}
	fmt.Fprintln(out, "Publish the files at both addresses, then run: echo-push list published", path)
	return nil
}

func names(l *lists.List) string {
	var watchers, gateways []string
	for _, w := range l.Watchers {
		watchers = append(watchers, w.Operator)
	}
	for _, g := range l.Gateways {
		gateways = append(gateways, g.Operator)
	}
	return both(watchers, gateways)
}

func phoneNames(c *common.Catalog) string {
	if c == nil {
		return "no list"
	}
	var watchers, gateways []string
	for _, w := range c.Watchers {
		watchers = append(watchers, w.Operator)
	}
	for _, g := range c.Gateways {
		gateways = append(gateways, g.Operator)
	}
	return both(watchers, gateways)
}

func both(watchers, gateways []string) string {
	text := func(names []string) string {
		if len(names) == 0 {
			return "none"
		}
		return strings.Join(names, ", ")
	}
	return "Watchers " + text(watchers) + "; Gateways " + text(gateways)
}

// published looks at the lists like everybody else does, and notes what is really there. Nothing else
// starts the time that has to pass between the two lists.
func published(ctx context.Context, out io.Writer, a *arguments) error {
	servers, err := readRemote(a.one("lists"), serversRemote)
	if err != nil {
		return err
	}
	phones, err := readRemote(a.one("app"), phonesRemote)
	if err != nil {
		return err
	}
	transport, err := listTransport(a.one("socks"))
	if err != nil {
		return err
	}
	var problems []error
	err = change(out, a.plain[0], func(s *owner.Source) (notes []string, err error) {
		for _, one := range []struct {
			kind   *lists.Kind
			remote *lists.Remote
		}{{lists.Servers, servers}, {lists.Phones, phones}} {
			if len(one.remote.Addresses) == 0 {
				notes = append(notes, "nobody knows an address of the list for "+one.kind.Name)
				continue
			}
			file, err := sameEverywhere(ctx, transport, one.kind, one.remote)
			if err == nil {
				err = s.Published(one.kind, file, one.remote.Keys, time.Now())
			}
			if err != nil {
				problems = append(problems, err)
				continue
			}
			stamp, err := one.kind.Stamp(file, one.remote.Keys)
			if err != nil {
				return nil, err
			}
			notes = append(notes, fmt.Sprintf("both addresses have version %d for %s", stamp.Version, one.kind.Name))
		}
		return append(notes, s.Plan(owner.Options{}, time.Now()).Notes...), nil
	})
	return errors.Join(append([]error{err}, problems...)...)
}

// listTransport leads to the published lists. Only tests change it.
var listTransport = func(socks string) (http.RoundTripper, error) { return tor.Transport(socks) }

func sameEverywhere(
	ctx context.Context, transport http.RoundTripper, kind *lists.Kind, remote *lists.Remote,
) ([]byte, error) {
	var file []byte
	for _, address := range remote.Addresses {
		found, err := lists.Download(ctx, transport, address, kind.Limit)
		if err != nil {
			return nil, err
		}
		if file != nil && !bytes.Equal(file, found) {
			return nil, fmt.Errorf("the two addresses have different lists for %s", kind.Name)
		}
		file = found
	}
	return file, nil
}

func verifyList(out io.Writer, a *arguments) error {
	file, err := os.ReadFile(a.plain[0])
	if err != nil {
		return err
	}
	paths, app := a.all("key"), a.one("app")
	if len(paths) > 0 && app != "" {
		return usage("--key and --app do not go together")
	}
	place := a.one("lists")
	if app != "" {
		place = app
	}
	remote, err := readRemote(place, serversRemote)
	if err != nil {
		return err
	}
	keys := remote.Keys
	if app != "" && len(keys) == 0 {
		return fmt.Errorf("there are no keys in %s", app)
	}
	if len(paths) > 0 {
		keys = nil
		for _, path := range paths {
			text, err := os.ReadFile(path)
			if err != nil {
				return err
			}
			keys = append(keys, strings.TrimSpace(string(text)))
		}
	}
	if len(keys) == 0 {
		return usage("--key or --app is missing")
	}
	if app != "" {
		// The app knows only its own list.
		if _, err := lists.Phones.Stamp(file, keys); err != nil {
			return err
		}
	}
	list, stamp, err := lists.OpenServers(file, keys)
	kind, text := lists.Servers, ""
	if err == nil {
		text = names(list)
	} else if _, wrong := lists.Phones.Stamp(file, keys); wrong == nil {
		var catalog *common.Catalog
		catalog, stamp, err = lists.OpenPhones(file, keys)
		kind = lists.Phones
		if err == nil {
			text = phoneNames(catalog)
		}
	}
	if err != nil {
		return err
	}
	key := strconv.Itoa(stamp.Key + 1)
	if stamp.Key < 2 {
		key = []string{"primary", "backup"}[stamp.Key]
	}
	fmt.Fprintf(out, "The list for %s, signed with the %s key\nVersion %d\n%s\n", kind.Name, key, stamp.Version, text)
	return nil
}
