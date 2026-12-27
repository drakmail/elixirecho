// Package watcher observes Nostr #h tags without joining a chat or receiving any MLS keys.
//
// A phone gives it a chat label and a sealed envelope for a Gateway. The Watcher cannot open that
// envelope: this package has neither the key nor the format of the address inside.
package watcher

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"regexp"
	"strconv"
	"strings"
	"unicode/utf8"

	"github.com/btcsuite/btcd/btcec/v2"
	"github.com/btcsuite/btcd/btcec/v2/schnorr"

	"echo/push/internal/common"
)

const (
	loud       = "echo/wake/v1|"
	quiet      = "echo/quiet/v1|"
	kindGroup  = 445
	kindAuth   = 22242
	maxContent = 131072
)

type (
	hash  [32]byte
	label [16]byte
)

func (h hash) String() string  { return hex.EncodeToString(h[:]) }
func (l label) String() string { return hex.EncodeToString(l[:]) }

func parseLabel(text string) (l label, err error) {
	if !common.IsHex(text, 32) {
		return l, common.ErrRejected
	}
	_, err = hex.Decode(l[:], []byte(text))
	return l, err
}

// parseHash reads digits of either case. The ID of an event also covers their spelling.
func parseHash(text string) (h hash, err error) {
	if len(text) != 64 {
		return h, common.ErrRejected
	}
	if _, err = hex.Decode(h[:], []byte(text)); err != nil {
		return h, common.ErrRejected
	}
	return h, nil
}

// rawEvent has the fields as a relay sent them. Any of them can be missing or have a wrong type.
type rawEvent struct {
	ID        jsontext.Value `json:"id"`
	PubKey    jsontext.Value `json:"pubkey"`
	CreatedAt jsontext.Value `json:"created_at"`
	Kind      jsontext.Value `json:"kind"`
	Tags      jsontext.Value `json:"tags"`
	Content   jsontext.Value `json:"content"`
	Sig       jsontext.Value `json:"sig"`
}

func parseEvent(value jsontext.Value) (*rawEvent, error) {
	if value.Kind() != '{' {
		return nil, common.ErrRejected
	}
	event := &rawEvent{}
	if err := json.Unmarshal(value, event, common.Lenient); err != nil {
		return nil, common.ErrRejected
	}
	return event, nil
}

// labeled tells whether an event claims to have this label, and when it was made. Nothing is
// verified: a page of the history has these events even if they are no good.
func (e *rawEvent) labeled(want label) (created int64, found bool) {
	kind, err := common.Integer(e.Kind)
	if err != nil || kind != kindGroup {
		return 0, false
	}
	if created, err = common.Integer(e.CreatedAt); err != nil {
		return 0, false
	}
	for _, tag := range elements(e.Tags) {
		if items := elements(tag); len(items) >= 2 {
			name, err := common.Text(items[0])
			if err != nil || name != "h" {
				continue
			}
			if value, err := common.Text(items[1]); err == nil && value == want.String() {
				return created, true
			}
		}
	}
	return 0, false
}

func elements(value jsontext.Value) []jsontext.Value {
	var items []jsontext.Value
	if value.Kind() != '[' || json.Unmarshal(value, &items, common.Lenient) != nil {
		return nil
	}
	return items
}

// event is a verified one.
type event struct {
	id      hash
	pubkey  hash
	created int64
	label   label
	content string
}

// An integer may have a plus and underscores. The recorded answers in golden.json have them too.
var looseNumber = regexp.MustCompile(`^\+?[0-9]+(_[0-9]+)*$`)

func reached(text string, now int64) bool {
	text = strings.TrimSpace(text)
	if !looseNumber.MatchString(text) {
		return false
	}
	text = strings.TrimLeft(strings.ReplaceAll(text, "_", ""), "+0")
	if len(text) > 18 {
		return len(text) <= 4300
	}
	number, err := strconv.ParseInt(text, 10, 64)
	return err == nil && number >= now
}

