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
	"strings"
	"time"
)

// signal talks to the control port. Tor writes its address and a cookie into our folder at each
// start. Only the owner of the folder can read them.
func (t *Tor) signal(ctx context.Context, name string) error {
	text, err := os.ReadFile(t.path("control-port"))
	if err != nil {
		return errors.New("Tor is not running with " + t.Config())
	}
	address, found := strings.CutPrefix(strings.TrimSpace(string(text)), "PORT=")
	host, _, err := net.SplitHostPort(address)
	if !found || err != nil || host != "127.0.0.1" {
		return errors.New("the address of the control port of Tor is damaged")
	}
	cookie, err := os.ReadFile(t.path("control-cookie"))
	if err != nil || len(cookie) != 32 {
		return errors.New("the control cookie of Tor is missing")
	}
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	conn, err := (&net.Dialer{}).DialContext(ctx, "tcp4", address)
	if err != nil {
		return errors.New("Tor is not running with " + t.Config())
	}
	defer conn.Close()
	if end, ok := ctx.Deadline(); ok {
		conn.SetDeadline(end)
	}
	answers := bufio.NewReader(io.LimitReader(conn, 4096))
	for _, command := range []string{"AUTHENTICATE " + hex.EncodeToString(cookie), "SIGNAL " + name} {
		if _, err := io.WriteString(conn, command+"\r\n"); err != nil {
			return errors.New("Tor has closed its control port")
		}
		answer, err := answers.ReadString('\n')
		if err != nil {
			return errors.New("Tor has closed its control port")
		}
		if !strings.HasPrefix(answer, "250 ") {
			verb, _, _ := strings.Cut(command, " ")
			return fmt.Errorf("Tor has refused %s with %.3s", verb, answer)
		}
	}
	return nil
}
