package watcher

import (
	"bytes"
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"fmt"
	"net"
	"net/http"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"

	"echo/push/internal/common"
	"echo/push/internal/limits"
)

const (
	controlPage     = 256
	maxControlPages = 64
	connectTimeout  = 20 * time.Second
	writeTimeout    = 20 * time.Second
	heartbeat       = 45 * time.Second
	syncTimeout     = 45 * time.Second
	authTimeout     = 15 * time.Second
	maxFrame        = 160000

	// Pauses before asking again for chats that a relay does not serve
	shortestPatience = 30 * time.Second
	longestPatience  = 30 * time.Minute
)

// newDialer goes straight to the relays. It ignores the proxy settings of the environment and
// follows no redirects.
func newDialer() *http.Client {
	return &http.Client{
		Transport: &http.Transport{
			DialContext:            (&net.Dialer{Timeout: connectTimeout}).DialContext,
			TLSHandshakeTimeout:    connectTimeout,
			ResponseHeaderTimeout:  connectTimeout,
			IdleConnTimeout:        15 * time.Second,
			MaxIdleConnsPerHost:    1,
			MaxResponseHeaderBytes: 65536,
		},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
}

// follow stays with one relay and connects again after any end.
func (w *Watcher) follow(ctx context.Context, dialer *http.Client, url string) {
	for {
		w.followOnce(ctx, dialer, url)
		w.mu.Lock()
		delete(w.synced, url)
		delete(w.refused, url)
		w.mu.Unlock()
		if !sleep(ctx, 4*time.Second+w.uniform(11*time.Second)) {
			return
		}
	}
}

// batches keeps full, unaffected subscriptions open while the set of chats changes.
func batches(previous [][]label, labels []label, size int) [][]label {
	wanted := make(map[label]bool, len(labels))
	for _, l := range labels {
		wanted[l] = true
	}
	var result [][]label
	kept := make([][]label, len(previous))
	for i, block := range previous {
		for _, l := range block {
			if wanted[l] {
				kept[i] = append(kept[i], l)
				delete(wanted, l)
			}
		}
	}
	remaining := make([]label, 0, len(wanted))
	for l := range wanted {
		remaining = append(remaining, l)
	}
	slices.SortFunc(remaining, func(a, b label) int { return bytes.Compare(a[:], b[:]) })
	for _, block := range kept {
		extra := min(size-len(block), len(remaining))
		block = append(block, remaining[:extra]...)
		remaining = remaining[extra:]
		if len(block) > 0 {
			result = append(result, block)
		}
	}
	for len(remaining) > 0 {
		next := min(size, len(remaining))
		result = append(result, slices.Clone(remaining[:next]))
		remaining = remaining[next:]
	}
	return result
}

type filter struct {
	Kinds []int   `json:"kinds"`
	H     []label `json:"#h"`
	Since int64   `json:"since"`
	Limit int     `json:"limit,omitzero"`
	Until *int64  `json:"until,omitzero"`
}

func (l label) MarshalText() ([]byte, error) { return []byte(l.String()), nil }

// subscription is a REQ for some chats.
type subscription struct {
	name   string
	labels []label
}

// session is one connection to a relay. Only its own goroutine uses it.
type session struct {
	w    *Watcher
	url  string
	conn *websocket.Conn

	// The stream of commands. Its history comes in pages, while "control" stays open.
	controlLive   bool
	controlSince  int64
	controlPage   string // the page that is loading
	controlPages  int
	controlUntil  *int64
	controlLimit  int
	controlOldest *int64
	controlCount  int
	controlSeq    int

	// The chats
	current      int64
	seq          int
	syncAt       time.Time
	topics       []subscription
	retired      []subscription
	live         map[string]bool
	refused      map[label]bool // chats of the blocks that the relay has closed
	patience     time.Duration
	askAt        time.Time // when to ask for them again
	authID       string
	authAt       time.Time
	deadline     time.Time
	authDeadline time.Time
}

func find(list []subscription, name string) int {
	return slices.IndexFunc(list, func(s subscription) bool { return s.name == name })
}

func (s *session) send(ctx context.Context, parts ...any) error {
	data, err := json.Marshal(parts)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(ctx, writeTimeout)
	defer cancel()
	return s.conn.Write(ctx, websocket.MessageText, data)
}

func (s *session) requestControl(ctx context.Context, name string, through *int64, size int) error {
	s.controlPage = name
	s.controlPages++
	s.controlUntil = through
	s.controlLimit = size
	s.controlOldest = nil
	s.controlCount = 0
	return s.send(ctx, "REQ", name, filter{
		H: []label{s.w.control}, Kinds: []int{kindGroup}, Since: s.controlSince, Limit: size,
		Until: through,
	})
}

func (w *Watcher) followOnce(ctx context.Context, dialer *http.Client, url string) error {
	var tasks sync.WaitGroup
	defer tasks.Wait()
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	opening, stop := context.WithTimeout(ctx, connectTimeout)
	conn, _, err := websocket.Dial(opening, url, &websocket.DialOptions{HTTPClient: dialer})
	stop()
	if err != nil {
		return err
	}
	defer conn.CloseNow()
	conn.SetReadLimit(maxFrame - 1)
	s := &session{
		w: w, url: url, conn: conn, controlSince: time.Now().Unix() - common.Lease - 600,
		current: -1, live: map[string]bool{}, refused: map[label]bool{},
	}
	// At most one frame waits, so a relay that sends too fast slows down only itself.
	frames := make(chan []byte)
	var received atomic.Int64
	tasks.Go(func() {
		defer close(frames)
		for {
			kind, data, err := conn.Read(ctx)
			if err != nil || kind != websocket.MessageText {
				return
			}
			received.Add(1)
			select {
			case frames <- data:
			case <-ctx.Done():
				return
			}
		}
	})
	tasks.Go(func() {
		defer cancel()
		s.ping(ctx, &received)
	})
	err = s.run(ctx, frames)
	if ctx.Err() == nil {
		conn.Close(websocket.StatusNormalClosure, "")
	}
	return err
}

// ping finds a dead connection. Any frame shows that it is alive.
func (s *session) ping(ctx context.Context, received *atomic.Int64) {
	for {
		before := received.Load()
		if !sleep(ctx, heartbeat) {
			return
		}
		if received.Load() != before {
			continue
		}
		waiting, cancel := context.WithTimeout(ctx, heartbeat/2)
		err := s.conn.Ping(waiting)
		cancel()
		if err != nil && received.Load() == before {
			return
		}
	}
}

func (s *session) run(ctx context.Context, frames <-chan []byte) error {
	if err := s.requestControl(ctx, "control", nil, controlPage); err != nil {
		return err
	}
	// A busy relay may only slow down itself.
	budget := limits.NewBucket(20000, time.Second/2000)
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	for {
		now := time.Now()
		if passed(s.deadline, now) || passed(s.authDeadline, now) {
			return nil
		}
		if err := s.sync(ctx, now); err != nil {
			return err
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-tick.C:
			continue
		case frame, open := <-frames:
			if !open {
				return nil
			}
			more, err := s.frame(ctx, frame)
			if err != nil || !more {
				return err
			}
		}
		if !budget.Take(s.w.clock()) && !sleep(ctx, 50*time.Millisecond) {
			return ctx.Err()
		}
	}
}

func passed(deadline, now time.Time) bool {
	return !deadline.IsZero() && now.After(deadline)
}

// sync brings the subscriptions up to date with the set of chats.
func (s *session) sync(ctx context.Context, now time.Time) error {
	again := len(s.refused) > 0 && !now.Before(s.askAt)
	if s.deadline.IsZero() && s.authDeadline.IsZero() && !now.Before(s.syncAt) &&
		(again || s.w.changed(s.current)) {
		labels, version := s.w.labels()
		s.current = version
		s.syncAt = now.Add(time.Second)
		if again {
			clear(s.refused)
			s.countRefused()
		} else if len(s.refused) > 0 {
			// The relay is asked for new chats meanwhile, but not each second.
			s.syncAt = now.Add(shortestPatience / 2)
			labels = slices.DeleteFunc(labels, func(l label) bool { return s.refused[l] })
		}
		previous := make([][]label, len(s.topics))
		for i, topic := range s.topics {
			previous[i] = topic.labels
		}
		var active []subscription
		for _, block := range batches(previous, labels, s.w.blocks) {
			at := slices.IndexFunc(s.topics, func(t subscription) bool {
				return slices.Equal(t.labels, block)
			})
			if at >= 0 {
				active = append(active, s.topics[at])
				continue
			}
			s.seq++
			topic := subscription{fmt.Sprintf("watch-%d", s.seq), block}
			request := []any{"REQ", topic.name}
			for part := range slices.Chunk(block, 100) {
				request = append(request, filter{
					Kinds: []int{kindGroup}, H: part, Since: time.Now().Unix(),
				})
			}
			if err := s.send(ctx, request...); err != nil {
				return err
			}
			active = append(active, topic)
		}
		s.retired = nil
		for _, topic := range s.topics {
			if find(active, topic.name) < 0 {
				s.retired = append(s.retired, topic)
			}
		}
		s.topics = active
		s.deadline = now.Add(syncTimeout)
	}
	// During a rollover the old filters still feed live events.
	if !s.deadline.IsZero() {
		for _, topic := range s.topics {
			if !s.live[topic.name] {
				return nil
			}
		}
		for _, topic := range s.retired {
			if err := s.send(ctx, "CLOSE", topic.name); err != nil {
				return err
			}
			delete(s.live, topic.name)
		}
		s.retired = nil
		s.deadline = time.Time{}
	}
	return nil
}

func (w *Watcher) changed(version int64) bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.version != version
}

