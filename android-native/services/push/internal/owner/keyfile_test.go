package owner

import (
	"bytes"
	"crypto/ed25519"
	"crypto/sha256"
	"os"
	"strings"
	"testing"
	"time"
)

// Key files of the owner live for years, so their format never changes. The first version of the tool
// has made this one. Everybody knows this key and its password.
const fixedPassword = "пароль only for tests 👋"

func TestAnOldKeyFileOpens(t *testing.T) {
	data, err := os.ReadFile("testdata/fixed-key.json")
	if err != nil {
		t.Fatal(err)
	}
	seed := sha256.Sum256([]byte("echo test catalog key, never ship: primary"))
	want := ed25519.NewKeyFromSeed(seed[:])
	key, err := UnlockKey(data, []byte(fixedPassword))
	if err != nil || !key.Equal(want) {
		t.Fatalf("another key, %v", err)
	}
	if public, err := PublicOf(data); err != nil || public != PublicKey(want) {
		t.Errorf("another public key, %v", err)
	}
	if _, err := UnlockKey(data, []byte(fixedPassword+" ")); err == nil {
		t.Error("another password opens the file")
	}
	// The public part is protected too.
	other := PublicKey(newKey(t))
	for name, wrong := range map[string][]byte{
		"public key": bytes.Replace(data, []byte(PublicKey(want)), []byte(other), 1),
		"version":    bytes.Replace(data, []byte(`"v":1`), []byte(`"v":2`), 1),
		"nothing":    nil,
		"no fields":  []byte(`{}`),
		"short box":  []byte(`{"v":1,"public":"` + other + `","salt":"AAAA","box":"AAAA"}`),
	} {
		if _, err := UnlockKey(wrong, []byte(fixedPassword)); err == nil {
			t.Errorf("a damaged file is accepted: %s", name)
		}
	}
}

func TestAKeyIsOnlyReadableWithItsPassword(t *testing.T) {
	key, password := newKey(t), []byte("correct horse battery")
	data, err := LockKey(key, password)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Count(string(data), `"`) != 14 || !strings.HasPrefix(string(data), `{"v":1,"public":"`+PublicKey(key)+`","salt":"`) {
		t.Errorf("another format: %s", data)
	}
	if again, err := UnlockKey(data, password); err != nil || !again.Equal(key) {
		t.Errorf("another key, %v", err)
	}
	second, err := LockKey(key, password)
	if err != nil || bytes.Equal(data, second) {
		t.Errorf("salt and nonce are repeated, %v", err)
	}
	for _, wrong := range []string{"", "elevenchars", "👋👋👋👋👋", "twelve chars\xff"} {
		if CheckPassword([]byte(wrong)) == nil {
			t.Errorf("%q is accepted", wrong)
		}
	}
	if err := CheckPassword([]byte("двенадцать 12")); err != nil {
		t.Error(err)
	}
}

func FuzzKeyFile(f *testing.F) {
	data, err := os.ReadFile("testdata/fixed-key.json")
	if err != nil {
		f.Fatal(err)
	}
	f.Add(data)
	f.Add([]byte(`{"v":1,"public":"a","salt":"AAAA","box":"AAAA"}`))
	f.Fuzz(func(t *testing.T, data []byte) {
		file, _, box, err := readKeyFile(data)
		if err == nil && (file.V != 1 || file.Public == "" || len(box) < 12) {
			t.Errorf("%q is accepted", data)
		}
	})
}

func FuzzSource(f *testing.F) {
	f.Add([]byte(`{"format":"echo-push-source 1","servers":[],"records":[]}`))
	f.Add([]byte(`{"format":"echo-push-source 1","servers":[null],"records":[null]}`))
	f.Fuzz(func(t *testing.T, data []byte) {
		path := t.TempDir() + "/servers.json"
		if err := os.WriteFile(path, data, 0o600); err != nil {
			t.Fatal(err)
		}
		s, err := Load(path)
		if err != nil {
			return
		}
		s.Plan(Options{}, time.Now())
		if err := s.Save(path); err != nil {
			t.Fatal(err)
		}
		if _, err := Load(path); err != nil {
			t.Errorf("%q cannot be read again: %v", data, err)
		}
	})
}
