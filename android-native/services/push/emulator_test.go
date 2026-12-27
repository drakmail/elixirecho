package main

import (
	"bufio"
	"cmp"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"maps"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/gateway"
	"echo/push/internal/testkit"
)

// The server side of PushChainTest.kt. It needs an emulator and the real Google, so only
// android-native/tools/emulator-tests starts it. Both roles run as usual, with throwaway keys, a relay on
// this computer and a proxy instead of Tor. Only the signals to Google leave the computer.

var anyCase = json.MatchCaseInsensitiveNames(true)

// lines is a talk in JSON, one object in each line.
type lines struct {
	name string
	in   *bufio.Reader
	out  io.Writer
}

func (l *lines) send(t *testing.T, value any) {
	t.Helper()
	if _, err := l.out.Write(append(testkit.JSON(t, value), '\n')); err != nil {
		t.Fatalf("%s: %v", l.name, err)
	}
}

func (l *lines) receive(t *testing.T) (fields struct {
	Op     string
	Error  jsontext.Value
	Link   string
	Number string
	Event  jsontext.Value
	Events []jsontext.Value
}) {
	t.Helper()
	line, err := l.in.ReadBytes('\n')
	if err == nil {
		err = json.Unmarshal(line, &fields, anyCase)
	}
	if err != nil || fields.Error != nil {
		t.Fatalf("%s: %v %s", l.name, err, fields.Error)
	}
	return fields
}

// google counts what the real one answers. It never prints an address.
type google struct {
	http.RoundTripper
	statuses chan int
	mu       sync.Mutex
	asked    map[string]bool // addresses of phones
}

func (g *google) RoundTrip(r *http.Request) (*http.Response, error) {
	response, err := g.RoundTripper.RoundTrip(r)
	if err == nil {
		g.mu.Lock()
		g.asked[r.URL.String()] = true
		g.mu.Unlock()
		g.statuses <- response.StatusCode
	}
	return response, err
}

// stage has everybody whom the phone meets: EchoLinux, a relay, both servers and Google.
type stage struct {
	*chain
	listener net.Listener
	conn     net.Conn
	phone    *lines
	desktop  *lines
	google   *google
	boxes    map[string]string // the chats by their envelopes
}

// echoLinux is the path of EchoLinux without windows, see android-native/tools/peer.cpp.
func echoLinux(t *testing.T) string {
	t.Helper()
	path := os.Getenv("ECHO_PUSH_CHAIN")
	if path == "" {
		t.Skip("only for android-native/tools/emulator-tests")
	}
	return path
}

func newStage(t *testing.T, peer string) *stage {
	t.Helper()
	s := &stage{chain: newChain(t), boxes: map[string]string{}, google: &google{
		RoundTripper: gateway.Direct(), statuses: make(chan int, 10), asked: map[string]bool{},
	}}
	command := exec.Command(peer)
	in, err1 := command.StdinPipe()
	out, err2 := command.StdoutPipe()
	if err := errors.Join(err1, err2, command.Start()); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		in.Close()
		command.Wait()
	})
	s.desktop = &lines{"EchoLinux", bufio.NewReader(out), in}
	var err error
	if s.listener, err = net.Listen("tcp", "127.0.0.1:18125"); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.listener.Close() })
	s.transport, s.jitter = s.google, "2"
	s.startGateway(t)
	s.startWatcher(t)
	fmt.Println("Ready on loopback")
	return s
}

func (s *stage) ask(t *testing.T, value any) []jsontext.Value {
	t.Helper()
	s.desktop.send(t, value)
	return s.desktop.receive(t).Events
}

func (s *stage) read(t *testing.T, op string) (jsontext.Value, []jsontext.Value) {
	t.Helper()
	message := s.phone.receive(t)
	if message.Op != op {
		t.Fatalf("the phone says %q instead of %q", message.Op, op)
	}
	return message.Event, message.Events
}

func (s *stage) publish(t *testing.T, value jsontext.Value) (event testkit.Event) {
	t.Helper()
	if err := json.Unmarshal(value, &event); err != nil {
		t.Fatal(err)
	}
	s.hub.Publish(event)
	return event
}

// signal waits for the answer of Google. That the Gateway has accepted a signal says nothing yet.
func (s *stage) signal(t *testing.T, attempts int) {
	t.Helper()
	status := 0
	for range attempts {
		select {
		case status = <-s.google.statuses:
		case <-time.After(26 * time.Second):
			t.Fatal("no HTTP status from FCM")
		}
		fmt.Println("FCM HTTP", status)
		// The Gateway repeats a confirmation for an address that is too new.
		if status != http.StatusNotFound && status != http.StatusGone {
			break
		}
	}
	if status != http.StatusOK && status != http.StatusCreated && status != http.StatusAccepted {
		t.Fatalf("FCM refused Web Push (HTTP %d)", status)
	}
}