// frame handles a message of the relay. It returns false to leave the relay. A message that makes
// no sense is skipped.
func (s *session) frame(ctx context.Context, frame []byte) (bool, error) {
	data := elements(frame)
	if len(data) < 2 {
		return true, nil
	}
	kind, err1 := common.Text(data[0])
	sub, err2 := common.Text(data[1])
	if err1 != nil || err2 != nil {
		return true, nil
	}
	isPage := s.controlPage != "" && sub == s.controlPage
	switch kind {
	case "AUTH":
		if !s.authAt.IsZero() && time.Since(s.authAt) < 5*time.Second {
			return true, nil
		}
		id, proof, err := authEvent(s.url, sub, time.Now().Unix())
		if err != nil {
			return true, nil
		}
		s.authID, s.authAt = id, time.Now()
		return true, s.send(ctx, "AUTH", proof)
	case "OK":
		if sub != s.authID || s.authID == "" || len(data) < 3 {
			return true, nil
		}
		s.authID = ""
		if data[2].Kind() != 't' {
			return false, nil
		}
		return true, s.restart(ctx)
	case "CLOSED":
		return s.closed(sub, isPage, data), nil
	case "EOSE":
		if isPage {
			return true, s.endOfPage(ctx, sub)
		}
		if find(s.topics, sub) >= 0 {
			s.live[sub] = true
		}
	case "EVENT":
		if len(data) >= 3 {
			s.event(sub, isPage, data[2])
		}
	}
	return true, nil
}

