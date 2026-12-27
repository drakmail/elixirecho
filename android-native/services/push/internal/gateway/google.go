package gateway

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json/v2"
	"errors"
	"io"
	"net"
	"net/http"
	"strings"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/limits"
)

const (
	signalText = "echo:v2"
	signalSize = 64 // Google must not tell a confirmation from a wake-up by its size.
	recordSize = 4096
)

// authorization is the VAPID header of RFC 8292.
func authorization(key *ecdsa.PrivateKey, contact string, now int64) (string, error) {
	claims, err := json.Marshal(struct {
		Audience string `json:"aud"`
		Expires  int64  `json:"exp"`
		Subject  string `json:"sub"`
	}{"https://fcm.googleapis.com", now + 3600, contact})
	if err != nil {
		return "", err
	}
	unsigned := common.Encode([]byte(`{"typ":"JWT","alg":"ES256"}`)) + "." + common.Encode(claims)
	sum := sha256.Sum256([]byte(unsigned))
	r, s, err := ecdsa.Sign(rand.Reader, key, sum[:])
	if err != nil {
		return "", err
	}
	signature := make([]byte, 64)
	r.FillBytes(signature[:32])
	s.FillBytes(signature[32:])
	public, err := key.PublicKey.Bytes()
	if err != nil {
		return "", err
	}
	return "vapid t=" + unsigned + "." + common.Encode(signature) + ", k=" + common.Encode(public), nil
}

// encryptedSignal is the body for Google, readable only by the phone. Its size is constant.
func encryptedSignal(sub *Subscription, code string) ([]byte, error) {
	text := signalText
	if code != "" {
		text += ":" + code
	}
	key, err := ecdh.P256().GenerateKey(rand.Reader)
	if err != nil {
		return nil, err
	}
	salt := make([]byte, 16)
	rand.Read(salt)
	return encrypt(pad(text), sub.key, sub.auth, key, salt)
}

func pad(text string) []byte {
	return []byte(text + strings.Repeat(" ", max(0, signalSize-len(text))))
}

// encrypt makes a single record of RFC 8188 with the keys of RFC 8291.
func encrypt(
	text []byte, phone *ecdh.PublicKey, auth []byte, key *ecdh.PrivateKey, salt []byte,
) ([]byte, error) {
	secret, err := key.ECDH(phone)
	if err != nil {
		return nil, err
	}
	public := key.PublicKey().Bytes()
	info := "WebPush: info\x00" + string(phone.Bytes()) + string(public)
	input, err1 := hkdf.Key(sha256.New, secret, auth, info, 32)
	content, err2 := hkdf.Key(sha256.New, input, salt, "Content-Encoding: aes128gcm\x00", 16)
	nonce, err3 := hkdf.Key(sha256.New, input, salt, "Content-Encoding: nonce\x00", 12)
	if err := errors.Join(err1, err2, err3); err != nil {
		return nil, err
	}
	block, err := aes.NewCipher(content)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	if len(text)+1+gcm.Overhead() > recordSize {
		return nil, errors.New("the text is too long for one record")
	}
	body := make([]byte, 0, 16+4+1+len(public)+len(text)+1+gcm.Overhead())
	body = append(body, salt...)
	body = binary.BigEndian.AppendUint32(body, recordSize)
	body = append(body, byte(len(public)))
	body = append(body, public...)
	const lastRecord = 2
	return gcm.Seal(body, nonce, append(bytes.Clone(text), lastRecord), nil), nil
}

// CheckContact accepts what Google may use to reach the operator.
func CheckContact(contact string) error {
	if !strings.HasPrefix(contact, "mailto:") && !strings.HasPrefix(contact, "https://") {
		return errors.New("the contact must begin with mailto: or https://")
	}
	return nil
}

// Direct is the way to Google. The environment cannot choose a proxy.
func Direct() http.RoundTripper {
	return &http.Transport{
		DialContext:            (&net.Dialer{Timeout: 10 * time.Second}).DialContext,
		TLSHandshakeTimeout:    10 * time.Second,
		IdleConnTimeout:        15 * time.Second,
		MaxConnsPerHost:        maxPosts,
		MaxIdleConnsPerHost:    maxPosts,
		MaxResponseHeaderBytes: 65536,
		DisableCompression:     true,
	}
}

// NewGoogle sends Web Push requests to FCM. If there is a report, it gets every HTTP status.
func NewGoogle(
	keys *common.Keys, contact string, transport http.RoundTripper, report func(status int),
) (Deliver, error) {
	if err := CheckContact(contact); err != nil {
		return nil, err
	}
	sign, err := keys.SigningKey()
	if err != nil {
		return nil, err
	}
	// A redirect could lead somewhere else.
	client := &http.Client{
		Timeout:       20 * time.Second,
		Transport:     transport,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	return func(ctx context.Context, sub *Subscription, code string) error {
		vapid, err := authorization(sign, contact, time.Now().Unix())
		if err != nil {
			return err
		}
		body, err := encryptedSignal(sub, code)
		if err != nil {
			return err
		}
		request, err := http.NewRequestWithContext(ctx, "POST", sub.Endpoint, bytes.NewReader(body))
		if err != nil {
			return err
		}
		request.Header.Set("Authorization", vapid)
		request.Header.Set("TTL", "90")
		request.Header.Set("Urgency", "high")
		request.Header.Set("Content-Encoding", "aes128gcm")
		request.Header.Set("Content-Type", "application/octet-stream")
		response, err := client.Do(request)
		if err != nil {
			return err
		}
		io.CopyN(io.Discard, response.Body, 4096)
		response.Body.Close()
		if report != nil {
			report(response.StatusCode)
		}
		switch response.StatusCode {
		case http.StatusOK, http.StatusCreated, http.StatusAccepted:
			return nil
		case http.StatusNotFound, http.StatusGone:
			return ErrGone
		case http.StatusTooManyRequests, http.StatusServiceUnavailable:
			return &limits.Busy{After: limits.RetryAfter(response.Header)}
		}
		return ErrRefused
	}, nil
}
