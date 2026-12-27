package lists

import (
	"bytes"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/json/v2"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"echo/push/internal/common"
)

// testKey is the function with this name in test_catalog.py and PushCatalogTest.kt. Everybody can
// calculate these keys, and no server and no release accepts them.
func testKey(name string) ed25519.PrivateKey {
	seed := sha256.Sum256([]byte("echo test catalog key, never ship: " + name))
	return ed25519.NewKeyFromSeed(seed[:])
}

func public(key ed25519.PrivateKey) string {
	return common.Encode(key.Public().(ed25519.PublicKey))
}

var (
	primary, backup, next = testKey("primary"), testKey("backup"), testKey("next")
	trusted               = []string{public(primary), public(backup)}
)

func must(t testing.TB, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func text(t testing.TB, value any) []byte {
	t.Helper()
	data, err := json.Marshal(value)
	must(t, err)
	return data
}

// The files that catalog.py has signed and that the tests of the app open. A signature of Ed25519 has
// no random part, so the same content gives the same bytes in Python and here.
func TestPhonesGetTheSameBytesAsFromPython(t *testing.T) {
	folder := "../../../../app/src/test/resources/push-catalog"
	sample := func(name string) []byte {
		data, err := os.ReadFile(filepath.Join(folder, name))
		must(t, err)
		return data
	}
	var catalog common.Catalog
	must(t, json.Unmarshal(sample("servers.json"), &catalog))
	for _, one := range []struct {
		name    string
		key     ed25519.PrivateKey
		stamp   Stamp
		catalog common.Catalog
	}{
		{"primary-max.signed", primary, Stamp{0, MaxVersion}, catalog},
		{"backup-1.signed", backup, Stamp{1, 1}, catalog},
		{"backup-2-empty.signed", backup, Stamp{1, 2}, common.Catalog{}},
	} {
		want := sample(one.name)
		got, err := Phones.Sign(one.key, one.stamp.Version, text(t, one.catalog))
		if err != nil || !bytes.Equal(got, want) {
			t.Errorf("%s: another file, %v", one.name, err)
		}
		opened, stamp, err := OpenPhones(want, trusted)
		if err != nil || stamp != one.stamp || !bytes.Equal(text(t, opened), text(t, one.catalog)) {
			t.Errorf("%s: %v, %v", one.name, stamp, err)
		}
	}
}

// Every byte counts.
func TestAChangedFileIsRefused(t *testing.T) {
	list := newList(t, 1, 1)
	file, err := Servers.Sign(primary, 7, text(t, list))
	must(t, err)
	if _, stamp, err := OpenServers(file, trusted); err != nil || stamp != (Stamp{0, 7}) {
		t.Fatalf("%v, %v", stamp, err)
	}
	for i := range file {
		wrong := bytes.Clone(file)
		wrong[i] ^= 1
		if _, _, err := OpenServers(wrong, trusted); err == nil {
			t.Fatalf("byte %d does not matter: %q", i, wrong[max(0, i-20):i+1])
		}
	}
	for name, wrong := range map[string][]byte{
		"empty": nil, "longer": append(bytes.Clone(file), '\n'), "shorter": file[:len(file)-1],
		"earlier": append([]byte("\n"), file...),
	} {
		if _, _, err := OpenServers(wrong, trusted); err == nil {
			t.Errorf("a file is accepted: %s", name)
		}
	}
	if _, _, err := OpenServers(file, []string{public(backup), public(next)}); err == nil {
		t.Error("a strange key is accepted")
	}
}

func TestNeitherListCanBeTakenForTheOther(t *testing.T) {
	empty := []byte(noServers)
	servers, err := Servers.Sign(primary, 3, empty)
	must(t, err)
	phones, err := Phones.Sign(primary, 3, empty)
	must(t, err)
	if _, _, err := OpenServers(servers, trusted); err != nil {
		t.Error(err)
	}
	if _, _, err := OpenPhones(phones, trusted); err != nil {
		t.Error(err)
	}
	swap := func(file []byte, from, to *Kind) []byte {
		return bytes.Replace(file, []byte(from.magic), []byte(to.magic), 1)
	}
	for name, wrong := range map[string][]byte{"file": phones, "file with another first line": swap(phones, Phones, Servers)} {
		if _, _, err := OpenServers(wrong, trusted); err == nil {
			t.Errorf("servers accept the %s", name)
		}
	}
	for name, wrong := range map[string][]byte{"file": servers, "file with another first line": swap(servers, Servers, Phones)} {
		if _, _, err := OpenPhones(wrong, trusted); err == nil {
			t.Errorf("phones accept the %s", name)
		}
	}
}

func TestVersionsHaveOneSpelling(t *testing.T) {
	for _, version := range []int64{0, -1, MaxVersion + 1} {
		if _, err := Servers.Sign(primary, version, []byte(noServers)); err == nil {
			t.Errorf("version %d is signed", version)
		}
	}
	file, err := Servers.Sign(primary, 1, []byte(noServers))
	must(t, err)
	for _, version := range []string{"01", "+1", "1 ", "1.0", "0", "1000000000000"} {
		wrong := strings.Replace(string(file), "version 1\n", "version "+version+"\n", 1)
		if _, _, err := OpenServers([]byte(wrong), trusted); err == nil {
			t.Errorf("version %q is accepted", version)
		}
	}
	if !(Stamp{0, MaxVersion}).Less(Stamp{1, 1}) || (Stamp{1, 1}).Less(Stamp{0, 5}) ||
		!(Stamp{1, 1}).Less(Stamp{1, 2}) || (Stamp{1, 2}).Less(Stamp{1, 2}) {
		t.Error("the order of two lists is wrong")
	}
}
