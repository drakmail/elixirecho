// Package testkit plays phones, members of a chat and relays, for tests only. All identities are
// ephemeral.
package testkit

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json/v2"
	"errors"
	"maps"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/btcsuite/btcd/btcec/v2"
	"github.com/btcsuite/btcd/btcec/v2/schnorr"
	"github.com/coder/websocket"

	"echo/push/internal/common"
)

const (
	Loud  = "echo/wake/v1|"
	Quiet = "echo/quiet/v1|"

	LeaseContext    = "echo/push/v2/lease"
	DeliveryContext = "echo/push/v2/delivery"
	Prefix          = "echo-push:2:"
)

type Fields = map[string]any

func Bytes(size int) []byte {
	data := make([]byte, size)
	rand.Read(data)
	return data
}

// Fake gives the same value as the function with this name in golden.py.
func Fake(kind string, number, size int) []byte {
	sum := sha256.Sum256([]byte(kind + strconv.Itoa(number)))
	return sum[:size]
}

// With returns a changed copy.
func With(fields Fields, changes ...Fields) Fields {
	result := maps.Clone(fields)
	for _, change := range changes {
		maps.Copy(result, change)
	}
	return result
}

func JSON(t testing.TB, value any) []byte {
	t.Helper()
	data, err := json.Marshal(value, json.Deterministic(true))
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func Seal(t testing.TB, public common.Public, value any, context string) string {
	t.Helper()
	box, err := common.Seal(public, JSON(t, value), context)
	if err != nil {
		t.Fatal(err)
	}
	return box
}

// Servers is a pair of operators and one phone.
type Servers struct {
	W, G  *common.Keys
	Phone *ecdh.PrivateKey
	Sub   Fields
}

const Endpoint = "https://fcm.googleapis.com/wp/test"

func NewServers(t testing.TB) *Servers {
	t.Helper()
	w, err := common.NewKeys(common.RoleWatcher, "Alpha")
	if err != nil {
		t.Fatal(err)
	}
	g, err := common.NewKeys(common.RoleGateway, "Beta")
	if err != nil {
		t.Fatal(err)
	}
	return Phones(t, w, g)
}

func Phones(t testing.TB, w, g *common.Keys) *Servers {
	t.Helper()
	phone, err := ecdh.P256().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return &Servers{w, g, phone, Fields{
		"endpoint": Endpoint,
		"auth":     common.Encode(Bytes(16)),
		"p256dh":   common.Encode(phone.PublicKey().Bytes()),
		"gateway":  g.Public.ID,
		"expires":  time.Now().Unix() + 13*86400,
	}}
}

// Grant is a new envelope with the address of the phone.
func (s *Servers) Grant(t testing.TB, changes ...Fields) string {
	t.Helper()
	return Seal(t, s.G.Public, With(s.Sub, changes...), DeliveryContext)
}

// Command is an envelope for the Watcher.
func (s *Servers) Command(t testing.TB, fields Fields) string {
	t.Helper()
	return Prefix + Seal(t, s.W.Public, fields, LeaseContext)
}

// Event is what a relay sends.
type Event struct {
	ID        string     `json:"id"`
	PubKey    string     `json:"pubkey"`
	CreatedAt int64      `json:"created_at"`
	Kind      int        `json:"kind"`
	Tags      [][]string `json:"tags"`
	Content   string     `json:"content"`
	Sig       string     `json:"sig"`
}

// MLS is the public header of an MLS PrivateMessage, then noise.
func MLS(contentType byte) string {
	head := append([]byte{0, 1, 0, 2, 16}, Bytes(16)...)
	head = append(append(head, make([]byte, 8)...), contentType)
	return base64.StdEncoding.EncodeToString(append(head, Bytes(200)...))
}

func Key(t testing.TB) *btcec.PrivateKey {
	t.Helper()
	key, err := btcec.NewPrivateKey()
	if err != nil {
		t.Fatal(err)
	}
	return key
}

func PubKey(key *btcec.PrivateKey) [32]byte {
	return [32]byte(schnorr.SerializePubKey(key.PubKey()))
}

// Sign makes an event for a chat. Without a key it gets a new one, like every event of Echo.
func Sign(t testing.TB, tag, content string, at time.Time, key *btcec.PrivateKey) Event {
	t.Helper()
	if key == nil {
		key = Key(t)
	}
	public := PubKey(key)
	event := Event{
		PubKey: hex.EncodeToString(public[:]), CreatedAt: at.Unix(), Kind: 445, Content: content,
		Tags: [][]string{
			{"h", tag}, {"expiration", strconv.FormatInt(at.Unix()+common.Lease, 10)},
		},
	}
	id := sha256.Sum256(JSON(t, []any{0, event.PubKey, event.CreatedAt, 445, event.Tags, content}))
	signature, err := schnorr.Sign(key, id[:])
	if err != nil {
		t.Fatal(err)
	}
	event.ID = hex.EncodeToString(id[:])
	event.Sig = hex.EncodeToString(signature.Serialize())
	return event
}

// Marked is written a second time here, so that the tests do not trust the code under test.
func Marked(wake, pubkey [32]byte, kind string) bool {
	mac := hmac.New(sha256.New, wake[:])
	mac.Write(append([]byte(kind), pubkey[:]...))
	return strings.HasPrefix(hex.EncodeToString(mac.Sum(nil)), "000")
}

// MemberKey does what Echo for Android does before it signs a message.
func MemberKey(t testing.TB, wake [32]byte, kind string) *btcec.PrivateKey {
	t.Helper()
	key := Key(t)
	var one, step btcec.ModNScalar
	var generator, point, next btcec.JacobianPoint
	one.SetInt(1)
	btcec.ScalarBaseMultNonConst(&one, &generator)
	key.PubKey().AsJacobian(&point)
	for {
		step.Add(&one)
		btcec.AddNonConst(&point, &generator, &next)
		next.ToAffine()
		point = next
		if Marked(wake, *point.X.Bytes(), kind) {
			step.Add(&key.Key)
			return btcec.PrivKeyFromScalar(&step)
		}
	}
}

// MarkedBytes is enough where nobody checks a signature, and much faster than a key.
func MarkedBytes(wake [32]byte, kind string) [32]byte {
	for {
		if found := [32]byte(Bytes(32)); Marked(wake, found, kind) {
			return found
		}
	}
}

// Peer is the relay's end of a connection.
type Peer struct {
	t    testing.TB
	ctx  context.Context
	conn *websocket.Conn
}

// Frame is a message of the Watcher.
type Frame struct {
	Kind, Sub string
	Rest      []any
}

// Labels are the chats of one filter.
func (f Frame) Labels(filter int) []string {
	var result []string
	if len(f.Rest) > filter {
		if fields, ok := f.Rest[filter].(map[string]any); ok {
			list, _ := fields["#h"].([]any)
			for _, item := range list {
				result = append(result, item.(string))
			}
		}
	}
	return result
}

func (f Frame) Number(name string) (int64, bool) {
	value, found := f.Rest[0].(map[string]any)[name].(float64)
	return int64(value), found
}

// Receive returns false when the Watcher has gone.
func (p *Peer) Receive() (Frame, bool) {
	_, data, err := p.conn.Read(p.ctx)
	if err != nil {
		return Frame{}, false
	}
	var parts []any
	if err := json.Unmarshal(data, &parts); err != nil || len(parts) < 2 {
		p.t.Errorf("not a frame: %.200s", data)
		return Frame{}, false
	}
	sub, _ := parts[1].(string)
	if sub == "" {
		return Frame{Kind: parts[0].(string), Rest: parts[1:]}, true
	}
	return Frame{parts[0].(string), sub, parts[2:]}, true
}

// Send ignores a closed connection.
func (p *Peer) Send(parts ...any) {
	p.Raw(JSON(p.t, parts))
}

func (p *Peer) Raw(data []byte) {
	_ = p.conn.Write(p.ctx, websocket.MessageText, data)
}

func (p *Peer) Close() {
	_ = p.conn.Close(websocket.StatusNormalClosure, "")
}

// Relay starts a relay on this computer. The function talks to each client.
func Relay(t testing.TB, talk func(*Peer)) string {
	t.Helper()
	server := httptest.NewServer(relay(t, talk))
	t.Cleanup(server.Close)
	return "ws" + strings.TrimPrefix(server.URL, "http")
}

func relay(t testing.TB, talk func(*Peer)) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		conn.SetReadLimit(1 << 20)
		talk(&Peer{t, r.Context(), conn})
	})
}

