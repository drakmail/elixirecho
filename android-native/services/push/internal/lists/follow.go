package lists

import (
	"context"
	"errors"
	"fmt"
	"math/rand/v2"
	"net/http"
	"os"
	"slices"
	"strings"
	"sync"
	"time"

	"echo/push/internal/common"
)

// How often to look for a new list. A new server reaches all others within a third of the day that
// the owner waits before the phones hear of it.
const (
	checkMin = 4 * time.Hour
	checkMax = 6 * time.Hour
)

// The pauses after checks without a good answer, each of them up to twice as long. Tor needs a moment
// at the start.
var patience = []time.Duration{
	20 * time.Second, time.Minute, 5 * time.Minute, 20 * time.Minute, time.Hour, 2 * time.Hour,
}

// Follower keeps the last accepted list and looks for a better one. The rules are those of
// PushCatalog.kt.
type Follower struct {
	remote    *Remote
	path      string
	transport http.RoundTripper
	apply     func(*List)

	mu       sync.Mutex
	stamp    *Stamp // of the file, even if the rest of it is damaged
	list     *List
	accepted time.Time
	answered time.Time // the last check with a good answer
	failures int
	problem  error
}

// NewFollower reads the last accepted list. A file that cannot be read is an error: it must not look
// like a server that has never seen a list. The function apply gets every new list.
func NewFollower(
	remote *Remote, path string, transport http.RoundTripper, apply func(*List),
) (*Follower, error) {
	f := &Follower{remote: remote, path: path, transport: transport, apply: apply}
	file, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return f, nil
	}
	if err != nil {
		return nil, err
	}
	// After an update with other keys the server begins anew.
	stamp, err := Servers.Stamp(file, remote.Keys)
	if err != nil {
		f.problem = fmt.Errorf("the own copy of the list: %w", err)
		return f, nil
	}
	f.stamp = &stamp
	if f.list, _, err = OpenServers(file, remote.Keys); err != nil {
		f.list = nil
		f.problem = fmt.Errorf("the own copy of the list: %w", err)
	} else if info, err := os.Stat(path); err == nil {
		f.accepted = info.ModTime()
	}
	return f, nil
}

// List is the last accepted one, or nil.
func (f *Follower) List() *List {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.list
}

// accept takes a list if it is newer. The same version repairs a damaged copy.
func (f *Follower) accept(file []byte) (list *List, err error) {
	list, stamp, err := OpenServers(file, f.remote.Keys)
	if err != nil {
		return nil, err
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.stamp != nil {
		if stamp == *f.stamp && f.list != nil {
			return nil, nil
		}
		if stamp.Less(*f.stamp) {
			return nil, errors.New("both addresses have only older lists")
		}
	}
	if err := common.Replace(f.path, file, 0o600); err != nil {
		return nil, err
	}
	f.stamp, f.list, f.accepted = &stamp, list, time.Now()
	return list, nil
}

// Check asks all addresses at the same time and takes the best answer. One of them can be stale or
// hijacked.
func (f *Follower) Check(ctx context.Context) error {
	type answer struct {
		file  []byte
		stamp Stamp
		err   error
	}
	answers := make(chan answer, len(f.remote.Addresses))
	for _, address := range f.remote.Addresses {
		go func() {
			var a answer
			if a.file, a.err = Download(ctx, f.transport, address, Servers.Limit); a.err == nil {
				_, a.stamp, a.err = OpenServers(a.file, f.remote.Keys)
			}
			answers <- a
		}()
	}
	var best *answer
	var problems []error
	for range f.remote.Addresses {
		a := <-answers
		if a.err != nil {
			problems = append(problems, a.err)
		} else if best == nil || best.stamp.Less(a.stamp) {
			best = &a
		}
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	var list *List
	// Always the same text for the same problems.
	slices.SortFunc(problems, func(a, b error) int { return strings.Compare(a.Error(), b.Error()) })
	err := errors.Join(problems...)
	if best != nil {
		list, err = f.accept(best.file)
	}
	f.mu.Lock()
	f.problem = err
	if err == nil {
		f.failures, f.answered = 0, time.Now()
	} else {
		f.failures++
	}
	f.mu.Unlock()
	if list != nil {
		f.apply(list)
	}
	return err
}

// Run looks for a new list at the start and then again and again.
func (f *Follower) Run(ctx context.Context) {
	if len(f.remote.Addresses) == 0 {
		return
	}
	for {
		f.Check(ctx)
		timer := time.NewTimer(f.pause())
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-timer.C:
		}
	}
}

// pause is random, so that the servers do not come together.
func (f *Follower) pause() time.Duration {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.failures == 0 {
		return checkMin + rand.N(checkMax-checkMin)
	}
	least := patience[min(f.failures, len(patience))-1]
	return least + rand.N(least)
}

// State is what the operator may want to know.
type State struct {
	Known              bool // there is an accepted list
	Stamp              Stamp
	Accepted, Answered time.Time
	Failures           int
	Problem            string
}

func (f *Follower) State() State {
	f.mu.Lock()
	defer f.mu.Unlock()
	s := State{Known: f.list != nil, Accepted: f.accepted, Answered: f.answered, Failures: f.failures}
	if f.stamp != nil {
		s.Stamp = *f.stamp
	}
	if f.problem != nil {
		s.Problem = f.problem.Error()
	}
	return s
}