// writes lets EchoLinux write to the phone. The relay sends the event twice.
func (s *stage) writes(t *testing.T, text string) jsontext.Value {
	t.Helper()
	message := s.ask(t, testkit.Fields{"op": "send", "text": text})[0]
	s.publish(t, message)
	s.publish(t, message)
	return message
}

// meet waits for the phone, which accepts an invitation of EchoLinux.
func (s *stage) meet(t *testing.T) {
	t.Helper()
	const patience = 3 * time.Minute
	s.listener.(*net.TCPListener).SetDeadline(time.Now().Add(patience))
	conn, err := s.listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	conn.SetDeadline(time.Now().Add(patience))
	s.conn, s.phone = conn, &lines{"Android", bufio.NewReader(conn), conn}
	s.read(t, "hello")
	s.ask(t, testkit.Fields{"op": "tor"})
	s.desktop.send(t, testkit.Fields{"op": "invite"})
	s.phone.send(t, testkit.Fields{
		"catalog": common.Catalog{
			Watchers: []common.Public{s.W.Public}, Gateways: []common.Public{s.G.Public},
		},
		"link": s.desktop.receive(t).Link,
	})
	event, _ := s.read(t, "join")
	s.desktop.send(t, testkit.Fields{"op": "receive", "event": event})
	joined := s.desktop.receive(t)
	s.phone.send(t, testkit.Fields{"code": joined.Number, "event": joined.Events[0]})
	fmt.Println("EchoLinux and Android exchanged signed invitations")
}

// subscribe takes the requests for two chats. Each one asks for a code and returns it.
func (s *stage) subscribe(t *testing.T) {
	t.Helper()
	lease, err1 := s.W.Box(common.RoleWatcher, testkit.LeaseContext)
	address, err2 := s.G.Box(common.RoleGateway, testkit.DeliveryContext)
	if err := errors.Join(err1, err2); err != nil {
		t.Fatal(err)
	}
	for len(s.boxes) < 2 {
		event, _ := s.read(t, "register")
		content := s.publish(t, event).Content
		clear, err := lease.Open(content[len(testkit.Prefix):])
		if err != nil {
			t.Fatal(err)
		}
		var asked struct {
			Code, Tag, Box string
		}
		if err := json.Unmarshal(clear, &asked, anyCase); err != nil {
			t.Fatal(err)
		}
		if asked.Code == "" {
			s.signal(t, 2)
		} else {
			testkit.Eventually(t, "the chat at the relay", 10*time.Second, func() bool {
				return s.hub.Observed(asked.Tag)
			})
			s.boxes[asked.Box] = asked.Tag
		}
		s.phone.send(t, testkit.Fields{"asked": asked.Code == "", "confirmed": len(s.boxes)})
	}
	fmt.Println("Google delivered both confirmation codes")
	endpoints := map[string]bool{}
	for box := range s.boxes {
		clear, err := address.Open(box)
		if err != nil {
			t.Fatal(err)
		}
		var sub struct {
			Endpoint, Auth, P256dh, Gateway string
			Expires                         int64
		}
		if err := json.Unmarshal(clear, &sub, anyCase, json.RejectUnknownMembers(true)); err != nil {
			t.Fatal(err)
		}
		endpoints[sub.Endpoint] = true
	}
	if len(endpoints) != 1 {
		t.Fatalf("%d addresses", len(endpoints))
	}
	s.read(t, "watch")
	time.Sleep(2 * time.Second) // the new subscriptions of the Watcher are live now
	t.Cleanup(func() {
		s.google.mu.Lock()
		defer s.google.mu.Unlock()
		if !maps.Equal(s.google.asked, endpoints) {
			t.Errorf("Google was asked for %d addresses, and not only for that of the phone", len(s.google.asked))
		}
		select {
		case status := <-s.google.statuses:
			t.Errorf("one more request to Google, HTTP %d", status)
		default:
		}
	})
}

func TestAndroidChain(t *testing.T) {
	s := newStage(t, echoLinux(t))
	s.meet(t)
	s.subscribe(t)
	message := s.writes(t, "С компьютера")
	s.signal(t, 1)
	s.phone.send(t, testkit.Fields{"queued": true, "event": message})
	fmt.Println("Two distinct grants, one endpoint. One event delivered after deduplication")
	_, drops := s.read(t, "revoke")
	for _, drop := range drops {
		s.publish(t, drop)
	}
	testkit.Eventually(t, "the end of both subscriptions", 10*time.Second, func() bool {
		return !slices.ContainsFunc(slices.Collect(maps.Values(s.boxes)), s.hub.Observed)
	})
	s.phone.send(t, testkit.Fields{"empty": true})
	fmt.Println("Generic Android notification displayed. Both leases revoked")
}

