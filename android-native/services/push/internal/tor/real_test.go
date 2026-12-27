package tor

import (
	"context"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// TestRealTor needs the path of a tor program in ECHO_TOR and the Internet. It publishes an onion
// service with a throwaway key for some minutes.
func TestRealTor(t *testing.T) {
	program := os.Getenv("ECHO_TOR")
	if program == "" {
		t.Skip("ECHO_TOR has no path of tor")
	}
	free := func() string {
		listener, err := net.Listen("tcp4", "127.0.0.1:0")
		must(t, err)
		defer listener.Close()
		return listener.Addr().String()
	}
	start := func(folder string) {
		command := exec.Command(program, "-f", filepath.Join(folder, "torrc"))
		var log strings.Builder
		command.Stdout = &log
		must(t, command.Start())
		t.Cleanup(func() {
			command.Process.Signal(os.Interrupt)
			command.Wait()
			if t.Failed() {
				t.Logf("tor in %s:\n%s", folder, log.String())
			}
		})
	}
	web, err := net.Listen("tcp4", "127.0.0.1:0")
	must(t, err)
	go http.Serve(web, http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { io.WriteString(w, "hello") }))
	defer web.Close()

	root := t.TempDir()
	key, host := onion(t)
	address := "socks5://" + free()
	service, err := Open(filepath.Join(root, "gateway"), Settings{
		Socks: address, Service: key, Port: web.Addr().(*net.TCPAddr).Port,
	})
	must(t, err)

	type client struct {
		tor  *Tor
		web  *http.Client
		name string
	}
	newClient := func(name string) (*client, []byte) {
		address := "socks5://" + free()
		files, err := Open(filepath.Join(root, name), Settings{Socks: address})
		must(t, err)
		own := agree(t)
		must(t, files.Set(Peers{Services: map[string]Service{"g": {host, own}}}))
		transport, err := Transport(address)
		must(t, err)
		start(filepath.Join(root, name))
		return &client{files, &http.Client{Transport: transport, Timeout: time.Minute}, name}, own.PublicKey().Bytes()
	}
	first, firstKey := newClient("first")
	second, secondKey := newClient("second")
	stranger, _ := newClient("stranger")
	reach := func(c *client) error {
		request, err := http.NewRequestWithContext(context.Background(), "GET", "http://"+host+"/", nil)
		must(t, err)
		response, err := c.web.Do(request)
		if err != nil {
			return err
		}
		defer response.Body.Close()
		if text, err := io.ReadAll(response.Body); err != nil || string(text) != "hello" {
			t.Errorf("%s gets %q, %v", c.name, text, err)
		}
		c.web.CloseIdleConnections()
		return nil
	}
	arrives := func(c *client) {
		t.Helper()
		begin := time.Now()
		for {
			err := reach(c)
			if err == nil {
				t.Logf("%s arrives after %v", c.name, time.Since(begin).Round(time.Second))
				return
			}
			if time.Since(begin) > 6*time.Minute {
				t.Fatalf("%s does not arrive: %v", c.name, err)
			}
			time.Sleep(3 * time.Second)
		}
	}
	reload := func(files *Tor) {
		t.Helper()
		for begin := time.Now(); ; time.Sleep(time.Second) {
			err := files.Reload(t.Context())
			if err == nil {
				return
			}
			if time.Since(begin) > time.Minute {
				t.Fatal(err)
			}
		}
	}

	// At first nobody is allowed.
	start(filepath.Join(root, "gateway"))
	must(t, service.Set(Peers{Clients: map[string][]byte{"first": firstKey}}))
	reload(service)
	arrives(first)
	for _, c := range []*client{second, stranger} {
		if err := reach(c); err == nil {
			t.Errorf("%s arrives without a permission", c.name)
		}
	}
	// One client joins while everything runs.
	must(t, service.Set(Peers{Clients: map[string][]byte{"first": firstKey, "second": secondKey}}))
	reload(service)
	arrives(second)
	if err := reach(first); err != nil {
		t.Errorf("the first client is lost: %v", err)
	}
	// The first one leaves. With a cached descriptor its Tor may know the way for a while, so its
	// circuits and its memory have to go, like after a restart.
	must(t, service.Set(Peers{Clients: map[string][]byte{"second": secondKey}}))
	reload(service)
	time.Sleep(30 * time.Second)
	if err := reach(first); err == nil {
		t.Log("the removed client still knows the way from its memory")
	}
	must(t, first.tor.signal(t.Context(), "NEWNYM"))
	time.Sleep(12 * time.Second)
	for range 3 {
		if err := reach(first); err == nil {
			t.Error("a removed client arrives")
		}
	}
	if err := reach(second); err != nil {
		t.Errorf("the second client is lost: %v", err)
	}
	if err := reach(stranger); err == nil {
		t.Error("a stranger arrives")
	}
}
