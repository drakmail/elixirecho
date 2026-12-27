package main

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/lists"
	"echo/push/internal/testkit"
)

func TestSettingsFromTheEnvironment(t *testing.T) {
	for name, value := range map[string]string{
		"FOLDER": "/data", "ROLE": "both", "CONTACT": "mailto:a@example.org", "RELAY": " wss://one  wss://two ",
		"PORT": "", "HOST": "",
	} {
		t.Setenv(prefix+name, value)
	}
	a, err := parseServer([]string{"--contact", "mailto:b@example.org"}, runOptions)
	if err != nil {
		t.Fatal(err)
	}
	if a.plain[0] != "/data" || a.one("role") != "both" || a.one("contact") != "mailto:b@example.org" ||
		!slices.Equal(a.all("relay"), []string{"wss://one", "wss://two"}) || a.one("port") != "8761" || a.has("host") {
		t.Errorf("got %+v", a)
	}
	a, err = parseServer([]string{"other", "--relay", "wss://three"}, runOptions)
	if err != nil || a.plain[0] != "other" || !slices.Equal(a.all("relay"), []string{"wss://three"}) {
		t.Errorf("got %+v, %v", a, err)
	}
	// A setting for another command is no mistake.
	if a, err = parseServer(nil, nil); err != nil || a.plain[0] != "/data" || len(a.options) > 0 {
		t.Errorf("got %+v, %v", a, err)
	}
	if _, err := parseServer([]string{"/data", "/more"}, nil); err == nil {
		t.Error("two folders are accepted")
	}
	for _, name := range []string{"ECHO_PUSH_OPERATR", "ECHO_PUSH_GATEWAY", "ECHO_PUSH", "ECHO_PUSHROLE", "echo_push_role"} {
		if _, err := readEnvironment([]string{"HOME=/", name + "=secret"}); err == nil ||
			!strings.Contains(err.Error(), name) || strings.Contains(err.Error(), "secret") {
			t.Errorf("%s: %v", name, err)
		}
	}
}

