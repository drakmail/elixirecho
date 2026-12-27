package tor

import (
	"context"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"echo/push/internal/testkit"
)

// log remembers what the operator would read.
type log struct {
	mu    sync.Mutex
	lines []string
}

func (l *log) say(line string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.lines = append(l.lines, line)
}

func (l *log) all() []string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return slices.Clone(l.lines)
}

// script is a program that takes the place of Tor.
func script(t *testing.T, text string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "tor")
	must(t, os.WriteFile(path, []byte("#!/bin/sh\n"+text), 0o700))
	return path
}

func TestTorStartsAgainAndEndsWithTheServer(t *testing.T) {
	folder := t.TempDir()
	files, err := Open(folder, Settings{Socks: socks})
	must(t, err)
	must(t, os.WriteFile(filepath.Join(folder, "control-port"), []byte("PORT=127.0.0.1:1\n"), 0o600))
	must(t, os.WriteFile(filepath.Join(folder, "control-cookie"), make([]byte, 32), 0o600))
	// The first start fails, the second one works until it is told to stop.
	program := script(t, `cd "$(dirname "$2")" || exit 9
echo "$*" >> starts
[ -e control-port -o -e control-cookie ] && echo "the old port is still there"
if [ ! -e failed ]; then
	touch failed
	echo "Dec 27 12:00:00.000 [notice] Tor 0.4.9.18 opening log file."
	echo "Dec 27 12:00:00.000 [err] Reading config failed"
	exit 1
fi
trap 'echo stopped > stopped; exit 0' TERM
echo running > running
while :; do sleep 0.05; done
`)
	ctx, stop := context.WithCancel(t.Context())
	var heard log
	ended := make(chan error, 1)
	go func() { ended <- files.Run(ctx, program, heard.say) }()
	testkit.Eventually(t, "the second start", 20*time.Second, func() bool {
		_, err := os.Stat(filepath.Join(folder, "running"))
		return err == nil
	})
	stop()
	must(t, <-ended)
	if text(t, folder, "stopped") != "stopped\n" {
		t.Error("Tor does not end in its own way")
	}
	want := []string{"Tor: Reading config failed", "Tor has ended with exit status 1. It starts again in 1s"}
	if got := heard.all(); !slices.Equal(got, want) {
		t.Errorf("messages %q", got)
	}
	line := fmt.Sprintf("-f %s --defaults-torrc %s __OwningControllerProcess %d\n", files.Config(),
		filepath.Join(folder, "no-defaults"), os.Getpid())
	if got := text(t, folder, "starts"); got != line+line {
		t.Errorf("started with\n%s", got)
	}
}

func TestAPortThatIsTaken(t *testing.T) {
	usual := farewell
	defer func() { farewell = usual }()
	other, err := net.Listen("tcp4", "127.0.0.1:0")
	must(t, err)
	files, err := Open(t.TempDir(), Settings{Socks: "socks5://" + other.Addr().String()})
	must(t, err)
	farewell = 0
	if err := files.Vacant(t.Context()); err == nil || !strings.Contains(err.Error(), "taken by another program") {
		t.Errorf("got %v", err)
	}
	// The Tor of the last start needs a moment to end.
	farewell = 20 * time.Second
	time.AfterFunc(500*time.Millisecond, func() { other.Close() })
	must(t, files.Vacant(t.Context()))
}

func TestProgress(t *testing.T) {
	folder := t.TempDir()
	files, err := Open(folder, Settings{Socks: socks})
	must(t, err)
	if _, err := files.Progress(t.Context()); err == nil || !strings.Contains(err.Error(), "not running") {
		t.Errorf("got %v", err)
	}
	answer := func(percent int) string {
		return "250-status/bootstrap-phase=NOTICE BOOTSTRAP PROGRESS=" + strconv.Itoa(percent) +
			" TAG=x SUMMARY=\"X\"\r\n250 OK"
	}
	first := control(t, folder, "250 OK", answer(45), answer(100))
	for _, want := range []int{45, 100} {
		if got, err := files.Progress(t.Context()); err != nil || got != want {
			t.Errorf("%d%%, not %d%%, %v", got, want, err)
		}
	}
	if len(first) != 3 {
		t.Errorf("%d commands, but one connection is enough", len(first))
	}
	// Another Tor has another port. The connection to the old one is gone.
	control(t, folder, "250 OK", answer(5), "250 OK", answer(10))
	if got, err := files.Progress(t.Context()); err != nil || got != 5 {
		t.Errorf("%d%%, %v", got, err)
	}
	for _, wrong := range []string{"250 OK", "250-", "", "250 status/bootstrap-phase=NOTICE BOOTSTRAP PROGRESS=1000 TAG=x"} {
		control(t, folder, "250 OK", wrong)
		files.wire = nil
		if got, err := files.Progress(t.Context()); err == nil {
			t.Errorf("%q means %d%%", wrong, got)
		}
	}
}

