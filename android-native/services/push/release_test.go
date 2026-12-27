package main

import (
	"bytes"
	"crypto/ed25519"
	"crypto/sha256"
	"math/big"
	"os"
	"os/exec"
	"regexp"
	"slices"
	"strings"
	"testing"

	"echo/push/internal/common"
	"echo/push/internal/lists"
	"echo/push/internal/owner"
	"echo/push/internal/testkit"
)

// The check of push_remote.json before a release of the app. It is a separate program without other
// libraries, because a wrong key in a release cannot be taken back.
const releaseCheck = "../../tools/check-push-remote"

func refusesRelease(t *testing.T, text string, options ...string) (refused bool, output string) {
	t.Helper()
	command := exec.Command(python(t), slices.Concat([]string{releaseCheck}, options)...)
	command.Stdin = strings.NewReader(text)
	out, err := command.CombinedOutput()
	if exit, failed := err.(*exec.ExitError); err != nil && (!failed || exit.ExitCode() != 1 || bytes.Contains(out, []byte("Traceback"))) {
		t.Fatalf("%v: %s", err, out)
	}
	return err != nil, string(out)
}

func newPublicKey(t *testing.T) string {
	t.Helper()
	public, _, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	return common.Encode(public)
}

func TestAReleaseNeedsTwoKeysAndTwoAddresses(t *testing.T) {
	remote := func(addresses, keys []any) string {
		return string(testkit.JSON(t, map[string][]any{"addresses": addresses, "keys": keys}))
	}
	one, two := newPublicKey(t), newPublicKey(t)
	keys := []any{one, two}
	const first, second = "https://raw.githubusercontent.com/a/b/main/list", "https://echo.aiomi.cloud/list"
	addresses := []any{first, second}
	refused, text := refusesRelease(t, remote(addresses, keys))
	if refused {
		t.Fatal(text)
	}
	for _, value := range []string{one, two, first, second} {
		if !strings.Contains(text, value) {
			t.Errorf("%s is missing in %s", value, text)
		}
	}

	wrong := [][]any{{}, {one}, {one, one}, {one, two, newPublicKey(t)}, {one, ""}, {one, two[:42]}, {one, two + "="}, {one, 5}}
	// Off the curve, not in the main group, not reduced.
	limit := new(big.Int).Lsh(big.NewInt(1), 255)
	for _, number := range []*big.Int{
		big.NewInt(0), big.NewInt(1), big.NewInt(2),
		new(big.Int).Sub(limit, big.NewInt(20)), new(big.Int).Sub(limit, big.NewInt(18)),
	} {
		raw := number.FillBytes(make([]byte, 32))
		slices.Reverse(raw)
		wrong = append(wrong, []any{one, common.Encode(raw)})
	}
	for _, value := range wrong {
		if refused, _ := refusesRelease(t, remote(addresses, value)); !refused {
			t.Errorf("the keys %v are accepted", value)
		}
	}
	wrong = [][]any{{}, {first}, {first, first}, {first, first + "2"}, {first, second, first}, {first, 5}}
	for _, address := range []string{
		"", "http://echo.aiomi.cloud/list", "HTTPS://echo.aiomi.cloud/list", "https://echo.aiomi.cloud",
		"https://echo.aiomi.cloud/", "https://echo.aiomi.cloud:8443/list", "https://user@echo.aiomi.cloud/list",
		"https://echo.aiomi.cloud/list?x=1", "https://echo.aiomi.cloud/list#x", "https://echo.aiomi.cloud/a list",
		"https://127.0.0.1/list", "https://localhost/list", "https://example.org/list",
		"https://lists.example.org/list", "https://server.invalid/list",
		"https://" + strings.Repeat("a", 56) + ".onion/list",
	} {
		wrong = append(wrong, []any{first, address})
	}
	for _, value := range wrong {
		if refused, _ := refusesRelease(t, remote(value, keys)); !refused {
			t.Errorf("the addresses %v are accepted", value)
		}
	}
}

func TestAReleaseWithoutTheListNeedsAnOption(t *testing.T) {
	const option = "--without-remote-catalog"
	const empty = `{"addresses":[],"keys":[]}`
	full := string(testkit.JSON(t, lists.Remote{
		Addresses: []string{"https://a.aiomi.cloud/1", "https://b.aiomi.cloud/1"},
		Keys:      []string{newPublicKey(t), newPublicKey(t)},
	}))
	for _, one := range []struct {
		text    string
		options []string
		refused bool
	}{{empty, []string{option}, false}, {empty, nil, true}, {full, nil, false}, {full, []string{option}, true}} {
		if refused, text := refusesRelease(t, one.text, one.options...); refused != one.refused {
			t.Errorf("%s %v: %s", one.text, one.options, text)
		}
	}
	for _, bad := range []string{
		"", "[]", "{}", `{"addresses":[],"keys":[],"keys":[]}`, `{"addresses":[],"keys":[],"a":1}`,
	} {
		for _, options := range [][]string{nil, {option}} {
			if refused, _ := refusesRelease(t, bad, options...); !refused {
				t.Errorf("%s %v is accepted", bad, options)
			}
		}
	}
}

// Everybody can calculate the keys of the tests, see testKey in internal/lists and TestKey in
// PushCatalogTest.kt. Neither a release nor a server may trust them.
func TestNobodyTrustsTheKeysOfTheTests(t *testing.T) {
	tool, err := os.ReadFile(releaseCheck)
	if err != nil {
		t.Fatal(err)
	}
	known := regexp.MustCompile(`(?m)^    "([\w-]{43})",$`).FindAllSubmatch(tool, -1)
	if len(known) != 3 {
		t.Errorf("the check of a release knows %d keys", len(known))
	}
	for _, name := range []string{"primary", "backup", "next"} {
		seed := sha256.Sum256([]byte("echo test catalog key, never ship: " + name))
		key := owner.PublicKey(ed25519.NewKeyFromSeed(seed[:]))
		for _, keys := range [][]string{{key, newPublicKey(t)}, {newPublicKey(t), key}} {
			text := testkit.JSON(t, lists.Remote{
				Addresses: []string{"https://a.aiomi.cloud/1", "https://b.aiomi.cloud/1"}, Keys: keys,
			})
			if refused, output := refusesRelease(t, string(text)); !refused || !strings.Contains(output, "is a test key") {
				t.Errorf("a release has the key %s: %s", name, output)
			}
			if _, err := lists.ParseRemote(text); err == nil || !strings.Contains(err.Error(), "is a test key") {
				t.Errorf("a server has the key %s: %v", name, err)
			}
		}
	}
}
