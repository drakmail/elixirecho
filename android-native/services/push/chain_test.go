package main

import (
	"bufio"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/gateway"
	"echo/push/internal/testkit"
)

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

// counted reports what Google answers, without any data of the subscription.
type counted struct {
	http.RoundTripper
	statuses chan int
}

func (c counted) RoundTrip(r *http.Request) (*http.Response, error) {
	response, err := c.RoundTripper.RoundTrip(r)
	if err == nil {
		c.statuses <- response.StatusCode
	}
	return response, err
}

// TestAndroidChain is the server side of PushChainTest.kt, like ../chain_test.py. It talks to one
// emulator and to the real Google, so only android/tools/emulator-tests starts it. Both roles run
// as usual, with a relay on this computer and a proxy instead of Tor.
func TestAndroidChain(t *testing.T) {
	peer := os.Getenv("ECHO_PUSH_CHAIN")
	if peer == "" {
		t.Skip("only for android/tools/emulator-tests push")
	}
	listener, err := net.Listen("tcp", "127.0.0.1:18125")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	fmt.Println("Ready on loopback")
	listener.(*net.TCPListener).SetDeadline(time.Now().Add(3 * time.Minute))
	conn, err := listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(3 * time.Minute))
	phone := &lines{"Android", bufio.NewReader(conn), conn}

	command := exec.Command(peer)
	in, err1 := command.StdinPipe()
	out, err2 := command.StdoutPipe()
	if err := errors.Join(err1, err2, command.Start()); err != nil {
		t.Fatal(err)
	}
	defer func() {
		in.Close()
		command.Wait()
	}()
	desktop := &lines{"EchoLinux", bufio.NewReader(out), in}
	ask := func(value any) []jsontext.Value {
		t.Helper()
		desktop.send(t, value)
		return desktop.receive(t).Events
	}
	read := func(op string) (jsontext.Value, []jsontext.Value) {
		t.Helper()
		message := phone.receive(t)
		if message.Op != op {
			t.Fatalf("the phone says %q instead of %q", message.Op, op)
		}
		return message.Event, message.Events
	}

	c := newChain(t)
	read("hello")
	ask(testkit.Fields{"op": "tor"})
	desktop.send(t, testkit.Fields{"op": "invite"})
	phone.send(t, testkit.Fields{
		"catalog": common.Catalog{
			Watchers: []common.Public{c.W.Public}, Gateways: []common.Public{c.G.Public},
		},
		"link": desktop.receive(t).Link,
	})
	event, _ := read("join")
	desktop.send(t, testkit.Fields{"op": "receive", "event": event})
	joined := desktop.receive(t)
	phone.send(t, testkit.Fields{"code": joined.Number, "event": joined.Events[0]})
	fmt.Println("EchoLinux and Android exchanged signed invitations")

	statuses := make(chan int, 10)
	c.transport = counted{gateway.Direct(), statuses}
	c.jitter = "2"
	c.startGateway(t, "Go")
	c.startWatcher(t, "Go")
	google := func(attempts int) {
		t.Helper()
		status := 0
		for range attempts {
			select {
			case status = <-statuses:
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
	publish := func(value jsontext.Value) (event testkit.Event) {
		t.Helper()
		if err := json.Unmarshal(value, &event); err != nil {
			t.Fatal(err)
		}
		c.hub.Publish(event)
		return event
	}
	lease, err1 := c.W.Box(common.RoleWatcher, testkit.LeaseContext)
	address, err2 := c.G.Box(common.RoleGateway, testkit.DeliveryContext)
	if err := errors.Join(err1, err2); err != nil {
		t.Fatal(err)
	}

	// Two chats. Each one asks for a code and returns it.
	boxes := map[string]string{}
	for len(boxes) < 2 {
		event, _ := read("register")
		content := publish(event).Content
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
			google(2)
		} else {
			testkit.Eventually(t, "the chat at the relay", 10*time.Second, func() bool {
				return c.hub.Observed(asked.Tag)
			})
			boxes[asked.Box] = asked.Tag
		}
		phone.send(t, testkit.Fields{"asked": asked.Code == "", "confirmed": len(boxes)})
	}
	fmt.Println("Google delivered both confirmation codes")
	endpoints := map[string]bool{}
	for box := range boxes {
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
	read("watch")
	time.Sleep(2 * time.Second) // the new subscriptions of the Watcher are live now
	message := ask(testkit.Fields{"op": "send", "text": "С компьютера"})[0]
	publish(message)
	publish(message)
	google(1)
	phone.send(t, testkit.Fields{"queued": true, "event": message})
	fmt.Println("Two distinct grants, one endpoint. One event delivered after deduplication")
	_, drops := read("revoke")
	for _, drop := range drops {
		publish(drop)
	}
	testkit.Eventually(t, "the end of both subscriptions", 10*time.Second, func() bool {
		for _, tag := range boxes {
			if c.hub.Observed(tag) {
				return false
			}
		}
		return true
	})
	phone.send(t, testkit.Fields{"empty": true})
	select {
	case status := <-statuses:
		t.Errorf("one more request to Google, HTTP %d", status)
	default:
	}
	fmt.Println("Generic Android notification displayed. Both leases revoked")
}
