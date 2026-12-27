// Package limits holds the small rate limits that both roles use. Nothing here is written to disk.
package limits

import (
	"fmt"
	"net/http"
	"strconv"
	"time"
)

// Rate allows a burst of actions at once, then one per interval.
//
// The state of one subject is a single number, the time when its budget is full again (GCRA). An
// absent subject has the state 0. All times count from the start of the process.
type Rate struct {
	slack time.Duration
	every time.Duration
}

func NewRate(burst int, every time.Duration) Rate {
	return Rate{slack: time.Duration(burst-1)*every + time.Microsecond, every: every}
}

// Ready returns the earliest time for the next action, never before now.
func (r Rate) Ready(state, now time.Duration) time.Duration {
	return max(now, state-r.slack)
}

// Spend returns the new state after an action.
func (r Rate) Spend(state, now time.Duration) time.Duration {
	return max(state, now) + r.every
}

// Bucket is the same limit for a single subject. The caller must hold a lock if it is shared.
type Bucket struct {
	Rate
	state time.Duration
}

func NewBucket(burst int, every time.Duration) *Bucket {
	return &Bucket{Rate: NewRate(burst, every)}
}

func (b *Bucket) Ready(now time.Duration) time.Duration {
	return b.Rate.Ready(b.state, now)
}

func (b *Bucket) Take(now time.Duration) bool {
	if b.Ready(now) > now {
		return false
	}
	b.state = b.Spend(b.state, now)
	return true
}

// Busy means that the other side asked us to slow down.
type Busy struct {
	After time.Duration
}

func (b *Busy) Error() string {
	return fmt.Sprintf("too many requests, wait %v", b.After)
}

// RetryAfter reads only the form in seconds. A date or nonsense means half a minute.
func RetryAfter(header http.Header) time.Duration {
	seconds := 30
	if value := header.Get("Retry-After"); value != "" && len(value) < 9 {
		if n, err := strconv.ParseUint(value, 10, 32); err == nil {
			seconds = int(n)
		}
	}
	return time.Duration(min(3600, max(1, seconds))) * time.Second
}
