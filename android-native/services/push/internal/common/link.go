package common

import (
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/hkdf"
	"crypto/sha256"
	"encoding/base32"
)

// Link has the keys that a server uses towards the other servers and the owner of the list.
//
// They all come from the secret key of the server, so there is only one file to keep and to back
// up. HKDF gives each of them its own purpose, and none reveals another one or the secret.
type Link struct {
	Agree   *ecdh.PrivateKey   // X25519, for a token with each server of the other role
	Tor     *ecdh.PrivateKey   // X25519, a Watcher shows it to the onion services of Gateways
	Request ed25519.PrivateKey // signs what the operator sends to the owner of the list
	Onion   ed25519.PrivateKey // the onion service of a Gateway, so its address is known at once
}

func (k *Keys) Link() (*Link, error) {
	secret, err := Decode(k.Secret)
	if err != nil {
		return nil, err
	}
	derive := func(name string) ([]byte, error) {
		return hkdf.Key(sha256.New, secret, nil, "echo/push/server/v1|"+k.Role+"|"+name, 32)
	}
	link := &Link{}
	for name, into := range map[string]**ecdh.PrivateKey{"agree": &link.Agree, "tor": &link.Tor} {
		seed, err := derive(name)
		if err != nil {
			return nil, err
		}
		if *into, err = ecdh.X25519().NewPrivateKey(seed); err != nil {
			return nil, err
		}
	}
	for name, into := range map[string]*ed25519.PrivateKey{"request": &link.Request, "onion": &link.Onion} {
		seed, err := derive(name)
		if err != nil {
			return nil, err
		}
		*into = ed25519.NewKeyFromSeed(seed)
	}
	return link, nil
}

// Party is one side of an access, as the list describes it.
type Party struct {
	ID   string
	Link string // the public X25519 key
}

// Token is what a Watcher shows to one Gateway. Each of the two calculates it from its own secret key
// and the public key of the other. Nobody else can, and at another Gateway it is worth nothing.
func Token(own *ecdh.PrivateKey, watcher, gateway Party) (string, error) {
	mine := Encode(own.PublicKey().Bytes())
	other := watcher.Link
	if mine == watcher.Link {
		other = gateway.Link
	} else if mine != gateway.Link {
		return "", ErrRejected
	}
	public, err := ParseX25519(other)
	if err != nil {
		return "", err
	}
	secret, err := own.ECDH(public)
	if err != nil {
		return "", err
	}
	info := "echo/push/access/v1|" + watcher.ID + "|" + watcher.Link + "|" + gateway.ID + "|" + gateway.Link
	token, err := hkdf.Key(sha256.New, secret, nil, info, 32)
	if err != nil {
		return "", err
	}
	return Encode(token), nil
}

// ParseX25519 refuses keys that give everybody the same secret, and a second spelling of a key: X25519
// ignores the highest bit.
func ParseX25519(text string) (*ecdh.PublicKey, error) {
	raw, err := Decode(text)
	if err != nil {
		return nil, err
	}
	if len(raw) != 32 || raw[31]&128 != 0 {
		return nil, ErrRejected
	}
	public, err := ecdh.X25519().NewPublicKey(raw)
	if err != nil {
		return nil, ErrRejected
	}
	// Any secret key finds out, because all of them are multiples of eight.
	probe, err := ecdh.X25519().NewPrivateKey(make([]byte, 32))
	if err != nil {
		return nil, err
	}
	if _, err := probe.ECDH(public); err != nil {
		return nil, ErrRejected
	}
	return public, nil
}

// ParseOnionKey and ParseOnionClient read the two keys of an Access.
func ParseOnionKey(text string) (*ecdh.PrivateKey, error) {
	raw, err := fromBase32(text)
	if err != nil {
		return nil, err
	}
	return ecdh.X25519().NewPrivateKey(raw)
}

func ParseOnionClient(text string) (*ecdh.PublicKey, error) {
	raw, err := fromBase32(text)
	if err != nil {
		return nil, err
	}
	return ecdh.X25519().NewPublicKey(raw)
}

func fromBase32(text string) ([]byte, error) {
	if !IsBase32Key(text) {
		return nil, ErrRejected
	}
	return base32.StdEncoding.WithPadding(base32.NoPadding).DecodeString(text)
}

// Base32 is the spelling of keys in the files of Tor.
func Base32(data []byte) string {
	return base32.StdEncoding.WithPadding(base32.NoPadding).EncodeToString(data)
}
