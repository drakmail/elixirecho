package testkit

import (
	"encoding/json/v2"
	"slices"
	"sync"
	"testing"
	"time"
)

// Hub is a small relay that keeps events and hands on new ones, for whole runs of the servers.
type Hub struct {
	mu     sync.Mutex
	events []Event
	subs   map[*Peer]map[string][]map[string]any
}

func NewHub(t testing.TB) (*Hub, string) {
	t.Helper()
	h := &Hub{subs: map[*Peer]map[string][]map[string]any{}}
	return h, Relay(t, h.talk)
}

func matches(filters []map[string]any, e Event) bool {
	return slices.ContainsFunc(filters, func(f map[string]any) bool {
		labels, _ := f["#h"].([]any)
		since, _ := f["since"].(float64)
		return slices.Contains(labels, any(e.Tags[0][1])) && float64(e.CreatedAt) >= since
	})
}

func (h *Hub) talk(p *Peer) {
	defer func() {
		h.mu.Lock()
		defer h.mu.Unlock()
		delete(h.subs, p)
	}()
	for {
		frame, open := p.Receive()
		if !open {
			return
		}
		if frame.Kind == "EVENT" {
			var e Event
			if err := json.Unmarshal(JSON(p.t, frame.Rest[0]), &e); err != nil {
				p.t.Error(err)
				return
			}
			h.Publish(e)
			p.Send("OK", e.ID, true, "")
			continue
		}
		h.mu.Lock()
		if h.subs[p] == nil {
			h.subs[p] = map[string][]map[string]any{}
		}
		switch frame.Kind {
		case "CLOSE":
			delete(h.subs[p], frame.Sub)
		case "REQ":
			var filters []map[string]any
			for _, item := range frame.Rest {
				filters = append(filters, item.(map[string]any))
			}
			h.subs[p][frame.Sub] = filters
			for _, e := range h.events {
				if matches(filters, e) {
					p.Send("EVENT", frame.Sub, e)
				}
			}
			p.Send("EOSE", frame.Sub)
		}
		h.mu.Unlock()
	}
}

// Publish hands an event to everybody who has asked for its chat.
func (h *Hub) Publish(e Event) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.events = append(h.events, e)
	for p, subs := range h.subs {
		for name, filters := range subs {
			if matches(filters, e) {
				p.Send("EVENT", name, e)
			}
		}
	}
}

// Observed tells whether somebody listens to a chat.
func (h *Hub) Observed(tag string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, subs := range h.subs {
		for _, filters := range subs {
			for _, f := range filters {
				if labels, _ := f["#h"].([]any); slices.Contains(labels, any(tag)) {
					return true
				}
			}
		}
	}
	return false
}

// Eventually waits for something that another process does.
func Eventually(t testing.TB, what string, limit time.Duration, check func() bool) {
	t.Helper()
	for end := time.Now().Add(limit); !check(); time.Sleep(20 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatalf("no sign of this after %v: %s", limit, what)
		}
	}
}