func TestTheFirstStartMakesTheKeys(t *testing.T) {
	path := filepath.Join(t.TempDir(), "server")
	start := func(options ...string) (string, error) {
		t.Helper()
		a, err := parse(append([]string{path}, options...), []string{"FOLDER"}, runOptions)
		if err != nil {
			t.Fatal(err)
		}
		var out bytes.Buffer
		err = firstStart(&out, path, a)
		return out.String(), err
	}
	const contact = "mailto:a@example.org"
	for _, wrong := range [][]string{
		{}, {"--role", "both"}, {"--operator", "Alpha"}, {"--role", "all", "--operator", "Alpha", "--contact", contact},
		{"--role", "both", "--operator", " Alpha", "--contact", contact}, {"--role", "gateway", "--operator", "Alpha"},
		{"--role", "gateway", "--operator", "Alpha", "--contact", contact, "--host", "localhost"},
	} {
		if text, err := start(wrong...); err == nil || text != "" {
			t.Errorf("%q gives %q, %v", wrong, text, err)
		}
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Errorf("a wrong start leaves something: %v", err)
	}
	right := []string{"--role", "both", "--operator", "Alpha", "--contact", contact}
	// A volume of Docker exists before the first start.
	if err := os.MkdirAll(filepath.Join(path, "lost+found"), 0o700); err != nil {
		t.Fatal(err)
	}
	text, err := start(right...)
	if err != nil || !strings.HasPrefix(text, "NEW KEYS.") {
		t.Fatalf("got %q, %v", text, err)
	}
	requests, err := lists.ReadRequests(text)
	if err != nil || len(requests) != 2 || requests[0].Contact != contact {
		t.Fatalf("%d requests, %v", len(requests), err)
	}
	f, err := openFolder(path)
	if err != nil {
		t.Fatal(err)
	}
	for _, secret := range []string{f.watcher.keys.Secret, f.gateway.keys.Secret, f.gateway.keys.Sign} {
		if strings.Contains(text, secret) {
			t.Error("the log has a secret")
		}
	}

	before := read[common.Keys](t, f.file(watcherFile))
	for _, options := range [][]string{right, {}, {"--operator", "Alpha"}} {
		if text, err := start(options...); err != nil || text != "" {
			t.Errorf("the second start with %q gives %q, %v", options, text, err)
		}
	}
	for _, other := range [][]string{
		{"--role", "both", "--operator", "alpha"}, {"--role", "watcher", "--operator", "Alpha"}, {"--operator", "Beta"},
	} {
		if _, err := start(other...); err == nil || !strings.Contains(err.Error(), "never changed") {
			t.Errorf("%q: %v", other, err)
		}
	}
	if after := read[common.Keys](t, f.file(watcherFile)); after != before {
		t.Error("the keys have changed")
	}

	// The operator can copy both commands of the advice as they are.
	for _, one := range []struct{ folder, contact, command, join, status string }{
		{"", "it's me, a@example.org", "", `echo-push join PATH --contact 'it'\''s me, a@example.org'`, "echo-push status PATH"},
		{"", contact, "sudo echo-push", "sudo echo-push join PATH --contact " + contact, "sudo echo-push status PATH"},
		{"PATH", contact, "docker compose exec server echo-push", "docker compose exec server echo-push join",
			"docker compose exec server echo-push status"},
	} {
		empty := filepath.Join(t.TempDir(), "server")
		place := func(text string) string { return strings.ReplaceAll(text, "PATH", empty) }
		t.Setenv("ECHO_PUSH_FOLDER", place(one.folder))
		t.Setenv("ECHO_PUSH_COMMAND", one.command)
		a, err := parseServer([]string{empty, "--role", "watcher", "--operator", "Alpha", "--contact", one.contact}, runOptions)
		if err != nil {
			t.Fatal(err)
		}
		var out bytes.Buffer
		if err := firstStart(&out, empty, a); err != nil {
			t.Fatal(err)
		}
		for _, want := range []string{"print it again: " + place(one.join) + "\n", "it is doing: " + place(one.status) + "\n"} {
			if !strings.Contains(out.String(), want) {
				t.Errorf("%q is missing in\n%s", want, out.String())
			}
		}
	}

	// The keys are lost, but not the rest.
	for _, name := range []string{watcherFile, gatewayFile} {
		if err := os.Remove(f.file(name)); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := start(right...); err == nil || !strings.Contains(err.Error(), "keys are gone") {
		t.Errorf("got %v", err)
	}
}

// With a lost volume a server gets new keys and joins under the same name. The list shows that the
// name is taken.
func TestAnOperatorNoticesNewKeys(t *testing.T) {
	n := newNetwork(t)
	old, other, fresh := n.create("both", "Alpha"), n.create("gateway", "Beta"), n.create("both", "Alpha")
	n.joins(lists.Join, old)
	n.joins(lists.Join, other)
	list := n.sign(n.key, firstVersions)
	n.start(fresh)
	n.publish(list, list, true)
	problems := strings.Join(fresh.status(time.Now()).Problems, "\n")
	for _, x := range []*role{old.watcher, old.gateway} {
		if !strings.Contains(problems, "with other keys ("+x.keys.Public.ID[:8]+")") {
			t.Errorf("nobody notices the new keys:\n%s", problems)
		}
	}
	n.start(old)
	if problems := old.status(time.Now()).Problems; len(problems) > 0 {
		t.Errorf("problems %q", problems)
	}
}

// testTor does what a server needs from Tor at a start: it opens both ports, answers at one of them
// and ends together with its owner.
func testTor() error {
	folder, owner := filepath.Dir(os.Args[2]), os.Args[6]
	config, err := os.ReadFile(os.Args[2])
	if err != nil {
		return err
	}
	_, rest, _ := strings.Cut(string(config), "\nSocksPort ")
	address, _, _ := strings.Cut(rest, "\n")
	if _, err := net.Listen("tcp4", address); err != nil {
		return err
	}
	port, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return err
	}
	if err := errors.Join(
		os.WriteFile(filepath.Join(folder, "control-cookie"), make([]byte, 32), 0o600),
		os.WriteFile(filepath.Join(folder, "control-port"), []byte("PORT="+port.Addr().String()+"\n"), 0o600),
	); err != nil {
		return err
	}
	go func() {
		for {
			conn, err := port.Accept()
			if err != nil {
				return
			}
			go func() {
				for lines := bufio.NewScanner(conn); lines.Scan(); {
					if strings.HasPrefix(lines.Text(), "GETINFO") {
						io.WriteString(conn, "250-status/bootstrap-phase=NOTICE BOOTSTRAP PROGRESS=100 TAG=done\r\n")
					}
					io.WriteString(conn, "250 OK\r\n")
				}
			}()
		}
	}()
	for owner == strconv.Itoa(os.Getppid()) {
		time.Sleep(100 * time.Millisecond)
	}
	return nil
}

