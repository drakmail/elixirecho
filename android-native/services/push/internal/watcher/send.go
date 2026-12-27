package watcher

import (
	"context"
	"errors"
	"sync"
	"time"

	"echo/push/internal/limits"
)

// Forward hands an envelope to a Gateway. The code is empty for a signal. It returns nil when the
// Gateway has answered, a *limits.Busy when it asks to wait, and another error when it could not be
// reached.
type Forward func(ctx context.Context, gateway, box, code string) error

// Run observes the relays until the context ends or the database fails.
func (w *Watcher) Run(ctx context.Context, relays []string, forward Forward) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	var tasks sync.WaitGroup
	dialer := newDialer()
	for _, url := range relays {
		tasks.Go(func() { w.follow(ctx, dialer, url) })
	}
	// Each Gateway has a worker of its own. That of a Gateway which has left finds nothing to do.
	w.mu.Lock()
	w.launch = func(o *outbox) {
		if !o.started {
			o.started = true
			tasks.Go(func() { w.sendSignals(ctx, o, forward) })
		}
	}
	for _, o := range w.outboxes {
		o.started = false
		if o.known {
			w.launch(o)
		}
	}
	w.mu.Unlock()
	// Registrations have their own workers and never delay a message.
	tasks.Go(func() { w.sendProbes(ctx, forward) })
	tasks.Go(func() {
		for {
			w.cleanup()
			if !sleep(ctx, time.Minute) {
				return
			}
		}
	})
	var err error
	select {
	case <-ctx.Done():
	case err = <-w.broken:
	}
	cancel()
	w.mu.Lock()
	w.launch = nil
	w.mu.Unlock()
	tasks.Wait()
	if err == nil {
		select {
		case err = <-w.broken:
		default:
		}
	}
	return err
}

func sleep(ctx context.Context, pause time.Duration) bool {
	timer := time.NewTimer(pause)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

// wait returns after this time or earlier if something has changed.
func wait(ctx context.Context, changed <-chan struct{}, pause time.Duration) bool {
	timer := time.NewTimer(pause)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
	case <-changed:
	}
	return true
}

func (w *Watcher) sendSignals(ctx context.Context, o *outbox, forward Forward) {
	slots := make(chan struct{}, w.options.Signals)
	var tasks sync.WaitGroup
	defer tasks.Wait()
	for {
		// A signal is chosen only when it can be sent. Until then more events can join it.
		select {
		case <-ctx.Done():
			return
		case slots <- struct{}{}:
		}
		var item *signal
		w.mu.Lock()
		now := w.clock()
		pause := o.rest(now)
		if pause <= 0 {
			item, pause = w.nextSignal(o, now)
		}
		if item != nil {
			o.sending++
		}
		w.mu.Unlock()
		if item != nil {
			tasks.Go(func() {
				w.deliverSignal(ctx, o, item, forward)
				w.mu.Lock()
				o.sending--
				w.mu.Unlock()
				<-slots
				notify(o.wake)
			})
			continue
		}
		<-slots
		if !wait(ctx, o.wake, pause) {
			return
		}
	}
}

func (w *Watcher) sendProbes(ctx context.Context, forward Forward) {
	var tasks sync.WaitGroup
	defer tasks.Wait()
	for {
		w.mu.Lock()
		p, pause := w.nextProbe(w.clock())
		if p != nil {
			p.gateway.probing++
		}
		w.mu.Unlock()
		if p != nil {
			tasks.Go(func() {
				w.deliverProbe(ctx, p, forward)
				w.mu.Lock()
				p.gateway.probing--
				w.mu.Unlock()
				notify(w.probes)
			})
			continue
		}
		if !wait(ctx, w.probes, pause) {
			return
		}
	}
}

// attempt sends an envelope once. If that did not work, it returns the time to wait. Only a broken
// connection counts as a failure.
func (w *Watcher) attempt(
	ctx context.Context, o *outbox, box, code string, forward Forward,
) (pause time.Duration, failed bool) {
	w.mu.Lock()
	pause = o.paused - w.clock()
	w.mu.Unlock()
	if pause > 0 {
		return pause, false
	}
	err := forward(ctx, o.id, box, code)
	if ctx.Err() != nil {
		return 0, false
	}
	var busy *limits.Busy
	w.mu.Lock()
	defer w.mu.Unlock()
	if err == nil {
		o.failed = 0
		return 0, false
	}
	if errors.As(err, &busy) {
		o.failed = 0
		o.paused = w.clock() + busy.After
		return busy.After, false
	}
	o.failed++
	o.again = w.clock() + restTime
	// Fail closed if Tor is unavailable. There is no other route.
	return 10 * time.Second, true
}

// deliverSignal sends one signal. A failed one is repeated a few times.
func (w *Watcher) deliverSignal(ctx context.Context, o *outbox, item *signal, forward Forward) {
	pause, failed := w.attempt(ctx, o, item.box, "", forward)
	w.mu.Lock()
	defer w.mu.Unlock()
	l := item.lease
	if failed {
		l.tries++
	}
	if pause == 0 || l.tries >= attempts {
		l.tries = 0
		return
	}
	if w.leases[l.owner] == l {
		w.plan(l, w.clock()+pause+w.uniform(w.options.Jitter), true)
	}
}

func (w *Watcher) deliverProbe(ctx context.Context, p *probe, forward Forward) {
	pause, failed := w.attempt(ctx, p.gateway, p.box, p.code, forward)
	if failed {
		p.tries++
	}
	if pause == 0 || p.tries >= attempts || pause > time.Minute {
		return
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	if len(w.again) < maxAgain {
		w.again = append(w.again, delayed{w.clock() + pause, p})
	}
}