// TestAndroidDoze sends the first signal to a phone that sleeps, without a process of Echo.
func TestAndroidDoze(t *testing.T) { doze(t, false) }

// TestAndroidPushDoze sends one signal while Echo is open, and the next one for the same
// subscription when the phone sleeps.
func TestAndroidPushDoze(t *testing.T) { doze(t, true) }

func doze(t *testing.T, awakeFirst bool) {
	peer := echoLinux(t)
	e, err := newEmulator()
	if err != nil {
		t.Fatal(err)
	}
	s := newStage(t, peer)
	t.Cleanup(func() {
		for _, args := range [][]string{
			{"shell", "dumpsys", "deviceidle", "unforce"}, {"shell", "dumpsys", "battery", "reset"},
			{"shell", "input", "keyevent", "KEYCODE_WAKEUP"}, {"shell", "wm", "dismiss-keyguard"},
			{"reverse", "--remove", "tcp:18125"},
		} {
			if _, err := e.adb(args...); err != nil {
				t.Error(err)
			}
		}
		if err := e.instrument("DropDozeFixture"); err != nil {
			t.Error(err)
		}
	})
	e.must(t, "reverse", "tcp:18125", "tcp:18125")
	e.shell(t, "pm", "grant", testPackage, "android.permission.POST_NOTIFICATIONS")
	parked := make(chan struct{})
	go func() {
		defer close(parked)
		if err := e.instrument("PushChainTest"); err != nil {
			t.Error(err)
			s.listener.Close() // nobody will come
		}
	}()
	t.Cleanup(func() {
		if s.conn != nil {
			s.conn.Close()
		}
		<-parked
	})

	s.meet(t)
	s.subscribe(t)
	if awakeFirst {
		message := s.writes(t, "С компьютера")
		s.signal(t, 1)
		s.phone.send(t, testkit.Fields{"queued": true, "event": message})
		s.read(t, "standby")
		fmt.Println("First signal displayed with Echo open")
		// The next signal needs no new registration at Google, only the usual pause of the Gateway.
		time.Sleep(13 * time.Second)
	}
	s.phone.send(t, testkit.Fields{"park": true})
	select {
	case <-parked:
	case <-time.After(15 * time.Second):
		t.Fatal("the test on the phone does not end")
	}
	if t.Failed() {
		t.FailNow()
	}
	e.sleep(t)
	begin := time.Now()
	s.writes(t, "Пока телефон спит")
	s.signal(t, 1)
	for time.Since(begin) < time.Minute {
		if e.notified(t) {
			fmt.Printf("Notification received in %.1f seconds\n", time.Since(begin).Seconds())
			return
		}
		time.Sleep(500 * time.Millisecond)
	}
	fmt.Printf("No notification in 60 seconds. Echo process running: %v\n", e.running())
	e.shell(t, "dumpsys", "deviceidle", "unforce")
	e.shell(t, "input", "keyevent", "KEYCODE_WAKEUP")
	for range 20 {
		if e.notified(t) {
			t.Fatal("the signal arrived only after waking the emulator")
		}
		time.Sleep(500 * time.Millisecond)
	}
	t.Fatal("FCM accepted the signal, but no notification appeared")
}

const (
	testPackage   = "cloud.aiomi.echo.dev"
	testNamespace = "org.echolinux.android"
)

// emulator is a disposable Android. These tests kill the app and change the settings of the power,
// so they refuse everything else.
type emulator struct{ serial, port string }

func newEmulator() (*emulator, error) {
	e := &emulator{os.Getenv("ANDROID_SERIAL"), cmp.Or(os.Getenv("ANDROID_ADB_SERVER_PORT"), "5037")}
	if !regexp.MustCompile(`^emulator-[0-9]+$`).MatchString(e.serial) {
		return nil, fmt.Errorf("ANDROID_SERIAL must be the serial of the test AVD, like emulator-5554, not %q", e.serial)
	}
	for _, one := range []struct {
		args []string
		want string
	}{{[]string{"shell", "getprop", "ro.kernel.qemu"}, "1"}, {[]string{"get-serialno"}, e.serial}} {
		if text, err := e.adb(one.args...); err != nil {
			return nil, err
		} else if text != one.want {
			return nil, fmt.Errorf("%s is not an emulator", e.serial)
		}
	}
	return e, nil
}

func (e *emulator) adb(args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 100*time.Second)
	defer cancel()
	text, err := exec.CommandContext(ctx, "adb", slices.Concat([]string{"-P", e.port, "-s", e.serial}, args)...).CombinedOutput()
	if err != nil {
		err = fmt.Errorf("adb %s: %w", strings.Join(args, " "), err)
	}
	return strings.TrimSpace(string(text)), err
}

