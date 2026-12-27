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

// testKey is TestKey in PushCatalogTest.kt. Everybody can calculate these keys, and no server and no
// release accepts them.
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

// The tests of the app open the same files, see PushCatalogTest.kt. A signature of Ed25519 has no random
// part, so the same content must always give the same bytes.
func TestTheSamplesOfTheAppKeepTheirBytes(t *testing.T) {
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

// Every byte counts, in both lists.
func TestAChangedFileIsRefused(t *testing.T) {
	list := newList(t, 1, 1)
	catalog := &common.Catalog{
		Watchers: []common.Public{list.Watchers[0].Public}, Gateways: []common.Public{list.Gateways[0].Public},
	}
	for _, one := range []struct {
		kind    *Kind
		content any
		open    func([]byte, []string) (Stamp, error)
	}{
		{Servers, list, func(file []byte, keys []string) (Stamp, error) {
			_, stamp, err := OpenServers(file, keys)
			return stamp, err
		}},
		{Phones, catalog, func(file []byte, keys []string) (Stamp, error) {
			_, stamp, err := OpenPhones(file, keys)
			return stamp, err
		}},
	} {
		file, err := one.kind.Sign(primary, 12, text(t, one.content))
		must(t, err)
		if stamp, err := one.open(file, trusted); err != nil || stamp != (Stamp{0, 12}) {
			t.Fatalf("%v, %v", stamp, err)
		}
		for i := range file {
			wrong := bytes.Clone(file)
			wrong[i] ^= 1
			if _, err := one.open(wrong, trusted); err == nil {
				t.Fatalf("byte %d does not matter: %q", i, wrong[max(0, i-20):i+1])
			}
		}
		plain := string(file)
		head, payload, _ := strings.Cut(plain, "\n\n")
		for name, wrong := range map[string]string{
			"empty": "", "longer": plain + "\n", "shorter": plain[:len(plain)-1], "earlier": "\n" + plain,
			"other lines": strings.ReplaceAll(plain, "\n", "\r\n"),
			"no version":  strings.Replace(plain, "version 12\n", "", 1),
			"new version": strings.Replace(plain, "version 12\n", "version 13\n", 1),
			"two of them": strings.Replace(plain, "version 12\n", "version 12\nversion 12\n", 1),
			"more lines":  head + "\nextra 1\n\n" + payload,
			"other key":   strings.Replace(plain, trusted[0], trusted[1], 1),
			// The end of the version cannot move into the list.
			"moved": strings.Replace(head, "version 12", "version 1", 1) + "\n\n2|" + payload,
		} {
			if wrong == plain {
				t.Fatalf("%s changes nothing", name)
			}
			if _, err := one.open([]byte(wrong), trusted); err == nil {
				t.Errorf("a file for %s is accepted: %s", one.kind.Name, name)
			}
		}
		if _, err := one.open(file, []string{public(backup), public(next)}); err == nil {
			t.Error("a strange key is accepted")
		}
	}
}

// TestAListWithOneMistakeIsRefused has the same for the list for servers. The app refuses another
// spelling of its list too, so nobody can hide something in it.
func TestPhonesAcceptOneSpelling(t *testing.T) {
	list := newList(t, 2, 1)
	plain := string(text(t, &common.Catalog{
		Watchers: []common.Public{list.Watchers[0].Public, list.Watchers[1].Public},
		Gateways: []common.Public{list.Gateways[0].Public},
	}))
	open := func(payload string) error {
		file, err := Phones.Sign(primary, 1, []byte(payload))
		must(t, err)
		_, _, err = OpenPhones(file, trusted)
		return err
	}
	must(t, open(plain))
	watchers, gateways, _ := strings.Cut(plain, `,"gateways":`)
	for name, wrong := range map[string]string{
		"space":     strings.Replace(plain, ",", ", ", 1),
		"end":       plain + " ",
		"escape":    strings.Replace(plain, `"W0"`, `"\u00570"`, 1),
		"new field": strings.TrimSuffix(plain, "}") + `,"more":[]}`,
		"in a node": strings.Replace(plain, `{"operator":"W0"`, `{"x":1,"operator":"W0"`, 1),
		"twice":     strings.Replace(plain, `{"operator":"W0"`, `{"operator":"W0","operator":"W0"`, 1),
		"order":     `{"gateways":` + strings.TrimSuffix(gateways, "}") + "," + strings.TrimPrefix(watchers, "{") + "}",
		"null":      `{"watchers":null,"gateways":null}`,
		"no pair":   watchers + `,"gateways":[]}`,
	} {
		if wrong == plain {
			t.Fatalf("%s changes nothing", name)
		}
		if err := open(wrong); err == nil {
			t.Errorf("another spelling is accepted: %s", name)
		}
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
