package watcher

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/proxy"

	"echo/push/internal/common"
	"echo/push/internal/limits"
)

// Destination is how to reach one Gateway. Only the operator chooses it.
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

// NewForward sends envelopes through the SOCKS proxy of Tor, which also resolves the names. There
// is no fallback and no redirect. A Gateway that answers with something unexpected is reported at
// most once an hour, without any subscription data.
func NewForward(gateways map[string]Destination, socks string, warn func(string)) (Forward, error) {
	address, err := url.Parse(socks)
	if err != nil || address.Scheme != "socks5" || address.Hostname() == "" || address.Port() == "" {
		return nil, errors.New("the proxy must look like socks5://127.0.0.1:9050")
	}
	var login *proxy.Auth
	if address.User != nil {
		password, _ := address.User.Password()
		login = &proxy.Auth{User: address.User.Username(), Password: password}
	}
	dialer, err := proxy.SOCKS5("tcp", address.Host, login, &net.Dialer{Timeout: 20 * time.Second})
	if err != nil {
		return nil, err
	}
	tor, ok := dialer.(proxy.ContextDialer)
	if !ok {
		return nil, errors.New("the proxy does not support timeouts")
	}
	client := &http.Client{
		Timeout: 45 * time.Second,
		// Without a setting for proxies the environment does not matter.
		Transport: &http.Transport{
			DialContext:            tor.DialContext,
			TLSHandshakeTimeout:    30 * time.Second,
			IdleConnTimeout:        15 * time.Second,
			MaxIdleConnsPerHost:    20,
			MaxConnsPerHost:        20,
			MaxResponseHeaderBytes: 16384,
			DisableCompression:     true,
		},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	var mu sync.Mutex
	warned := map[string]time.Time{}
	return func(ctx context.Context, id, box, code string) error {
		gateway, found := gateways[id]
		if !found {
			return nil
		}
		body, err := json.Marshal(struct {
			Box  string `json:"box"`
			Code string `json:"code,omitzero"`
		}{box, code})
		if err != nil {
			return err
		}
		request, err := http.NewRequestWithContext(ctx, "POST", gateway.URL, bytes.NewReader(body))
		if err != nil {
			return err
		}
		request.Header.Set("Content-Type", "application/json")
		request.Header.Set("Authorization", "Bearer "+gateway.Token)
		response, err := client.Do(request)
		if err != nil {
			return err
		}
		io.CopyN(io.Discard, response.Body, 4096)
		response.Body.Close()
		switch status := response.StatusCode; {
		case status == http.StatusTooManyRequests || status == http.StatusServiceUnavailable:
			return &limits.Busy{After: limits.RetryAfter(response.Header)}
		case status >= 500:
			return errors.New("the Gateway has failed")
		case status != http.StatusAccepted:
			mu.Lock()
			defer mu.Unlock()
			if last, found := warned[id]; !found || time.Since(last) >= time.Hour {
				warned[id] = time.Now()
				warn(fmt.Sprintf("Gateway %s answered HTTP %d", id, status))
			}
		}
		return nil
	}, nil
}
