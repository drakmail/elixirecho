package lists

import (
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"slices"
	"time"

	"echo/push/internal/common"
)

// Remote says where a signed list is published and which keys may sign it: the primary one, then the
// backup. The format is that of push_remote.json in the app. While both are empty, nothing is
// downloaded.
type Remote struct {
	Addresses []string `json:"addresses"`
	Keys      []string `json:"keys"`
}

// Everybody can calculate the secret parts of these keys, see TestNobodyTrustsTheKeysOfTheTests. The
// check of a release refuses the same ones.
var testKeys = []string{
	"gbFQ11tQeYHAdgVOimYGMcjBAV6bcmMT6gc2i3M9VRc",
	"STxMpbO3cpuVfGpviz6i34a75OyQEyKxM-VCtrhs5kY",
	"CZEiU8VLZjHi7PCF3MffYdfRdsUJMKIyQhuwTf4rF7g",
}

func ParseRemote(text []byte) (*Remote, error) {
	r := &Remote{}
	fields, err := common.Object(text)
	if err != nil || len(fields) != 2 || json.Unmarshal(text, r, json.RejectUnknownMembers(true)) != nil {
		return nil, errors.New("the place of the list needs the fields addresses and keys")
	}
	if len(r.Addresses) == 0 && len(r.Keys) == 0 {
		return r, nil
	}
	if len(r.Addresses) != 2 || len(r.Keys) != 2 || r.Addresses[0] == r.Addresses[1] || r.Keys[0] == r.Keys[1] {
		return nil, errors.New("a signed list needs two different addresses and two different keys")
	}
	for _, key := range r.Keys {
		if raw, err := common.Decode(key); err != nil || len(raw) != 32 {
			return nil, fmt.Errorf("%q is not a public key", key)
		}
		if slices.Contains(testKeys, key) {
			return nil, fmt.Errorf("%s is a test key, and everybody can sign with it", key)
		}
	}
	for _, address := range r.Addresses {
		u, err := url.Parse(address)
		if err != nil || u.Scheme != "https" || CheckHost(u.Host) != nil || common.IsOnionHost(u.Host) ||
			u.User != nil || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || len(u.Path) < 2 ||
			u.String() != address {
			return nil, fmt.Errorf("%q is not a public https address of a file", address)
		}
	}
	return r, nil
}

const fetchTime = time.Minute

// Download reads a file of a limited size. The transport leads through Tor. A redirect is an error.
func Download(ctx context.Context, transport http.RoundTripper, address string, limit int) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, fetchTime)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, "GET", address, nil)
	if err != nil {
		return nil, err
	}
	// The same for every server and every version, like in the app.
	request.Header.Set("User-Agent", "Echo")
	request.Header.Set("Accept-Encoding", "identity")
	client := &http.Client{
		Transport:     transport,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	response, err := client.Do(request)
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("%s answers HTTP %d", request.URL.Host, response.StatusCode)
	}
	file, err := io.ReadAll(io.LimitReader(response.Body, int64(limit)+1))
	if err != nil {
		return nil, err
	}
	if len(file) > limit {
		return nil, fmt.Errorf("the file at %s is too long", request.URL.Host)
	}
	return file, nil
}
