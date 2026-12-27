package watcher

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/limits"
	"echo/push/internal/tor"
)

// Destination is how to reach one Gateway.
type Destination struct {
	URL   string
	Token string
}

// GatewayURL checks an address: an onion service, or HTTPS for an operator who cannot run one.
func GatewayURL(text string) error {
	dest, err := url.Parse(text)
	if err != nil {
		return errors.New("the address of the Gateway is damaged")
	}
	port := dest.Port()
	onion := dest.Scheme == "http" && (port == "" || port == "80") &&
		common.IsOnionHost(strings.ToLower(dest.Hostname()))
	tls := dest.Scheme == "https" && (port == "" || port == "443") && dest.Hostname() != ""
	if !onion && !tls || dest.Path != "/v2/push" || dest.RawPath != "" || dest.User != nil ||
		dest.RawQuery != "" || dest.ForceQuery || dest.Fragment != "" {
		return errors.New("the Gateway needs http://….onion/v2/push or https://…/v2/push")
	}
	return nil
}

// Links has the way to each Gateway. The operator chooses them, or the signed list does, and they can
// change at any time.
type Links struct {
	client *http.Client
	warn   func(string)

	mu       sync.Mutex
	gateways map[string]*link
}

type link struct {
	Destination
	warned   time.Time
	answered time.Time // the last answer that shows a working Gateway
	refused  int       // the status of the last answer if it was another one
	failures int       // requests in a row without any answer
	askAt    time.Time // when to ask whether it still works
}

// NewLinks sends envelopes through the SOCKS proxy of Tor, which also resolves the names. There is no
// fallback and no redirect. A Gateway that answers with something unexpected is reported at most once
// an hour, without any subscription data.
func NewLinks(socks string, warn func(string)) (*Links, error) {
	transport, err := tor.Transport(socks)
	if err != nil {
		return nil, err
	}
	return &Links{
		client: &http.Client{
			Timeout:       45 * time.Second,
			Transport:     transport,
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
		warn: warn, gateways: map[string]*link{},
	}, nil
}

// Set replaces the Gateways. What is known about the others stays.
func (l *Links) Set(gateways map[string]Destination) {
	l.mu.Lock()
	defer l.mu.Unlock()
	for id := range l.gateways {
		if _, found := gateways[id]; !found {
			delete(l.gateways, id)
		}
	}
	for id, destination := range gateways {
		if old := l.gateways[id]; old == nil || old.Destination != destination {
			l.gateways[id] = &link{Destination: destination}
		}
	}
}

func (l *Links) find(id string) *link {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.gateways[id]
}

// Forward hands an envelope to a Gateway, see the type Forward.
func (l *Links) Forward(ctx context.Context, id, box, code string) error {
	gateway := l.find(id)
	if gateway == nil {
		return nil
	}
	body, err := json.Marshal(struct {
		Box  string `json:"box"`
		Code string `json:"code,omitzero"`
	}{box, code})
	if err != nil {
		return err
	}
	status, header, err := l.post(ctx, gateway, body)
	if err != nil {
		return err
	}
	switch {
	case status == http.StatusTooManyRequests || status == http.StatusServiceUnavailable:
		return &limits.Busy{After: limits.RetryAfter(header)}
	case status >= 500:
		return errors.New("the Gateway has failed")
	case status != http.StatusAccepted:
		l.mu.Lock()
		defer l.mu.Unlock()
		if gateway.warned.IsZero() || time.Since(gateway.warned) >= time.Hour {
			gateway.warned = time.Now()
			l.warn(fmt.Sprintf("Gateway %s answered HTTP %d", id, status))
		}
	}
	return nil
}

func (l *Links) post(ctx context.Context, gateway *link, body []byte) (int, http.Header, error) {
	request, err := http.NewRequestWithContext(ctx, "POST", gateway.URL, bytes.NewReader(body))
	if err != nil {
		return 0, nil, err
	}
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Authorization", "Bearer "+gateway.Token)
	response, err := l.client.Do(request)
	if err != nil {
		if ctx.Err() == nil {
			l.note(gateway, 0)
		}
		return 0, nil, err
	}
	io.CopyN(io.Discard, response.Body, 4096)
	response.Body.Close()
	l.note(gateway, response.StatusCode)
	return response.StatusCode, response.Header, nil
}
