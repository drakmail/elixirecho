package common

import (
	"bytes"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha3"
	"crypto/x509"
	"encoding/base32"
	"encoding/json/v2"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"unicode/utf16"

	"github.com/tink-crypto/tink-go/v2/hybrid"
	"github.com/tink-crypto/tink-go/v2/insecurecleartextkeyset"
	"github.com/tink-crypto/tink-go/v2/keyset"
	"github.com/tink-crypto/tink-go/v2/tink"
	"golang.org/x/text/cases"
)

const (
	RoleWatcher = "watcher"
	RoleGateway = "gateway"

	// Lease is the longest life of a subscription in seconds.
	Lease = 14 * 86400
)

// Public describes a server for the catalog. Only a Gateway has a VAPID key.
type Public struct {
	Operator string `json:"operator"`
	ID       string `json:"id"`
	Key      string `json:"key"`
	VAPID    string `json:"vapid,omitempty"`
}

// Keys is the private file of one role.
type Keys struct {
	Role   string `json:"role"`
	Public Public `json:"public"`
	Secret string `json:"secret"`
	Sign   string `json:"sign,omitempty"`
}

// Access is what one Watcher needs to reach one Gateway. The Gateway only gets a hash of the token
// and the public key for Tor, in the same two fields.
type Access struct {
	Token string `json:"token"`
	Onion string `json:"onion"`
}

// The characters that String.clean removes in Wire.kt.
var hidden = regexp.MustCompile(
	`[\x00-\x1f\x7f-\x{9f}\x{61c}\x{200b}-\x{200f}\x{2028}-\x{202e}\x{2060}-\x{2069}\x{feff}]`,
)

// CheckOperator has the rules of PushPlan.kt. One bad name makes the app reject the whole catalog.
func CheckOperator(name string) error {
	var problem string
	switch {
	case strings.TrimSpace(name) == "":
		problem = "it must be text and not blank"
	case strings.ToValidUTF8(name, "") != name || hidden.MatchString(name):
		problem = "it has control, invisible or invalid characters"
	case name != strings.TrimSpace(name):
		problem = "it starts or ends with a space"
	case len(utf16.Encode([]rune(name))) > 64:
		problem = "it is longer than 64 UTF-16 units"
	default:
		return nil
	}
	return fmt.Errorf("Rejected operator name %q: %s", name, problem)
}

// SameOperator tells whether the app would refuse to make a pair of these two servers.
func SameOperator(a, b string) bool {
	fold := cases.Fold()
	return fold.String(strings.TrimSpace(a)) == fold.String(strings.TrimSpace(b))
}

// NewKeys makes the keys of one role.
func NewKeys(role, operator string) (*Keys, error) {
	if role != RoleWatcher && role != RoleGateway {
		return nil, errors.New("the role must be watcher or gateway")
	}
	if err := CheckOperator(operator); err != nil {
		return nil, err
	}
	template := hybrid.DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM_Key_Template()
	handle, err := keyset.NewHandle(template)
	if err != nil {
		return nil, err
	}
	public, err := handle.Public()
	if err != nil {
		return nil, err
	}
	var open, secret bytes.Buffer
	if err := public.WriteWithNoSecrets(keyset.NewBinaryWriter(&open)); err != nil {
		return nil, err
	}
	if err := insecurecleartextkeyset.Write(handle, keyset.NewBinaryWriter(&secret)); err != nil {
		return nil, err
	}
	keys := &Keys{
		Role: role,
		Public: Public{
			Operator: operator, ID: Digest(open.Bytes())[:32], Key: Encode(open.Bytes()),
		},
		Secret: Encode(secret.Bytes()),
	}
	if role == RoleGateway {
		sign, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			return nil, err
		}
		der, err := x509.MarshalPKCS8PrivateKey(sign)
		if err != nil {
			return nil, err
		}
		point, err := sign.PublicKey.Bytes()
		if err != nil {
			return nil, err
		}
		keys.Sign, keys.Public.VAPID = Encode(der), Encode(point)
	}
	return keys, nil
}

// SigningKey is the VAPID key of a Gateway.
func (k *Keys) SigningKey() (*ecdsa.PrivateKey, error) {
	der, err := Decode(k.Sign)
	if err != nil {
		return nil, err
	}
	key, err := x509.ParsePKCS8PrivateKey(der)
	if err != nil {
		return nil, errors.New("the VAPID key is damaged")
	}
	sign, ok := key.(*ecdsa.PrivateKey)
	if !ok || sign.Curve != elliptic.P256() {
		return nil, errors.New("the VAPID key has another type")
	}
	return sign, nil
}