// restart asks for everything again, now as an authenticated client.
func (s *session) restart(ctx context.Context) error {
	if s.controlPage != "" && s.controlPage != "control" {
		if err := s.send(ctx, "CLOSE", s.controlPage); err != nil {
			return err
		}
	}
	s.controlSince = time.Now().Unix() - common.Lease - 600
	s.controlPages = 0
	s.controlLive = false
	if err := s.requestControl(ctx, "control", nil, controlPage); err != nil {
		return err
	}
	for _, topic := range append(slices.Clone(s.topics), s.retired...) {
		if err := s.send(ctx, "CLOSE", topic.name); err != nil {
			return err
		}
	}
	s.topics, s.retired = nil, nil
	clear(s.live)
	clear(s.refused)
	s.countRefused()
	s.deadline, s.authDeadline, s.syncAt = time.Time{}, time.Time{}, time.Time{}
	s.current = -1
	return nil
}

func (s *session) closed(sub string, isPage bool, data []jsontext.Value) bool {
	topic, retired := find(s.topics, sub), find(s.retired, sub)
	if sub != "control" && !isPage && topic < 0 && retired < 0 {
		return true
	}
	reason := ""
	if len(data) > 2 {
		reason, _ = common.Text(data[2])
	}
	if s.authID != "" || strings.HasPrefix(reason, "auth-required:") {
		s.authDeadline = time.Now().Add(authTimeout)
		return true
	}
	switch {
	case sub != "control" && isPage:
		s.controlPage = ""
	case retired >= 0:
		s.retired = slices.Delete(s.retired, retired, retired+1)
		delete(s.live, sub)
	case topic >= 0:
		// Keep what this subscription was to replace.
		lost := s.topics[topic].labels
		s.topics = slices.Delete(s.topics, topic, topic+1)
		delete(s.live, sub)
		s.retired = slices.DeleteFunc(s.retired, func(old subscription) bool {
			for _, l := range old.labels {
				if slices.Contains(lost, l) {
					s.topics = append(s.topics, old)
					return true
				}
			}
			return false
		})
		s.refuse(lost, time.Now())
	default:
		return false
	}
	return true
}

