package watcher

import (
	"container/heap"
	"container/list"
	"math/rand/v2"
	"slices"
	"time"
)

// recent remembers the last keys. The oldest one makes room for a new one.
type recent struct {
	limit int
	next  int
	order []hash
	known map[hash]struct{}
}

func newRecent(limit int) *recent {
	return &recent{limit: limit, known: map[hash]struct{}{}}
}

func (r *recent) has(key hash) bool {
	_, found := r.known[key]
	return found
}

func (r *recent) add(key hash) {
	if r.has(key) {
		return
	}
	if len(r.order) < r.limit {
		r.order = append(r.order, key)
	} else {
		delete(r.known, r.order[r.next])
		r.order[r.next] = key
		r.next = (r.next + 1) % r.limit
	}
	r.known[key] = struct{}{}
}

// plan orders the leases of one Gateway by the time of their next signal. Each is there only once.
type plan []*lease

func (p plan) Len() int { return len(p) }
func (p plan) Less(i, j int) bool {
	if p[i].due != p[j].due {
		return p[i].due < p[j].due
	}
	return p[i].order < p[j].order
}
func (p plan) Swap(i, j int) {
	p[i], p[j] = p[j], p[i]
	p[i].index, p[j].index = i, j
}
func (p *plan) Push(x any) {
	l := x.(*lease)
	l.index = len(*p)
	*p = append(*p, l)
}
func (p *plan) Pop() any {
	old := *p
	l := old[len(old)-1]
	old[len(old)-1] = nil
	*p = old[:len(old)-1]
	return l
}

// turns holds the leases whose time has come. The chats take turns.
type turns struct {
	order []*turn
	chats map[*chat]*turn
}

type turn struct {
	chat   *chat
	leases []*lease
}

func (t *turns) push(l *lease) {
	own := t.chats[l.group.chat]
	if own == nil {
		if t.chats == nil {
			t.chats = map[*chat]*turn{}
		}
		own = &turn{chat: l.group.chat}
		t.chats[own.chat] = own
		t.order = append(t.order, own)
	}
	own.leases = append(own.leases, l)
}

func (t *turns) pop() *lease {
	if len(t.order) == 0 {
		return nil
	}
	first := t.order[0]
	t.order[0] = nil
	t.order = t.order[1:]
	l := first.leases[0]
	first.leases[0] = nil
	first.leases = first.leases[1:]
	if len(first.leases) > 0 {
		t.order = append(t.order, first)
	} else {
		delete(t.chats, first.chat)
	}
	return l
}

func (t *turns) remove(l *lease) {
	own := t.chats[l.group.chat]
	if own == nil {
		return
	}
	if i := slices.Index(own.leases, l); i >= 0 {
		own.leases = slices.Delete(own.leases, i, i+1)
	}
	if len(own.leases) == 0 {
		delete(t.chats, own.chat)
		if i := slices.Index(t.order, own); i >= 0 {
			t.order = slices.Delete(t.order, i, i+1)
		}
	}
}

// outbox has the signals for one Gateway. A slow one keeps only its own signals waiting.
type outbox struct {
	id      string
	known   bool // false if only old subscriptions name it
	started bool // it has a worker
	heap    plan
	ready   turns
	paused  time.Duration
	probing int           // confirmations on their way
	sending int           // signals on their way
	failed  int           // requests in a row without a good answer
	again   time.Duration // when a silent one gets the next signal
	wake    chan struct{}
}

// After some failures in a row a Gateway gets one signal a minute until it answers. A request in vain
// lasts long and costs memory here and in Tor, and without the network of Tor this happens with all
// Gateways at once.
const (
	patience = 5
	restTime = time.Minute
)

// rest is the time until this Gateway may get the next signal.
func (o *outbox) rest(now time.Duration) time.Duration {
	switch {
	case o.failed < patience:
		return 0
	case o.sending > 0:
		return time.Hour // its end wakes the worker
	}
	return o.again - now
}

func newOutbox(id string) *outbox {
	return &outbox{id: id, wake: make(chan struct{}, 1)}
}

func notify(changed chan struct{}) {
	select {
	case changed <- struct{}{}:
	default:
	}
}

// put plans a signal or moves an earlier plan.
func (o *outbox) put(l *lease, at time.Duration) {
	l.due = at
	if l.state == planned {
		heap.Fix(&o.heap, l.index)
	} else {
		l.state = planned
		heap.Push(&o.heap, l)
	}
	notify(o.wake)
}

// take returns the next lease whose time has come.
func (o *outbox) take(now time.Duration) *lease {
	for len(o.heap) > 0 && o.heap[0].due <= now {
		l := heap.Pop(&o.heap).(*lease)
		l.state = ready
		o.ready.push(l)
	}
	l := o.ready.pop()
	if l != nil {
		l.state = idle
	}
	return l
}

func (o *outbox) forget(l *lease) {
	switch l.state {
	case planned:
		heap.Remove(&o.heap, l.index)
	case ready:
		o.ready.remove(l)
	}
	l.state = idle
}

// clear forgets all signals, but not the subscriptions.
func (o *outbox) clear() {
	for _, l := range o.heap {
		l.state = idle
	}
	for _, own := range o.ready.order {
		for _, l := range own.leases {
			l.state = idle
		}
	}
	o.heap, o.ready = nil, turns{}
}

// probe asks the phone behind an envelope to confirm that it wants these signals.
type probe struct {
	owner   hash
	gateway *outbox
	box     string
	code    string
	added   time.Duration
	tries   int
}

// lottery is where new requests wait. Under a flood each has the same chance, old or new.
type lottery struct {
	capacity int
	items    []*probe
	index    map[hash]int
}

func newLottery(capacity int) *lottery {
	return &lottery{capacity: capacity, index: map[hash]int{}}
}

func (l *lottery) has(owner hash) bool {
	_, found := l.index[owner]
	return found
}

func (l *lottery) add(p *probe) {
	at, found := l.index[p.owner]
	if !found && len(l.items) >= l.capacity {
		at = rand.IntN(len(l.items))
		delete(l.index, l.items[at].owner)
	} else if !found {
		at = len(l.items)
		l.items = append(l.items, nil)
	}
	l.items[at] = p
	l.index[p.owner] = at
}

// draw takes a random request that can be sent now, or nil.
func (l *lottery) draw(free func(*probe) bool) *probe {
	if len(l.items) == 0 {
		return nil
	}
	start := rand.IntN(len(l.items))
	for i := range l.items {
		at := (start + i) % len(l.items)
		p := l.items[at]
		if !free(p) {
			continue
		}
		last := len(l.items) - 1
		l.items[at] = l.items[last]
		l.index[l.items[at].owner] = at
		l.items[last] = nil
		l.items = l.items[:last]
		delete(l.index, p.owner)
		return p
	}
	return nil
}

// line is where renewals wait. A repeated request keeps its place.
type line struct {
	capacity int
	items    list.List
	index    map[hash]*list.Element
}

func newLine(capacity int) *line {
	return &line{capacity: capacity, index: map[hash]*list.Element{}}
}

func (l *line) has(owner hash) bool {
	return l.index[owner] != nil
}

func (l *line) add(p *probe) {
	if at := l.index[p.owner]; at != nil {
		at.Value = p
	} else if l.items.Len() < l.capacity {
		l.index[p.owner] = l.items.PushBack(p)
	}
}

func (l *line) draw(free func(*probe) bool) *probe {
	for at := l.items.Front(); at != nil; at = at.Next() {
		if p := at.Value.(*probe); free(p) {
			l.items.Remove(at)
			delete(l.index, p.owner)
			return p
		}
	}
	return nil
}
