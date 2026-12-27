package common

import (
	"crypto/ed25519"
	"testing"
)

func linked(t *testing.T, role, operator string) (*Keys, *Link, Party) {
	t.Helper()
	keys, err := NewKeys(role, operator)
	if err != nil {
		t.Fatal(err)
	}
	link, err := keys.Link()
	if err != nil {
		t.Fatal(err)
	}
	return keys, link, Party{keys.Public.ID, Encode(link.Agree.PublicKey().Bytes())}
}

func TestATokenIsOnlyForOnePair(t *testing.T) {
	_, w, watcher := linked(t, RoleWatcher, "Alpha")
	_, g, gateway := linked(t, RoleGateway, "Beta")
	_, other, second := linked(t, RoleGateway, "Gamma")
	shown, err := Token(w.Agree, watcher, gateway)
	if err != nil {
		t.Fatal(err)
	}
	if raw, err := Decode(shown); err != nil || len(raw) != 32 {
		t.Errorf("a strange token: %d bytes, %v", len(raw), err)
	}
	if expected, err := Token(g.Agree, watcher, gateway); err != nil || expected != shown {
		t.Errorf("the Gateway calculates something else: %v", err)
	}
	elsewhere, err := Token(w.Agree, watcher, second)
	if err != nil || elsewhere == shown {
		t.Errorf("the token works at another Gateway: %v", err)
	}
	// Who gets the token of one pair cannot ask for that of another one.
	if _, err := Token(other.Agree, watcher, gateway); err == nil {
		t.Error("a stranger calculates the token")
	}
	// The same keys with another id are another access.
	renamed := gateway
	renamed.ID = second.ID
	if token, err := Token(w.Agree, watcher, renamed); err != nil || token == shown {
		t.Errorf("the id does not matter: %v", err)
	}
}

func TestTheKeysOfALinkAreStableAndDifferent(t *testing.T) {
	keys, link, _ := linked(t, RoleGateway, "Beta")
	again, err := keys.Link()
	if err != nil {
		t.Fatal(err)
	}
	if !again.Agree.Equal(link.Agree) || !again.Tor.Equal(link.Tor) ||
		!again.Request.Equal(link.Request) || !again.Onion.Equal(link.Onion) {
		t.Error("another start gives other keys")
	}
	swapped := *keys
	swapped.Role = RoleWatcher
	foreign, err := swapped.Link()
	if err != nil {
		t.Fatal(err)
	}
	seen := map[string]bool{keys.Secret: true}
	for _, l := range []*Link{link, foreign} {
		for _, secret := range [][]byte{l.Agree.Bytes(), l.Tor.Bytes(), l.Request.Seed(), l.Onion.Seed()} {
			if seen[string(secret)] {
				t.Error("one key has two purposes")
			}
			seen[string(secret)] = true
		}
	}
}

func TestWrongPublicKeysAreRefused(t *testing.T) {
	_, link, party := linked(t, RoleWatcher, "Alpha")
	good := link.Agree.PublicKey().Bytes()
	if _, err := ParseX25519(party.Link); err != nil {
		t.Fatal(err)
	}
	one, twin := make([]byte, 32), append([]byte{}, good...)
	one[0], twin[31] = 1, twin[31]|128
	// A point of order eight
	low := []byte{
		0xe0, 0xeb, 0x7a, 0x7c, 0x3b, 0x41, 0xb8, 0xae, 0x16, 0x56, 0xe3, 0xfa, 0xf1, 0x9f, 0xc4, 0x6a,
		0xda, 0x09, 0x8d, 0xeb, 0x9c, 0x32, 0xb1, 0xfd, 0x86, 0x62, 0x05, 0x16, 0x5f, 0x49, 0xb8, 0x00,
	}
	for name, key := range map[string][]byte{
		"zero": make([]byte, 32), "one": one, "low order": low, "twin": twin, "short": good[:31], "empty": nil,
	} {
		if _, err := ParseX25519(Encode(key)); err == nil {
			t.Errorf("%s is accepted", name)
		}
	}
}

func TestTheAddressOfAnOnionServiceComesFromItsKey(t *testing.T) {
	_, link, _ := linked(t, RoleGateway, "Beta")
	host := OnionHost(link.Onion.Public().(ed25519.PublicKey))
	if !IsOnionHost(host) {
		t.Errorf("%s is refused", host)
	}
	wrong := []byte(host)
	wrong[0] ^= 1
	if IsOnionHost(string(wrong)) {
		t.Error("a typing mistake is accepted")
	}
	// The first example is from the specification of Tor, which gives only addresses.
	if !IsOnionHost("pg6mmjiyjmcrsslvykfwnntlaru7p5svn6y2ymmju6nubxndf4pscryd.onion") {
		t.Error("the example is refused")
	}
}
