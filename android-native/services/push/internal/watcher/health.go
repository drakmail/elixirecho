package watcher

import (
	"context"
	"errors"
	"math/rand/v2"
	"net/http"
	"sync"
	"time"
)

// Without a message for a long time nobody would notice that a Gateway is out of reach. So a quiet
// one is asked now and then, and the Gateway sees in the same way that this Watcher works.
const (
	quietTime   = time.Hour
	silentTime  = 10 * time.Minute
	pingWorkers = 4
)

// note remembers how a Gateway has answered. The status 0 means that it did not.
func (l *Links) note(gateway *link, status int) {
	l.mu.Lock()
	defer l.mu.Unlock()
	pause := quietTime
	switch {
	case status == 0:
		gateway.failures++
		gateway.refused = 0
		// 30 seconds, one minute, two and so on
		pause = min(silentTime, 15*time.Second<<min(gateway.failures, 9))
	case Works(status):
		gateway.answered, gateway.failures, gateway.refused = time.Now(), 0, 0
	default:
		gateway.failures, gateway.refused = 0, status
		pause = silentTime
	}
	gateway.askAt = time.Now().Add(pause + rand.N(pause/2))
}

// Works tells whether a Gateway that answers like this knows the Watcher. It looks at the token
// before anything else, so even a complaint about the rest of a request is a good sign.
func Works(status int) bool {
	return status == http.StatusAccepted || status == http.StatusBadRequest ||
		status == http.StatusTooManyRequests
}

// Ask sends a request without an envelope. A working Gateway that knows this Watcher answers 400 and
// does nothing else, whatever its version is. Neither a phone nor Google is involved.
func (l *Links) Ask(ctx context.Context, id string) (status int, err error) {
	gateway := l.find(id)
	if gateway == nil {
		return 0, errors.New("this Gateway is not known")
	}
	status, _, err = l.post(ctx, gateway, []byte("{}"))
	return status, err
}

// Watch asks every Gateway that has been quiet for a while.
func (l *Links) Watch(ctx context.Context) {
	for {
		var tasks sync.WaitGroup
		places := make(chan struct{}, pingWorkers)
		for _, id := range l.quiet(time.Now()) {
			select {
			case <-ctx.Done():
			case places <- struct{}{}:
				tasks.Go(func() {
					l.Ask(ctx, id)
					<-places
				})
			}
		}
		tasks.Wait()
		if !sleep(ctx, 10*time.Second+rand.N(10*time.Second)) {
			return
		}
	}
}

func (l *Links) quiet(now time.Time) (ids []string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	for id, gateway := range l.gateways {
		if !now.Before(gateway.askAt) {
			ids = append(ids, id)
		}
	}
	return ids
}

// GatewayHealth is what is known about one Gateway, without its address.
type GatewayHealth struct {
	Answered time.Time // the last good answer
	Refused  int       // the status of the last answer if it was not a good one
	Failures int       // requests in a row without any answer
}

func (l *Links) Health() map[string]GatewayHealth {
	l.mu.Lock()
	defer l.mu.Unlock()
	result := map[string]GatewayHealth{}
	for id, gateway := range l.gateways {
		result[id] = GatewayHealth{gateway.answered, gateway.refused, gateway.failures}
	}
	return result
}

// RelayHealth is what is known about one relay.
type RelayHealth struct {
	Connected bool // and all commands of the phones until now are known
	Refused   int  // chats that the relay does not serve now
}

// Counts has no labels, owners or envelopes.
type Counts struct {
	Relays                        map[string]RelayHealth
	Chats, Subscriptions, Waiting int
	Unreachable                   int // subscriptions whose Gateway is not among the known ones
}

func (w *Watcher) Counts() Counts {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.expire()
	c := Counts{Relays: map[string]RelayHealth{}, Chats: len(w.chats), Subscriptions: len(w.leases)}
	for url := range w.synced {
		c.Relays[url] = RelayHealth{Connected: true, Refused: w.refused[url]}
	}
	for _, l := range w.leases {
		if l.state != idle {
			c.Waiting++
		}
		if !l.gateway.known {
			c.Unreachable++
		}
	}
	return c
}