func (e *emulator) must(t *testing.T, args ...string) string {
	t.Helper()
	text, err := e.adb(args...)
	if err != nil {
		t.Fatalf("%v: %.200s", err, text)
	}
	return text
}

func (e *emulator) shell(t *testing.T, args ...string) string {
	t.Helper()
	return e.must(t, slices.Concat([]string{"shell"}, args)...)
}

// instrument runs one class of the tests on the emulator.
func (e *emulator) instrument(name string) error {
	text, err := e.adb("shell", "am", "instrument", "-w", "-r", "-e", "pushChain", "1", "-e", "doze", "1",
		"-e", "class", testNamespace+"."+name, testPackage+".test/androidx.test.runner.AndroidJUnitRunner")
	if err != nil {
		return err
	}
	if !strings.Contains(text, "OK (1 test)") {
		at := regexp.MustCompile(`at org\.echolinux\.android\.\S+\((\w+\.kt:\d+)\)`).FindAllString(text, 3)
		return fmt.Errorf("%s failed %s", name, strings.Join(at, ", "))
	}
	return nil
}

// running looks for the process of Echo. The command fails if there is none.
func (e *emulator) running() bool {
	text, _ := e.adb("shell", "pidof", testPackage)
	return text != ""
}

func (e *emulator) notified(t *testing.T) bool {
	t.Helper()
	return strings.Contains(e.shell(t, "cmd", "notification", "list"), "|"+testPackage+"|210|")
}

// sleep ends Echo like the system does it, turns the screen off and starts the deepest sleep.
func (e *emulator) sleep(t *testing.T) {
	t.Helper()
	e.shell(t, "input", "keyevent", "KEYCODE_HOME")
	e.shell(t, "dumpsys", "battery", "unplug")
	e.shell(t, "input", "keyevent", "KEYCODE_SLEEP")
	for range 12 {
		e.shell(t, "am", "kill", testPackage)
		time.Sleep(450 * time.Millisecond)
		if !e.running() {
			break
		}
	}
	if e.running() {
		t.Fatal("Echo does not stop in the background")
	}
	if strings.Contains(e.shell(t, "cmd", "notification", "list"), testPackage) {
		t.Fatal("there is an old notification")
	}
	e.shell(t, "dumpsys", "deviceidle", "force-idle", "deep")
	if state := e.shell(t, "dumpsys", "deviceidle", "get", "deep"); state != "IDLE" {
		t.Fatalf("the emulator does not sleep, it is %s", state)
	}
	if e.running() {
		t.Fatal("Echo has started again")
	}
	fmt.Println("No Echo process. Screen off. Device in deep IDLE.")
}

// A phone that somebody uses must be safe from a slip of the pen.
func TestOnlyADisposableEmulatorIsUsed(t *testing.T) {
	folder := t.TempDir()
	log := filepath.Join(folder, "log")
	adb := `#!/bin/sh
echo "$*" >> "$ECHO_TEST_ADB_LOG"
case "$*" in *getprop*) echo "$ECHO_TEST_QEMU";; *get-serialno) echo "$ECHO_TEST_SERIAL";; esac
`
	if err := os.WriteFile(filepath.Join(folder, "adb"), []byte(adb), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", folder+":"+os.Getenv("PATH"))
	t.Setenv("ECHO_TEST_ADB_LOG", log)
	for _, one := range []struct {
		serial, qemu, name string
		asked              int // commands for adb
	}{
		{"", "1", "", 0}, {"R58M12ABCDE", "1", "R58M12ABCDE", 0}, {"192.168.0.7:5555", "1", "", 0},
		{"emulator-5554 ", "1", "emulator-5554", 0}, {"emulator-", "1", "emulator-", 0},
		{"emulator-5554", "", "emulator-5554", 1}, {"emulator-5554", "0", "emulator-5554", 1},
		{"emulator-5554", "1", "R58M12ABCDE", 2},
	} {
		t.Setenv("ANDROID_SERIAL", one.serial)
		t.Setenv("ECHO_TEST_QEMU", one.qemu)
		t.Setenv("ECHO_TEST_SERIAL", one.name)
		os.Remove(log)
		if _, err := newEmulator(); err == nil {
			t.Errorf("%+v is accepted", one)
		}
		text, _ := os.ReadFile(log)
		if asked := strings.Count(string(text), "\n"); asked != one.asked {
			t.Errorf("%+v: %d commands\n%s", one, asked, text)
		}
	}
	t.Setenv("ECHO_TEST_SERIAL", "emulator-5554")
	if _, err := newEmulator(); err != nil {
		t.Error(err)
	}
}
