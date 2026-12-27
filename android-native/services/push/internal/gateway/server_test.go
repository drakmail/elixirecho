package gateway

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net/http"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/golden"
	"echo/push/internal/testkit"
)

type site struct {
	t      *testing.T
	server *Server
	pipes  *testkit.Pipes
	client *http.Client
}

func newSite(t *testing.T, g *Gateway, watchers map[string]string) *site {
	t.Helper()
	server, err := NewServer(g, watchers)
	if err != nil {
		t.Fatal(err)
	}
	s := &site{t: t, server: server, pipes: testkit.NewPipes()}
	s.client = &http.Client{
		Transport:     &http.Transport{DialContext: s.pipes.Dial},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	ended := make(chan error, 1)
	go func() { ended <- server.Serve(s.pipes) }()
	t.Cleanup(func() {
		s.client.CloseIdleConnections()
		if err := server.Shutdown(context.Background()); err != nil {
			t.Error(err)
		}
		if err := <-ended; err != nil {
			t.Error(err)
		}
	})
	return s
}

// ask returns the status and Retry-After.
func (s *site) ask(method, path, body string, headers map[string]string) string {
	s.t.Helper()
	request, err := http.NewRequest(method, "http://gateway"+path, strings.NewReader(body))
	if err != nil {
		s.t.Fatal(err)
	}
	for name, value := range headers {
		request.Header[name] = []string{value}
	}
	reply, err := s.client.Do(request)
	if err != nil {
		s.t.Fatal(err)
	}
	defer reply.Body.Close()
	text, err := io.ReadAll(reply.Body)
	if err != nil || len(text) > 0 {
		s.t.Errorf("a body of %d bytes, %v", len(text), err)
	}
	return strings.TrimSpace(fmt.Sprint(reply.StatusCode, " ", reply.Header.Get("Retry-After")))
}

func TestGoldenHTTP(t *testing.T) {
	file := golden.Load(t)
	at(t, file.Now, func(t *testing.T) {
		var access common.Access
		file.Read(t, file.Keys.AccessPublic, &access)
		g, err := New(goldenKeys(t, file),
			func(context.Context, *Subscription, string) error { return nil }, 0, Capacity)
		if err != nil {
			t.Fatal(err)
		}
		defer g.Close()
		s := newSite(t, g, map[string]string{access.Token: "one"})
		var want [][2]any
		file.Read(t, file.HTTP.Result, &want)
		step := 0
		for _, value := range file.HTTP.Cases {
			c := struct {
				Method, Path, Body string
				Headers            map[string]string
				Times              int
			}{Times: 1}
			file.Read(t, value, &c)
			for range c.Times {
				expected := fmt.Sprint(want[step][0])
				if after := want[step][1]; after != nil {
					expected += " " + after.(string)
				}
				if got := s.ask(c.Method, c.Path, c.Body, c.Headers); got != expected {
					t.Errorf("request %d, %.300s: %s, want %s", step, value, got, expected)
				}
				step++
			}
		}
		if step != len(want) || step < 400 {
			t.Errorf("%d answers of %d", step, len(want))
		}
	})
}

type visitor struct {
	private, public common.Access
}

func newVisitor(t *testing.T) visitor {
	t.Helper()
	private, public, err := common.NewAccess()
	if err != nil {
		t.Fatal(err)
	}
	return visitor{private, public}
}

func (v visitor) headers() map[string]string {
	return map[string]string{
		"Authorization": "Bearer " + v.private.Token, "Content-Type": "application/json",
	}
}

func TestRejectRedirectsTokensAndMetadata(t *testing.T) {
	x := newWorld(t, 0, 100)
	v := newVisitor(t)
	s := newSite(t, x.g, map[string]string{v.public.Token: "one"})
	bad := []any{
		[]string{x.box},
		fields{"box": x.box, "tag": strings.Repeat("a", 32)},
		fields{"box": x.box, "code": "short"},
		fields{"box": x.box, "code": nil},
		fields{"box": "bad"},
		fields{"box": x.Grant(t, fields{"auth": "AA"})},
		fields{"box": x.Grant(t, fields{"gateway": x.W.Public.ID})},
		fields{"box": x.Grant(t, fields{"expires": time.Now().Unix() - 1})},
	}
	for _, endpoint := range []string{
		"http://fcm.googleapis.com/wp/test",
		"https://127.0.0.1/wp/a",
		"https://fcm.googleapis.com@example.net/wp/test",
		"https://fcm.googleapis.com/wp/a?x=1",
		"https://fcm.googleapis.com/wp/../test",
	} {
		bad = append(bad, fields{"box": x.Grant(t, fields{"endpoint": endpoint})})
	}
	for _, value := range bad {
		body := string(testkit.JSON(t, value))
		if got := s.ask("POST", "/v2/push", body, v.headers()); got != "400" {
			t.Errorf("%.200s: %s", body, got)
		}
	}
	if x.google.count() > 0 {
		t.Error("Google was asked")
	}
}

func TestOnlyKnownWatchersReachTheGateway(t *testing.T) {
	simulated(t, 0, 100, func(x *world) {
		one, two := newVisitor(x.t), newVisitor(x.t)
		s := newSite(x.t, x.g, map[string]string{one.public.Token: "0", two.public.Token: "1"})
		post := func(v visitor, value any) string {
			x.t.Helper()
			return s.ask("POST", "/v2/push", string(testkit.JSON(x.t, value)), v.headers())
		}
		signal := fields{"box": x.box}
		token := one.private.Token
		for _, wrong := range []string{
			"", "Bearer", "Bearer x", strings.ToLower("Bearer " + token), "Basic " + token,
		} {
			headers := map[string]string{"Authorization": wrong, "Content-Type": "application/json"}
			if got := s.ask("POST", "/v2/push", string(testkit.JSON(x.t, signal)), headers); got != "401" {
				x.t.Errorf("%q: %s", wrong, got)
			}
		}
		x.stats(Stats{})
		// Each Watcher has its own limit for confirmations and for requests. No time passes here.
		code := fields{"box": x.box, "code": someCode}
		for i := range 301 {
			want := "202"
			if i == 300 {
				want = "429 30"
			}
			if got := post(one, code); got != want {
				x.t.Fatalf("confirmation %d: %s", i, got)
			}
		}
		if got := post(one, signal); got != "202" {
			x.t.Error(got)
		}
		if got := post(two, code); got != "202" {
			x.t.Error(got)
		}
		x.sent(33) // 32 codes for one phone, one signal
		for range 500 - 302 {
			post(one, []int{})
		}
		if got := post(one, []int{}); got != "429 5" {
			x.t.Error(got)
		}
		if got := post(two, []int{}); got != "400" {
			x.t.Error(got)
		}
	})
}

// The tests below are not in testdata/behaviour.tsv.

func TestStrangersAreRejectedBeforeTheirBody(t *testing.T) {
	simulated(t, 0, 10, func(x *world) {
		v := newVisitor(x.t)
		s := newSite(x.t, x.g, map[string]string{v.public.Token: "one"})
		conn, err := s.pipes.Dial(x.t.Context(), "", "")
		if err != nil {
			x.t.Fatal(err)
		}
		defer conn.Close()
		started := time.Now()
		// The body never comes.
		fmt.Fprint(conn, "POST /v2/push HTTP/1.1\r\nHost: gateway\r\nContent-Length: 8000\r\n\r\n")
		reply, err := http.ReadResponse(bufio.NewReader(conn), nil)
		if err != nil || reply.StatusCode != 401 {
			x.t.Fatalf("%v, %v", reply, err)
		}
		if passed := time.Since(started); passed > 0 {
			x.t.Errorf("answered after %v", passed)
		}
	})
}

func TestIdleAndSlowStrangersCannotBlockAWatcher(t *testing.T) {
	simulated(t, 0, 10, func(x *world) {
		v := newVisitor(x.t)
		s := newSite(x.t, x.g, map[string]string{v.public.Token: "one"})
		post := func() string {
			return s.ask("POST", "/v2/push", string(testkit.JSON(x.t, fields{"box": x.box})), v.headers())
		}
		if got := post(); got != "202" {
			x.t.Fatal(got)
		}
		for range 3 * maxStrangers {
			conn, err := s.pipes.Dial(x.t.Context(), "", "")
			if err != nil {
				x.t.Fatal(err)
			}
			defer conn.Close()
			fmt.Fprint(conn, "POST /v2/push HT")
		}
		synctest.Wait()
		s.server.mu.Lock()
		strangers, own := len(s.server.strangers), len(s.server.customers[v.public.Token].connections)
		s.server.mu.Unlock()
		if strangers > maxStrangers || own != 1 {
			x.t.Errorf("%d strangers and %d own connections", strangers, own)
		}
		// An open connection still works, and so does a new one.
		if got := post(); got != "202" {
			x.t.Error(got)
		}
		s.client.CloseIdleConnections()
		if got := post(); got != "202" {
			x.t.Error(got)
		}
		// Unfinished requests do not stay for long: 10 seconds, and here the server also waits for
		// someone to read its answer, because a pipe has no buffer.
		time.Sleep(41 * time.Second)
		synctest.Wait()
		s.server.mu.Lock()
		strangers = len(s.server.strangers)
		s.server.mu.Unlock()
		if strangers > 0 {
			x.t.Errorf("%d strangers are still here", strangers)
		}
	})
}

func TestOneWatcherCannotTakeAllConnections(t *testing.T) {
	simulated(t, 0, 10, func(x *world) {
		one, two := newVisitor(x.t), newVisitor(x.t)
		s := newSite(x.t, x.g, map[string]string{one.public.Token: "0", two.public.Token: "1"})
		body := string(testkit.JSON(x.t, fields{"box": x.box}))
		statuses := map[int]int{}
		for range maxOwn + 10 {
			conn, err := s.pipes.Dial(x.t.Context(), "", "")
			if err != nil {
				x.t.Fatal(err)
			}
			defer conn.Close()
			go fmt.Fprintf(conn, "POST /v2/push HTTP/1.1\r\nHost: gateway\r\nAuthorization: Bearer %s\r\n"+
				"Content-Type: application/json\r\nContent-Length: %d\r\n\r\n%s",
				one.private.Token, len(body), body)
			reply, err := http.ReadResponse(bufio.NewReader(conn), nil)
			if err != nil {
				x.t.Fatal(err)
			}
			statuses[reply.StatusCode]++
		}
		if statuses[202] != maxOwn || statuses[429] != 10 {
			x.t.Errorf("answers %v", statuses)
		}
		if got := s.ask("POST", "/v2/push", body, two.headers()); got != "202" {
			x.t.Error(got)
		}
	})
}

func TestServerNeedsDifferentWatchers(t *testing.T) {
	x := newWorld(t, 0, 10)
	one, two := newVisitor(t).public.Token, newVisitor(t).public.Token
	for _, wrong := range []map[string]string{
		nil, {"short": "one"}, {strings.ToUpper(one): "one"}, {one: "same", two: "same"},
	} {
		if _, err := NewServer(x.g, wrong); err == nil {
			t.Errorf("%v is accepted", wrong)
		}
	}
}

func TestWatchersChangeWhileTheServerRuns(t *testing.T) {
	simulated(t, 0, 10, func(x *world) {
		one, two, three := newVisitor(x.t), newVisitor(x.t), newVisitor(x.t)
		s := newSite(x.t, x.g, map[string]string{one.public.Token: "1", two.public.Token: "2"})
		ask := func(v visitor) string { return s.ask("POST", "/v2/push", "{}", v.headers()) }
		set := func(watchers map[string]string) {
			x.t.Helper()
			if err := s.server.Set(watchers); err != nil {
				x.t.Fatal(err)
			}
			synctest.Wait() // The client has to notice that some of its connections are closed.
		}
		// The first one uses up its limit, and a change does not give it a new one.
		for range 500 {
			if got := ask(one); got != "400" {
				x.t.Fatal(got)
			}
		}
		if a, b := ask(one), ask(three); a != "429 5" || b != "401" {
			x.t.Errorf("answers %s and %s", a, b)
		}
		set(map[string]string{one.public.Token: "1", three.public.Token: "3"})
		if a, b, c := ask(one), ask(two), ask(three); a != "429 5" || b != "401" || c != "400" {
			x.t.Errorf("answers %s, %s and %s after a change", a, b, c)
		}
		heard := s.server.Heard()
		if len(heard) != 2 || !heard["3"].Equal(time.Now()) {
			x.t.Errorf("heard %v", heard)
		}
		// Who has left loses the open connection too.
		conn, err := s.pipes.Dial(x.t.Context(), "", "")
		if err != nil {
			x.t.Fatal(err)
		}
		defer conn.Close()
		go fmt.Fprintf(conn, "POST /v2/push HTTP/1.1\r\nHost: gateway\r\nAuthorization: Bearer %s\r\n"+
			"Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}", three.private.Token)
		input := bufio.NewReader(conn)
		if reply, err := http.ReadResponse(input, nil); err != nil || reply.StatusCode != 400 {
			x.t.Fatalf("%v, %v", reply, err)
		}
		set(map[string]string{one.public.Token: "1"})
		if _, err := input.ReadByte(); err == nil {
			x.t.Error("the connection is still open")
		}
		// A mistake changes nothing.
		if s.server.Set(map[string]string{"short": "1"}) == nil {
			x.t.Error("a damaged access is accepted")
		}
		if got := ask(one); got != "429 5" {
			x.t.Error(got)
		}
		set(nil)
		if got := ask(one); got != "401" {
			x.t.Errorf("somebody is still allowed: %s", got)
		}
	})
}