func (s *session) countRefused() {
	s.w.mu.Lock()
	defer s.w.mu.Unlock()
	s.w.refused[s.url] = len(s.refused)
}

// refuse remembers chats without a subscription and plans to ask for them again. The pause doubles
// as long as the relay closes the new subscriptions soon.
func (s *session) refuse(lost []label, now time.Time) {
	for _, l := range lost {
		if !slices.ContainsFunc(s.topics, func(t subscription) bool { return slices.Contains(t.labels, l) }) {
			s.refused[l] = true
		}
	}
	s.countRefused()
	if len(s.refused) == 0 || now.Before(s.askAt) {
		return // several blocks can end at once
	}
	if s.patience == 0 || now.Sub(s.askAt) > s.patience {
		s.patience = shortestPatience
	} else {
		s.patience = min(2*s.patience, longestPatience)
	}
	s.askAt = now.Add(s.patience + s.w.uniform(s.patience/4))
}

func (s *session) endOfPage(ctx context.Context, sub string) error {
	if sub == "control" {
		s.controlLive = true
	} else if err := s.send(ctx, "CLOSE", sub); err != nil {
		return err
	}
	s.controlPage = ""
	s.w.mu.Lock()
	alive := s.w.alive
	s.w.mu.Unlock()
	// Commands from before the last shutdown are already in the database. A flood then cannot hide
	// the new ones for long.
	if oldest := s.controlOldest; s.controlCount >= s.controlLimit && oldest != nil &&
		s.controlPages < maxControlPages && *oldest > alive-86400 {
		through, size := *oldest, controlPage
		switch {
		case s.controlUntil == nil || *oldest < *s.controlUntil:
		case s.controlLimit < 512:
			// One second fills the whole page.
			size = 2 * s.controlLimit
		case *oldest > s.controlSince:
			through--
		default:
			size = 0
		}
		if size > 0 {
			s.controlSeq++
			name := fmt.Sprintf("control-older-%d", s.controlSeq)
			return s.requestControl(ctx, name, &through, size)
		}
	}
	s.w.mu.Lock()
	s.w.synced[s.url] = true
	s.w.mu.Unlock()
	return nil
}

func (s *session) event(sub string, isPage bool, value jsontext.Value) {
	var allowed []label
	live := s.live[sub]
	if sub == "control" || isPage {
		allowed = []label{s.w.control}
		live = sub == "control" && s.controlLive
	} else if at := find(s.topics, sub); at >= 0 {
		allowed = s.topics[at].labels
	} else if at := find(s.retired, sub); at >= 0 {
		allowed = s.retired[at].labels
	} else {
		return
	}
	event, err := parseEvent(value)
	if err != nil {
		return
	}
	if isPage {
		created, found := event.labeled(s.w.control)
		if found && s.controlSince <= created &&
			(s.controlUntil == nil || created <= *s.controlUntil) {
			s.controlCount++
			if s.controlOldest == nil || created < *s.controlOldest {
				s.controlOldest = &created
			}
		}
	}
	// Whatever is wrong with the event, the relay may have better ones.
	_ = s.w.observe(event, live, func(l label) bool { return slices.Contains(allowed, l) })
}
