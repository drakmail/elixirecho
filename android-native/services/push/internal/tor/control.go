package tor

import (
	"bufio"
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// wire is a connection to the control port. It stays open, because Tor writes a line to its log for
// every new one.
type wire struct {
	net.Conn
	answers *bufio.Reader
}

// signal asks Tor to do something, like reading its files again.
func (t *Tor) signal(ctx context.Context, name string) error {
	_, err := t.command(ctx, "SIGNAL "+name)
	return err
}

var progress = regexp.MustCompile(`^status/bootstrap-phase=[A-Z]+ BOOTSTRAP PROGRESS=([0-9]{1,3}) `)

// Progress tells how far Tor has come with its connection to the network, from 0 to 100. An error
// means that Tor does not run.
func (t *Tor) Progress(ctx context.Context) (int, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	answer, err := t.command(ctx, "GETINFO status/bootstrap-phase")
	if err != nil {
		return 0, err
	}
	found := progress.FindStringSubmatch(answer)
	if found == nil {
		return 0, errors.New("Tor gives a strange answer about its progress")
	}
	return strconv.Atoi(found[1])
}

// command returns the first line of the answer. The caller has the lock.
func (t *Tor) command(ctx context.Context, text string) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	if t.wire != nil {
		if answer, err := t.wire.ask(ctx, text); err == nil {
			return answer, nil
		}
		// This may have been the Tor before the present one.
		t.hangUp()
	}
	var err error
	if t.wire, err = t.dial(ctx); err != nil {
		return "", err
	}
	answer, err := t.wire.ask(ctx, text)
	if err != nil {
		t.hangUp()
	}
	return answer, err
}

func (t *Tor) hangUp() {
	t.wire.Close()
	t.wire = nil
}

// dial finds the control port. Tor writes its address and a cookie into our folder at each start.
// Only the owner of the folder can read them.
func (t *Tor) dial(ctx context.Context) (*wire, error) {
	text, err := os.ReadFile(t.path("control-port"))
	if err != nil {
		return nil, errors.New("Tor is not running with " + t.Config())
	}
	address, found := strings.CutPrefix(strings.TrimSpace(string(text)), "PORT=")
	host, _, err := net.SplitHostPort(address)
	if !found || err != nil || host != "127.0.0.1" {
		return nil, errors.New("the address of the control port of Tor is damaged")
	}
	cookie, err := os.ReadFile(t.path("control-cookie"))
	if err != nil || len(cookie) != 32 {
		return nil, errors.New("the control cookie of Tor is missing")
	}
	conn, err := (&net.Dialer{}).DialContext(ctx, "tcp4", address)
	if err != nil {
		return nil, errors.New("Tor is not running with " + t.Config())
	}
	c := &wire{conn, bufio.NewReaderSize(conn, 4096)}
	if _, err := c.ask(ctx, "AUTHENTICATE "+hex.EncodeToString(cookie)); err != nil {
		c.Close()
		return nil, err
	}
	return c, nil
}

func (c *wire) ask(ctx context.Context, command string) (first string, err error) {
	if end, ok := ctx.Deadline(); ok {
		c.SetDeadline(end)
	}
	// A server that stops does not wait for Tor.
	defer context.AfterFunc(ctx, func() { c.SetDeadline(time.Now()) })()
	gone := errors.New("Tor has closed its control port")
	if _, err := io.WriteString(c, command+"\r\n"); err != nil {
		return "", gone
	}
	for range 9 {
		line, err := c.answers.ReadSlice('\n')
		if err != nil {
			return "", gone
		}
		text := strings.TrimRight(string(line), "\r\n")
		if !strings.HasPrefix(text, "250 ") && !strings.HasPrefix(text, "250-") {
			verb, _, _ := strings.Cut(command, " ")
			return "", fmt.Errorf("Tor has refused %s with %.3q", verb, text)
		}
		if first == "" {
			first = text[4:]
		}
		if text[3] == ' ' {
			return first, nil
		}
	}
	return "", gone
}