// NewAccess makes the private and the public file of an access.
func NewAccess() (private, public Access, err error) {
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		return private, public, err
	}
	random := make([]byte, 32)
	rand.Read(random)
	private = Access{Token: Encode(random), Onion: Base32(key.Bytes())}
	public = Access{
		Token: Digest([]byte(private.Token)), Onion: Base32(key.PublicKey().Bytes()),
	}
	return private, public, nil
}

var base32Key = regexp.MustCompile("^[A-Z2-7]{52}$")

// IsBase32Key checks the spelling of a key in the files of Tor.
func IsBase32Key(text string) bool { return base32Key.MatchString(text) }

// OnionHost is the address of an onion service with this public Ed25519 key.
func OnionHost(public []byte) string {
	raw := append(append([]byte{}, public...), onionChecksum(public)...)
	return strings.ToLower(Base32(append(raw, onionVersion))) + ".onion"
}

const onionVersion = 3

func onionChecksum(public []byte) []byte {
	sum := sha3.Sum256(append(append([]byte(".onion checksum"), public...), onionVersion))
	return sum[:2]
}

// IsOnionHost checks a v3 address, its version and its checksum.
func IsOnionHost(host string) bool {
	name, found := strings.CutSuffix(host, ".onion")
	if !found || len(name) != 56 || strings.ToLower(name) != name {
		return false
	}
	raw, err := base32.StdEncoding.DecodeString(strings.ToUpper(name))
	return err == nil && len(raw) == 35 && raw[34] == onionVersion &&
		bytes.Equal(raw[32:34], onionChecksum(raw[:32]))
}

// WritePair creates a private file that only its owner can read and a public one next to it.
func WritePair(path string, private, public any) error {
	secret, err := json.Marshal(private)
	if err != nil {
		return err
	}
	open, err := json.Marshal(public)
	if err != nil {
		return err
	}
	if err := Create(path, secret, 0o600); err != nil {
		return err
	}
	return Create(path+".public", open, 0o666)
}

// Create writes a new file and never replaces an old one.
func Create(path string, data []byte, mode os.FileMode) error {
	file, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_EXCL, mode)
	if err != nil {
		return err
	}
	_, err = file.Write(data)
	return errors.Join(err, file.Sync(), file.Close())
}

// Replace changes a file as a whole. After a crash there is either the old or the new one.
func Replace(path string, data []byte, mode os.FileMode) error {
	next := path + ".new"
	if err := os.Remove(next); err != nil && !os.IsNotExist(err) {
		return err
	}
	if err := Create(next, data, mode); err != nil {
		return err
	}
	if err := os.Rename(next, path); err != nil {
		return err
	}
	folder, err := os.Open(filepath.Dir(path))
	if err != nil {
		return err
	}
	defer folder.Close()
	return folder.Sync()
}

// ReadFile reads one of the files above. The error names the file but never shows its text.
func ReadFile(path string, into any) error {
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	if err := json.Unmarshal(data, into, json.RejectUnknownMembers(true)); err != nil {
		return fmt.Errorf("%s is damaged or not the right kind of file", path)
	}
	return nil
}

// Box opens the envelopes of one role in one context.
type Box struct {
	cipher  tink.HybridDecrypt
	context []byte
}

func (k *Keys) Box(role, context string) (*Box, error) {
	if k.Role != role {
		return nil, fmt.Errorf("these are not the keys of a %s", role)
	}
	raw, err := Decode(k.Secret)
	if err != nil {
		return nil, err
	}
	handle, err := insecurecleartextkeyset.Read(keyset.NewBinaryReader(bytes.NewReader(raw)))
	if err != nil {
		return nil, errors.New("the secret key is damaged")
	}
	cipher, err := hybrid.NewHybridDecrypt(handle)
	if err != nil {
		return nil, errors.New("the secret key is damaged")
	}
	return &Box{cipher, []byte(context)}, nil
}

// Open returns the JSON text of an envelope, at most 4096 bytes.
func (b *Box) Open(text string) ([]byte, error) {
	sealed, err := Decode(text)
	if err != nil {
		return nil, err
	}
	clear, err := b.cipher.Decrypt(sealed, b.context)
	if err != nil || len(clear) > 4096 {
		return nil, ErrRejected
	}
	return clear, nil
}

// Seal makes an envelope that only this server can open.
func Seal(public Public, clear []byte, context string) (string, error) {
	raw, err := Decode(public.Key)
	if err != nil {
		return "", err
	}
	handle, err := keyset.ReadWithNoSecrets(keyset.NewBinaryReader(bytes.NewReader(raw)))
	if err != nil {
		return "", err
	}
	cipher, err := hybrid.NewHybridEncrypt(handle)
	if err != nil {
		return "", err
	}
	sealed, err := cipher.Encrypt(clear, []byte(context))
	if err != nil {
		return "", err
	}
	return Encode(sealed), nil
}
