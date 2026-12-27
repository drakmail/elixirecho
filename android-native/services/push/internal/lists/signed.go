// Package lists has the two signed lists of servers: a short one for the phones and one for the
// servers themselves. Whoever publishes the files is not trusted, everything depends on the
// signature.
package lists

import (
	"bytes"
	"crypto/ed25519"
	"encoding/json/v2"
	"errors"
	"fmt"
	"regexp"
	"slices"
	"strconv"

	"echo/push/internal/common"
)

// Kind is one of the two lists. Neither can be taken for the other: the first line is different, and
// so is what the signature covers.
type Kind struct {
	Name    string // for messages and names of files
	Limit   int    // bytes of a whole file
	magic   string
	context string
	head    *regexp.Regexp
}

func newKind(name, magic, context string, limit int) *Kind {
	return &Kind{name, limit, magic, context, regexp.MustCompile(`^` + magic + ` 1\n` +
		`version ([1-9][0-9]{0,11})\n` +
		`key ([A-Za-z0-9_-]{43})\n` +
		`signature ([A-Za-z0-9_-]{86})\n\n`)}
}

var (
	// Phones is the list of PushCatalog.kt and catalog.py. The app refuses any change of its format.
	Phones = newKind("phones", "echo-push-catalog", "echo/push/catalog/v1|", 65536)
	// Servers also says how the servers reach each other. 64 servers of each kind fit even with the
	// longest names.
	Servers = newKind("servers", "echo-push-servers", "echo/push/servers/v1|", 131072)
)

// MaxVersion has twelve digits.
const MaxVersion = 999999999999

// Stamp tells which of two lists counts. Key is the place of the key among our own. A later key
// replaces the earlier ones for good, whatever the versions are: who has stolen the primary key can
// sign any version with it. For the same key the higher version counts.
type Stamp struct {
	Key     int
	Version int64
}

func (a Stamp) Less(b Stamp) bool {
	return a.Key < b.Key || a.Key == b.Key && a.Version < b.Version
}

// Sign makes the whole file.
func (k *Kind) Sign(key ed25519.PrivateKey, version int64, payload []byte) ([]byte, error) {
	if version < 1 || version > MaxVersion {
		return nil, fmt.Errorf("the version must be 1 to %d", int64(MaxVersion))
	}
	file := fmt.Appendf(nil, "%s 1\nversion %d\nkey %s\nsignature %s\n\n", k.magic, version,
		common.Encode(key.Public().(ed25519.PublicKey)),
		common.Encode(ed25519.Sign(key, k.covered(strconv.FormatInt(version, 10), payload))))
	file = append(file, payload...)
	if len(file) > k.Limit {
		return nil, fmt.Errorf("the signed list is longer than %d bytes", k.Limit)
	}
	return file, nil
}

func (k *Kind) covered(version string, payload []byte) []byte {
	return append([]byte(k.context+version+"|"), payload...)
}

// Stamp is what a file says about itself. Nothing is verified. It fails if the key is not one of ours.
func (k *Kind) Stamp(file []byte, keys []string) (Stamp, error) {
	head := k.head.FindSubmatch(file)
	if len(file) > k.Limit || head == nil {
		return Stamp{}, errors.New("this is not a signed list for " + k.Name)
	}
	place := slices.Index(keys, string(head[2]))
	if place < 0 {
		return Stamp{}, fmt.Errorf("the key %s is not among the known ones", head[2])
	}
	version, err := strconv.ParseInt(string(head[1]), 10, 64)
	return Stamp{place, version}, err
}

// open checks the signature and returns the exact text that it covers.
func (k *Kind) open(file []byte, keys []string) (Stamp, []byte, error) {
	stamp, err := k.Stamp(file, keys)
	if err != nil {
		return stamp, nil, err
	}
	head := k.head.FindSubmatch(file)
	payload := file[len(head[0]):]
	public, err1 := common.Decode(string(head[2]))
	signature, err2 := common.Decode(string(head[3]))
	if err1 != nil || err2 != nil || len(public) != ed25519.PublicKeySize ||
		!ed25519.Verify(public, k.covered(string(head[1]), payload), signature) {
		return stamp, nil, errors.New("wrong signature")
	}
	return stamp, payload, nil
}

// OpenPhones has the checks of the app.
func OpenPhones(file []byte, keys []string) (*common.Catalog, Stamp, error) {
	stamp, payload, err := Phones.open(file, keys)
	if err != nil {
		return nil, stamp, err
	}
	catalog := &common.Catalog{}
	if string(payload) != noServers {
		if catalog, err = common.ParseCatalog(payload); err != nil {
			return nil, stamp, err
		}
	}
	return catalog, stamp, oneSpelling(catalog, payload)
}

// OpenServers checks everything in a list for servers.
func OpenServers(file []byte, keys []string) (*List, Stamp, error) {
	stamp, payload, err := Servers.open(file, keys)
	if err != nil {
		return nil, stamp, err
	}
	list, err := ParseList(payload)
	return list, stamp, err
}

const noServers = `{"watchers":[],"gateways":[]}`

// oneSpelling refuses a repeated or unknown field, another order and a single space too much.
func oneSpelling(value any, text []byte) error {
	want, err := json.Marshal(value)
	if err == nil && !bytes.Equal(want, text) {
		err = errors.New("the list must have another spelling")
	}
	return err
}