// PipedRelay is a relay for simulated time. Only the returned client can reach it, at any address.
func PipedRelay(t testing.TB, talk func(*Peer)) *http.Client {
	t.Helper()
	pipes := NewPipes()
	server := &http.Server{Handler: relay(t, talk)}
	go server.Serve(pipes)
	transport := &http.Transport{DialContext: pipes.Dial}
	t.Cleanup(func() {
		server.Close()
		transport.CloseIdleConnections()
	})
	return &http.Client{Transport: transport}
}

// Decrypt does what a phone does with the body of a Web Push message (RFC 8291 and RFC 8188).
func Decrypt(body, auth []byte, phone *ecdh.PrivateKey) ([]byte, error) {
	if len(body) < 21+65+16 || body[20] != 65 {
		return nil, errors.New("wrong header")
	}
	salt, sender, sealed := body[:16], body[21:86], body[86:]
	if size := binary.BigEndian.Uint32(body[16:20]); len(sealed) > int(size) {
		return nil, errors.New("more than one record")
	}
	other, err := ecdh.P256().NewPublicKey(sender)
	if err != nil {
		return nil, err
	}
	secret, err := phone.ECDH(other)
	if err != nil {
		return nil, err
	}
	mac := func(key []byte, parts ...[]byte) []byte {
		h := hmac.New(sha256.New, key)
		for _, part := range parts {
			h.Write(part)
		}
		return h.Sum(nil)
	}
	input := mac(mac(auth, secret), []byte("WebPush: info\x00"), phone.PublicKey().Bytes(), sender, []byte{1})
	key := mac(salt, input)
	block, err := aes.NewCipher(mac(key, []byte("Content-Encoding: aes128gcm\x00\x01"))[:16])
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	clear, err := gcm.Open(nil, mac(key, []byte("Content-Encoding: nonce\x00\x01"))[:12], sealed, nil)
	if err != nil {
		return nil, err
	}
	clear = bytes.TrimRight(clear, "\x00")
	if len(clear) == 0 || clear[len(clear)-1] != 2 {
		return nil, errors.New("not the last record")
	}
	return clear[:len(clear)-1], nil
}
