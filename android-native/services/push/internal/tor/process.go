package tor

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"strconv"
	"syscall"
	"time"
)

// The pauses before Tor starts again grow from the first to the second one. After a long good time
// they begin anew.
const (
	leastPause = time.Second
	mostPause  = 5 * time.Minute
	goodTime   = 10 * time.Minute
)

// Tor looks for its owner every 15 seconds.
var farewell = 20 * time.Second

// Vacant waits until the SOCKS port is free. After a sudden end of this program its Tor still has
// the port for a moment.
func (t *Tor) Vacant(ctx context.Context) error {
	for begin := time.Now(); ; {
		listener, err := net.Listen("tcp", t.socks)
		if err == nil {
			return listener.Close()
		}
		if !errors.Is(err, syscall.EADDRINUSE) {
			return fmt.Errorf("Tor cannot listen on %s: %w", t.socks, err)
		}
		if time.Since(begin) > farewell {
			return fmt.Errorf("the port %s for Tor is taken by another program", t.socks)
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(time.Second):
		}
	}
}

// Run keeps Tor running until the context ends, and passes on its warnings.
func (t *Tor) Run(ctx context.Context, program string, say func(string)) error {
	pause := leastPause
	for {
		begin := time.Now()
		err := t.start(ctx, program, newVoice(say))
		if ctx.Err() != nil {
			return nil
		}
		if time.Since(begin) > goodTime {
			pause = leastPause
		}
		how := "by itself"
		if err != nil {
			how = "with " + err.Error()
		}
		say(fmt.Sprintf("Tor has ended %s. It starts again in %v", how, pause))
		select {
		case <-ctx.Done():
			return nil
		case <-time.After(pause):
		}
		pause = min(2*pause, mostPause)
	}
}

func (t *Tor) start(ctx context.Context, program string, output io.Writer) error {
	// The port of the last Tor may belong to somebody else by now, and its cookie is not valid.
	for _, name := range []string{"control-port", "control-cookie"} {
		if err := os.Remove(t.path(name)); err != nil && !os.IsNotExist(err) {
			return err
		}
	}
	command := exec.CommandContext(ctx, program, "-f", t.Config(),
		// The settings of the system are for its own Tor.
		"--defaults-torrc", t.path("no-defaults"),
		// Tor ends if this program is killed.
		"__OwningControllerProcess", strconv.Itoa(os.Getpid()))
	command.Stdout, command.Stderr = output, output
	// Ctrl+C in a terminal is for this program, which then stops Tor.
	command.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	command.Cancel = func() error { return command.Process.Signal(syscall.SIGTERM) }
	command.WaitDelay = 5 * time.Second
	return command.Run()
}
