package lists

import (
	"bytes"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"echo/push/internal/common"
)

// Request is what an operator sends to the owner of the list. It has nothing secret in it. The
// contact is for the owner alone and never gets into a list.
type Request struct {
	Action  string    `json:"action"` // join or leave
	Made    time.Time `json:"made"`
	Contact string    `json:"contact,omitzero"`
	// Proof is the public Ed25519 key of the server for its requests. Later it shows that a request
	// to replace or to remove this server comes from the same operator.
	Proof   string   `json:"proof"`
	Watcher *Watcher `json:"watcher,omitzero"`
	Gateway *Gateway `json:"gateway,omitzero"`
	// Replaces is the id of the old server if this one takes its place.
	Replaces string `json:"replaces,omitzero"`
}

const (
	Join  = "join"
	Leave = "leave"

	requestContext = "echo/push/request/v1|"
	firstLine      = "ECHO SERVER REQUEST"
	lastLine       = "END OF ECHO SERVER REQUEST"
	maxRequest     = 8192
	maxContact     = 200
)

// signedRequest is the text between the two lines. The signature covers the exact bytes.
type signedRequest struct {
	Request   jsontext.Value `json:"request"`
	Signature string         `json:"signature"`
	Previous  string         `json:"previous,omitzero"` // signature of the replaced server
}

// Server returns the entry and its role.
func (r *Request) Server() (common.Public, string) {
	if r.Watcher != nil {
		return r.Watcher.Public, common.RoleWatcher
	}
	return r.Gateway.Public, common.RoleGateway
}

func (r *Request) check() error {
	if r.Action != Join && r.Action != Leave || (r.Watcher == nil) == (r.Gateway == nil) {
		return errors.New("this request is damaged")
	}
	if r.Replaces != "" && (r.Action != Join || !common.IsHex(r.Replaces, 32)) {
		return errors.New("this request is damaged")
	}
	if err := CheckContact(r.Contact); err != nil {
		return err
	}
	if r.Watcher != nil {
		return r.Watcher.Check()
	}
	return r.Gateway.Check()
}

// CheckContact accepts a short line of text.
func CheckContact(text string) error {
	if !utf8.ValidString(text) || utf8.RuneCountInString(text) > maxContact ||
		strings.ContainsFunc(text, unicode.IsControl) || text != strings.TrimSpace(text) {
		return fmt.Errorf("the contact must be one line of at most %d characters", maxContact)
	}
	return nil
}

// Seal makes the text for a message. The key belongs to the server, and the previous one to the
// server that it replaces.
func (r *Request) Seal(key, previous ed25519.PrivateKey) (string, error) {
	r.Proof = common.Encode(key.Public().(ed25519.PublicKey))
	if err := r.check(); err != nil {
		return "", err
	}
	text, err := json.Marshal(r)
	if err != nil {
		return "", err
	}
	covered := append([]byte(requestContext), text...)
	signed := signedRequest{Request: text, Signature: common.Encode(ed25519.Sign(key, covered))}
	if previous != nil {
		signed.Previous = common.Encode(ed25519.Sign(previous, covered))
	}
	data, err := json.Marshal(signed)
	if err != nil {
		return "", err
	}
	var out strings.Builder
	out.WriteString(firstLine + "\n")
	// Messengers change underscores and pairs of hyphens, so this is the other alphabet.
	for encoded := base64.StdEncoding.EncodeToString(data); encoded != ""; {
		size := min(64, len(encoded))
		out.WriteString(encoded[:size] + "\n")
		encoded = encoded[size:]
	}
	out.WriteString(lastLine + "\n")
	return out.String(), nil
}

// Received is a request whose signature is right.
type Received struct {
	Request
	covered  []byte
	previous []byte
}

// ReadRequests finds all requests in a message. Whatever is around them does not matter, and neither
// do spaces, line breaks and marks of quotation inside.
func ReadRequests(message string) ([]*Received, error) {
	var found []*Received
	for {
		_, rest, more := strings.Cut(message, firstLine)
		if !more {
			break
		}
		body, after, ended := strings.Cut(rest, lastLine)
		if !ended {
			return nil, errors.New("the end of a request is missing")
		}
		r, err := readRequest(body)
		if err != nil {
			return nil, err
		}
		found = append(found, r)
		message = after
	}
	if len(found) == 0 {
		return nil, fmt.Errorf("there is no request. It begins with the line %q", firstLine)
	}
	return found, nil
}

func readRequest(body string) (*Received, error) {
	damaged := errors.New("this request is damaged. Ask for the whole text again")
	encoded := strings.Map(func(c rune) rune {
		if unicode.IsSpace(c) || c == '>' {
			return -1
		}
		return c
	}, body)
	if len(encoded) > maxRequest {
		return nil, damaged
	}
	data, err := base64.StdEncoding.Strict().DecodeString(encoded)
	if err != nil {
		return nil, damaged
	}
	var signed signedRequest
	if err := json.Unmarshal(data, &signed, json.RejectUnknownMembers(true)); err != nil {
		return nil, damaged
	}
	r := &Received{}
	if err := json.Unmarshal(signed.Request, &r.Request, json.RejectUnknownMembers(true)); err != nil {
		return nil, damaged
	}
	r.covered = append([]byte(requestContext), signed.Request...)
	signature, err := common.Decode(signed.Signature)
	if err != nil || !verified(r.Proof, r.covered, signature) {
		return nil, damaged
	}
	if signed.Previous != "" {
		if r.previous, err = common.Decode(signed.Previous); err != nil {
			return nil, damaged
		}
	}
	if (r.previous != nil) != (r.Replaces != "") {
		return nil, damaged
	}
	return r, r.check()
}

func verified(key string, covered, signature []byte) bool {
	public, err := common.Decode(key)
	return err == nil && len(public) == ed25519.PublicKeySize && ed25519.Verify(public, covered, signature)
}

// ComesFrom tells whether the server with this key for requests has signed this one too.
func (r *Received) ComesFrom(proof string) bool {
	if r.Replaces != "" {
		return verified(proof, r.covered, r.previous)
	}
	return bytes.Equal([]byte(proof), []byte(r.Proof))
}
