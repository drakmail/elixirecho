package common

import (
	"bytes"
	"crypto/ecdh"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"fmt"

	"github.com/tink-crypto/tink-go/v2/hybrid"
	"github.com/tink-crypto/tink-go/v2/keyset"
	"google.golang.org/protobuf/proto"

	hpkepb "github.com/tink-crypto/tink-go/v2/proto/hpke_go_proto"
	tinkpb "github.com/tink-crypto/tink-go/v2/proto/tink_go_proto"
)

// Catalog is the public list of servers that the app reads. The order of the fields is fixed.
type Catalog struct {
	Watchers []Public `json:"watchers"`
	Gateways []Public `json:"gateways"`
}

// ParseCatalog has the rules of PushPlan.kt, which rejects a catalog with one mistake as a whole.
func ParseCatalog(data []byte) (*Catalog, error) {
	roles, err := Object(data)
	if err != nil || len(roles) != 2 {
		return nil, fmt.Errorf("Rejected catalog: unexpected fields")
	}
	catalog := &Catalog{}
	for role, into := range map[string]*[]Public{
		"watchers": &catalog.Watchers, "gateways": &catalog.Gateways,
	} {
		fields := 3
		if role == "gateways" {
			fields = 4
		}
		var nodes []jsontext.Value
		if roles[role].Kind() != '[' || json.Unmarshal(roles[role], &nodes, Lenient) != nil {
			return nil, fmt.Errorf("Rejected catalog: %s must be a list", role)
		}
		for i, value := range nodes {
			var node Public
			found, err := Object(value)
			if err == nil && len(found) == fields {
				err = json.Unmarshal(value, &node, json.RejectUnknownMembers(true))
			}
			if err != nil || len(found) != fields {
				return nil, fmt.Errorf(
					"Rejected catalog: unexpected fields in number %d of %s", i+1, role)
			}
			*into = append(*into, node)
		}
	}
	return catalog, catalog.Check()
}

// Check looks at the names, the keys and whether the app can make a pair.
func (c *Catalog) Check() error {
	for _, node := range c.Watchers {
		if err := node.Check(false); err != nil {
			return err
		}
	}
	for _, node := range c.Gateways {
		if err := node.Check(true); err != nil {
			return err
		}
	}
	if len(c.Watchers) == 0 || len(c.Gateways) == 0 {
		return fmt.Errorf("Rejected catalog: it needs both a Watcher and a Gateway")
	}
	if len(c.Watchers) > 64 || len(c.Gateways) > 64 {
		return fmt.Errorf("Rejected catalog: more than 64 servers of one kind")
	}
	seen := map[string]bool{}
	for _, node := range append(append([]Public{}, c.Watchers...), c.Gateways...) {
		if seen[node.ID] {
			return fmt.Errorf("Rejected catalog: the same id twice")
		}
		seen[node.ID] = true
	}
	for _, w := range c.Watchers {
		for _, g := range c.Gateways {
			if !SameOperator(w.Operator, g.Operator) {
				return nil
			}
		}
	}
	return fmt.Errorf("Rejected catalog: the Watcher and the Gateway need different operators")
}

// Check looks at the name and the keys of one server.
func (p Public) Check(gateway bool) error {
	if err := CheckOperator(p.Operator); err != nil {
		return err
	}
	good := p.checkKey()
	if gateway {
		point, err := Decode(p.VAPID)
		if err == nil {
			_, err = ecdh.P256().NewPublicKey(point)
		}
		good = good && err == nil
	}
	if !good {
		return fmt.Errorf("Rejected catalog: wrong key or id of %q", p.Operator)
	}
	return nil
}

func (p Public) checkKey() bool {
	raw, err := Decode(p.Key)
	if err != nil || len(raw) < 64 || len(raw) > 1024 || p.ID != Digest(raw)[:32] {
		return false
	}
	var set tinkpb.Keyset
	if proto.Unmarshal(raw, &set) != nil || len(set.Key) != 1 {
		return false
	}
	entry := set.Key[0]
	if set.PrimaryKeyId != entry.KeyId || entry.Status != tinkpb.KeyStatusType_ENABLED ||
		entry.OutputPrefixType != tinkpb.OutputPrefixType_TINK ||
		entry.KeyData.GetTypeUrl() != "type.googleapis.com/google.crypto.tink.HpkePublicKey" {
		return false
	}
	var key hpkepb.HpkePublicKey
	var format hpkepb.HpkeKeyFormat
	template := hybrid.DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM_Key_Template()
	if proto.Unmarshal(entry.KeyData.Value, &key) != nil ||
		proto.Unmarshal(template.Value, &format) != nil ||
		!proto.Equal(key.Params, format.Params) || len(key.PublicKey) != 32 {
		return false
	}
	handle, err := keyset.ReadWithNoSecrets(keyset.NewBinaryReader(bytes.NewReader(raw)))
	if err != nil {
		return false
	}
	_, err = hybrid.NewHybridEncrypt(handle)
	return err == nil
}