// verify checks an event of a chat or of the control stream. The signature comes last, because
// anything else is cheaper.
func (e *rawEvent) verify(now int64, allowed func(label) bool) (*event, error) {
	result := &event{}
	kind, err := common.Integer(e.Kind)
	if err != nil || kind != kindGroup {
		return nil, common.ErrRejected
	}
	result.created, err = common.Integer(e.CreatedAt)
	if err != nil || result.created < now-common.Lease-600 || result.created > now+300 {
		return nil, common.ErrRejected
	}
	result.content, err = common.Text(e.Content)
	if err != nil || utf8.RuneCountInString(result.content) > maxContent {
		return nil, common.ErrRejected
	}
	tags := elements(e.Tags)
	if len(tags) < 1 || len(tags) > 64 {
		return nil, common.ErrRejected
	}
	id, err1 := common.Text(e.ID)
	pubkey, err2 := common.Text(e.PubKey)
	sig, err3 := common.Text(e.Sig)
	if err1 != nil || err2 != nil || err3 != nil {
		return nil, common.ErrRejected
	}
	raw := make([]byte, 0, len(e.Content)+len(e.Tags)+128)
	raw = append(raw, "[0,"...)
	if raw, err = common.AppendQuoted(raw, pubkey); err != nil {
		return nil, common.ErrRejected
	}
	raw = append(raw, ',')
	raw = strconv.AppendInt(raw, result.created, 10)
	raw = append(raw, ",445,["...)
	found := false
	for i, tag := range tags {
		items := elements(tag)
		if len(items) < 1 || len(items) > 32 {
			return nil, common.ErrRejected
		}
		if i > 0 {
			raw = append(raw, ',')
		}
		raw = append(raw, '[')
		var name string
		for j, item := range items {
			text, err := common.Text(item)
			if err != nil {
				return nil, common.ErrRejected
			}
			if j == 0 {
				name = text
			} else {
				raw = append(raw, ',')
			}
			if raw, err = common.AppendQuoted(raw, text); err != nil {
				return nil, common.ErrRejected
			}
			if j == 1 && name == "h" {
				if found {
					return nil, common.ErrRejected
				}
				if result.label, err = parseLabel(text); err != nil {
					return nil, err
				}
				found = true
			}
			if j == 1 && name == "expiration" && !reached(text, now) {
				return nil, common.ErrRejected
			}
		}
		if len(items) == 1 && (name == "h" || name == "expiration") {
			return nil, common.ErrRejected
		}
		raw = append(raw, ']')
	}
	raw = append(raw, "],"...)
	if raw, err = common.AppendQuoted(raw, result.content); err != nil {
		return nil, common.ErrRejected
	}
	raw = append(raw, ']')
	if !found || allowed != nil && !allowed(result.label) {
		return nil, common.ErrRejected
	}
	result.id = sha256.Sum256(raw)
	if id != result.id.String() {
		return nil, common.ErrRejected
	}
	if result.pubkey, err = parseHash(pubkey); err != nil {
		return nil, err
	}
	public, err := schnorr.ParsePubKey(result.pubkey[:])
	if err != nil {
		return nil, common.ErrRejected
	}
	bytes, err := hex.DecodeString(sig)
	if err != nil {
		return nil, common.ErrRejected
	}
	signature, err := schnorr.ParseSignature(bytes)
	if err != nil || !signature.Verify(result.id[:], public) {
		return nil, common.ErrRejected
	}
	return result, nil
}

// authEvent is a NIP-42 proof. A fresh, unrelated identity for each challenge.
func authEvent(url, challenge string, now int64) (id string, proof any, err error) {
	if n := utf8.RuneCountInString(challenge); n < 1 || n > 1024 {
		return "", nil, common.ErrRejected
	}
	return signed(kindAuth, now, [][]string{{"relay", url}, {"challenge", challenge}}, "")
}

// signed makes an event with a new key.
func signed(kind int, now int64, tags [][]string, content string) (id string, made any, err error) {
	key, err := btcec.NewPrivateKey()
	if err != nil {
		return "", nil, err
	}
	public := hex.EncodeToString(schnorr.SerializePubKey(key.PubKey()))
	raw, err := json.Marshal([]any{0, public, now, kind, tags, content})
	if err != nil {
		return "", nil, common.ErrRejected
	}
	sum := sha256.Sum256(raw)
	signature, err := schnorr.Sign(key, sum[:])
	if err != nil {
		return "", nil, err
	}
	id = hex.EncodeToString(sum[:])
	return id, struct {
		ID        string     `json:"id"`
		PubKey    string     `json:"pubkey"`
		Kind      int        `json:"kind"`
		CreatedAt int64      `json:"created_at"`
		Tags      [][]string `json:"tags"`
		Content   string     `json:"content"`
		Sig       string     `json:"sig"`
	}{id, public, kind, now, tags, content, hex.EncodeToString(signature.Serialize())}, nil
}

// marked recognizes a mark. Members choose the one-time key of an event so that this hash starts
// with 12 zero bits.
//
// Anyone without the secret of the chat sees an ordinary random key. A stranger hits the mark once
// in 4096 events and does not learn when. The quiet kind of mark is for receipts and reactions,
// which wake nobody.
func marked(wake *hash, pubkey *hash, kind string) bool {
	mac := hmac.New(sha256.New, wake[:])
	mac.Write([]byte(kind))
	mac.Write(pubkey[:])
	var sum hash
	mac.Sum(sum[:0])
	return sum[0] == 0 && sum[1]>>4 == 0
}

// isMessage tells whether an event may hold a message, judged by the public header of MLS.
//
// Handshakes change the keys of a chat, about once a day for each member. They need no
// notification, and anything else is not readable by any client.
func isMessage(content string) bool {
	if strings.HasPrefix(content, "~blob ") {
		return true
	}
	if len(content) > 88 {
		content = content[:88]
	}
	head, ok := decodeBase64(content)
	if !ok || len(head) < 5 || string(head[:4]) != "\x00\x01\x00\x02" || head[4] >= 64 {
		return false
	}
	at := 4 + 1 + int(head[4]) + 8
	return at < len(head) && head[at] == 1
}

// decodeBase64 needs the exact padding, but does not check the unused bits.
func decodeBase64(text string) ([]byte, bool) {
	if strings.ContainsAny(text, "\r\n") {
		return nil, false // the package would skip them
	}
	raw, err := base64.StdEncoding.DecodeString(text)
	return raw, err == nil
}
