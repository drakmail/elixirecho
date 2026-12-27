// Package owner is for the person who signs the lists of servers. Its files are the keys, which are
// always encrypted, and one plain file with all servers.
package owner

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/json/v2"
	"errors"
	"strings"
	"unicode/utf8"

	"golang.org/x/crypto/scrypt"

	"echo/push/internal/common"
)

// The owner keeps the files of keys for years, so their format never changes.
const (
	Suffix      = ".catalog-key" // android-native/.gitignore has it
	MinPassword = 12
	keyContext  = "echo/push/catalog-key/v1|"
)

type keyFile struct {
	V      int    `json:"v"`
	Public string `json:"public"`
	Salt   string `json:"salt"`
	Box    string `json:"box"`
}

func PublicKey(key ed25519.PrivateKey) string {
	return common.Encode(key.Public().(ed25519.PublicKey))
}

func wrapping(password, salt []byte) (cipher.AEAD, error) {
	secret, err := scrypt.Key(password, salt, 1<<17, 8, 1, 32)
	if err != nil {
		return nil, err
	}
	block, err := aes.NewCipher(secret)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}

// CheckPassword has the rule for a new key.
func CheckPassword(password []byte) error {
	if !utf8.Valid(password) || utf8.RuneCount(password) < MinPassword {
		return errors.New("the password must have at least 12 characters")
	}
	return nil
}

// LockKey encrypts a key.
func LockKey(key ed25519.PrivateKey, password []byte) ([]byte, error) {
	salt, nonce := make([]byte, 16), make([]byte, 12)
	rand.Read(salt)
	rand.Read(nonce)
	gcm, err := wrapping(password, salt)
	if err != nil {
		return nil, err
	}
	public := PublicKey(key)
	box := gcm.Seal(nonce, nonce, key.Seed(), []byte(keyContext+public))
	return json.Marshal(keyFile{1, public, common.Encode(salt), common.Encode(box)})
}

// PublicOf reads the public part, for which no password is needed.
func PublicOf(data []byte) (string, error) {
	f, _, _, err := readKeyFile(data)
	if err != nil {
		return "", err
	}
	return f.Public, nil
}

func readKeyFile(data []byte) (f keyFile, salt, box []byte, err error) {
	damaged := errors.New("this is not a file with a key")
	if json.Unmarshal(data, &f) != nil || f.V != 1 {
		return f, nil, nil, damaged
	}
	salt, err1 := common.Decode(f.Salt)
	box, err2 := common.Decode(f.Box)
	if err1 != nil || err2 != nil || len(box) < 12 || strings.TrimSpace(f.Public) == "" {
		return f, nil, nil, damaged
	}
	return f, salt, box, nil
}

// UnlockKey opens the file of a key.
func UnlockKey(data, password []byte) (ed25519.PrivateKey, error) {
	f, salt, box, err := readKeyFile(data)
	if err != nil {
		return nil, err
	}
	gcm, err := wrapping(password, salt)
	if err != nil {
		return nil, err
	}
	seed, err := gcm.Open(nil, box[:12], box[12:], []byte(keyContext+f.Public))
	if err != nil || len(seed) != ed25519.SeedSize {
		return nil, errors.New("wrong password or damaged file")
	}
	key := ed25519.NewKeyFromSeed(seed)
	if PublicKey(key) != f.Public {
		return nil, errors.New("the file with the key is damaged")
	}
	return key, nil
}