func fakeTor(t *testing.T) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "tor")
	script := "#!/bin/sh\nECHO_TEST_TOR=1 exec " + strconv.Quote(os.Args[0]) + ` "$@"` + "\n"
	if err := os.WriteFile(path, []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestAServerStartsItsOwnTor(t *testing.T) {
	folder := filepath.Join(t.TempDir(), "server")
	socks := "127.0.0.1:" + strconv.Itoa(freePort(t))
	args := []string{
		"run", folder, "--role", "both", "--operator", "Alpha", "--contact", "mailto:tests@example.org",
		"--port", strconv.Itoa(freePort(t)), "--relay", "wss://127.0.0.1:1", "--socks", "socks5://" + socks,
		"--tor", fakeTor(t),
	}
	start := func(signal syscall.Signal) (string, string) {
		t.Helper()
		command := program(t, args...)
		var out, problems locked
		command.Stdout, command.Stderr = &out, &problems
		if err := command.Start(); err != nil {
			t.Fatal(err)
		}
		defer command.Process.Kill()
		testkit.Eventually(t, "a connection of Tor", 20*time.Second, func() bool {
			text, err := call(t, "status", folder)
			return err == nil && strings.Contains(text, "Tor: connected")
		})
		if err := command.Process.Signal(signal); err != nil {
			t.Fatal(err)
		}
		command.Wait()
		return out.String(), problems.String()
	}
	first, problems := start(syscall.SIGTERM)
	if !strings.Contains(first, "NEW KEYS") || !strings.Contains(first, "Tor is connected") || problems != "" {
		t.Errorf("messages:\n%s\n%s", first, problems)
	}
	if conn, err := net.Dial("tcp", socks); err == nil {
		conn.Close()
		t.Error("Tor is still there")
	}
	// After a sudden end the next start waits for the port. The stand-in ends when its owner is gone.
	start(syscall.SIGKILL)
	if err := os.Remove(filepath.Join(folder, statusFile)); err != nil {
		t.Fatal(err)
	}
	second, problems := start(syscall.SIGTERM)
	if strings.Contains(second, "NEW KEYS") || problems != "" {
		t.Errorf("messages:\n%s\n%s", second, problems)
	}

	f, err := openFolder(folder)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(second, fmt.Sprintf("%q: Watcher %s, Gateway %s\n", "Alpha", f.watcher.keys.Public.ID[:8],
		f.gateway.keys.Public.ID[:8])) {
		t.Errorf("the server does not say who it is:\n%s", second)
	}
	for _, wrong := range [][]string{
		{"--tor", folder + "/nothing"}, {"--tor", fakeTor(t), "--socks", "socks5://192.0.2.1:9050"},
		{"--tor", fakeTor(t), "--port", "8762"},
	} {
		ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
		if err := run(ctx, &locked{}, append([]string{"run", folder, "--contact", "mailto:a@example.org"}, wrong...)); err == nil {
			t.Errorf("%q is accepted", wrong)
		}
		cancel()
	}
}