func TestTorHearsThatThereIsOnlyIPv6(t *testing.T) {
	usual := onlyIPv6
	defer func() { onlyIPv6 = usual }()
	files, err := Open(t.TempDir(), Settings{Socks: socks})
	must(t, err)
	files.stale = false
	for _, only := range []bool{true, false} {
		onlyIPv6 = func() bool { return only }
		if err := files.Reload(t.Context()); err == nil {
			t.Error("Tor does not have to read its new settings")
		}
		if got := strings.Contains(text(t, files.Config()), "\nClientUseIPv4 0\n"); got != only {
			t.Errorf("without IPv4 %v, but it is %v", got, only)
		}
		files.stale = false
	}
	must(t, files.Reload(t.Context()))
}

func TestWarningsOfTor(t *testing.T) {
	var heard log
	v := newVoice(heard.say)
	now := time.Duration(0)
	v.now = func() time.Duration { return now }
	_, host := onion(t)
	const stamp = "Dec 27 12:00:00.000 "
	for _, line := range []string{
		stamp + "[notice] Bootstrapped 100% (done): Done",
		stamp + "[warn] Failed 3 times at 192.0.2.7:9001 and [2001:db8::7]:443",
		stamp + "[warn] Failed 4 times at 192.0.2.8:9001 and [2001:db8::8]:443",
		stamp + "[warn] No way to " + host + " or $" + strings.Repeat("0A", 20) + "~relay",
		stamp + "[warn] Tor 0.4.9.18 at 127.0.0.1:8762 since 12:00:01",
		"tor: error while loading shared libraries: \x1b[1mlibevent",
		"",
	} {
		fmt.Fprintln(v, line)
	}
	want := []string{
		"Tor: Failed 3 times at [hidden]:9001 and [[hidden]]:443",
		"Tor: No way to [hidden] or [hidden]",
		"Tor: Tor 0.4.9.18 at 127.0.0.1:8762 since 12:00:01",
		"Tor: tor: error while loading shared libraries: [1mlibevent",
	}
	if got := heard.all(); !slices.Equal(got, want) {
		t.Errorf("got\n%s", strings.Join(got, "\n"))
	}
	heard.lines = nil
	now = repeatAfter
	fmt.Fprint(v, stamp, "[warn] Failed 9 times at 192.0.2.7:9001 ", "and [2001:db8::7]:443", "\n")
	if got := heard.all(); len(got) != 1 || !strings.HasSuffix(got[0], "(2 times since the last message)") {
		t.Errorf("got %q", got)
	}
	// Whatever Tor does, the log of the server stays short.
	heard.lines = nil
	for i := range 1000 {
		fmt.Fprintf(v, "%s[warn] %s\n", stamp, strings.Repeat(string(rune('a'+i%26)), 1+i))
	}
	if got := heard.all(); len(got) > 20 || len(v.said) > maxWarnings || len(got[len(got)-1]) > maxLine+20 {
		t.Errorf("%d messages, %d are remembered", len(got), len(v.said))
	}
}

func FuzzWarnings(f *testing.F) {
	f.Add("Dec 27 12:00:00.000 [warn] Failed at 192.0.2.7:9001", "\n[2001:db8::7]:443\n")
	f.Add("error\n", "x\r\n\x00")
	f.Add("1\x00.0.0.0", "A")
	f.Fuzz(func(t *testing.T, one, two string) {
		var heard log
		v := newVoice(heard.say)
		for range 3 {
			for _, part := range []string{one, two, "\n"} {
				if n, err := v.Write([]byte(part)); n != len(part) || err != nil {
					t.Fatalf("%d bytes, %v", n, err)
				}
			}
		}
		for _, line := range heard.all() {
			if strings.ContainsAny(line, "\r\n\x00\x1b") || onionName.MatchString(line) || fingerprint.MatchString(line) {
				t.Errorf("the log has %q", line)
			}
			if discreet(line) != line {
				t.Errorf("an address is left in %q", line)
			}
		}
		if len(heard.all()) > 20 {
			t.Error("too many messages")
		}
	})
}
