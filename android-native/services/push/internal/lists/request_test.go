package lists

import (
	"bytes"
	"crypto/ed25519"
	"strings"
	"testing"
	"time"

	"echo/push/internal/common"
)

func newRequest(t testing.TB, role string) (*Request, *common.Link) {
	t.Helper()
	r := &Request{Action: Join, Made: time.Unix(1_800_000_000, 0).UTC(), Contact: "@somebody, Matrix"}
	public, link := newServer(t, role, "Оператор 👋")
	agree := common.Encode(link.Agree.PublicKey().Bytes())
	if role == common.RoleWatcher {
		r.Watcher = &Watcher{public, agree, common.Encode(link.Tor.PublicKey().Bytes())}
	} else {
		r.Gateway = &Gateway{public, agree, common.OnionHost(link.Onion.Public().(ed25519.PublicKey))}
	}
	return r, link
}

func TestARequestSurvivesAMessenger(t *testing.T) {
	r, link := newRequest(t, common.RoleGateway)
	block, err := r.Seal(link.Request, nil)
	must(t, err)
	t.Logf("%d characters", len(block))
	if strings.ContainsAny(block, "_-*`~") {
		t.Error("a messenger could take a part of the text for its own signs")
	}
	other, otherLink := newRequest(t, common.RoleWatcher)
	second, err := other.Seal(otherLink.Request, nil)
	must(t, err)
	for name, message := range map[string]string{
		"plain":      block + second,
		"windows":    strings.ReplaceAll(block+second, "\n", "\r\n"),
		"quoted":     "> " + strings.ReplaceAll(block+second, "\n", "\n> "),
		"one line":   strings.ReplaceAll(block+second, "\n", " "),
		"with words": "Hello!\n\n" + block + "\nand the second:\n" + second + "\nBye",
	} {
		found, err := ReadRequests(message)
		if err != nil || len(found) != 2 {
			t.Errorf("%s: %d requests, %v", name, len(found), err)
			continue
		}
		if !bytes.Equal(text(t, found[0].Request), text(t, r)) || !bytes.Equal(text(t, found[1].Request), text(t, other)) {
			t.Errorf("%s: another request", name)
		}
	}
}

func TestADamagedRequestIsRefused(t *testing.T) {
	r, link := newRequest(t, common.RoleWatcher)
	block, err := r.Seal(link.Request, nil)
	must(t, err)
	body := strings.TrimSuffix(strings.TrimPrefix(block, firstLine+"\n"), lastLine+"\n")
	for i := 0; i < len(body); i += 7 {
		wrong := []byte(body)
		if wrong[i] == '\n' {
			continue
		}
		if wrong[i] == 'A' {
			wrong[i] = 'B'
		} else {
			wrong[i] = 'A'
		}
		if _, err := readRequest(string(wrong)); err == nil {
			t.Errorf("character %d does not matter", i)
		}
	}
	for _, wrong := range []string{
		"", "Hello", firstLine, firstLine + "\n" + body, firstLine + lastLine, strings.Replace(block, "\n", "\n!", 2),
		firstLine + strings.Repeat("A", maxRequest+4) + lastLine,
	} {
		if _, err := ReadRequests(wrong); err == nil {
			t.Errorf("%.40q is accepted", wrong)
		}
	}
	// A server cannot speak for another one, and wrong content stays wrong with a good signature.
	for name, change := range map[string]func(*Request){
		"action":   func(r *Request) { r.Action = "stay" },
		"nobody":   func(r *Request) { r.Watcher = nil },
		"both":     func(r *Request) { r.Gateway = &Gateway{} },
		"contact":  func(r *Request) { r.Contact = "a\nb" },
		"long":     func(r *Request) { r.Contact = strings.Repeat("a", maxContact+1) },
		"replaces": func(r *Request) { r.Replaces = "x" },
		"key":      func(r *Request) { r.Watcher.Link = "x" },
	} {
		wrong, link := newRequest(t, common.RoleWatcher)
		change(wrong)
		if _, err := wrong.Seal(link.Request, nil); err == nil {
			t.Errorf("a wrong request is made: %s", name)
		}
	}
}

func TestAReplacementNeedsBothKeys(t *testing.T) {
	r, link := newRequest(t, common.RoleGateway)
	_, old := newServer(t, common.RoleGateway, "Beta")
	r.Replaces = strings.Repeat("ab", 16)
	if block, err := r.Seal(link.Request, nil); err == nil {
		if _, err := ReadRequests(block); err == nil {
			t.Error("there is no signature of the old server")
		}
	}
	block, err := r.Seal(link.Request, old.Request)
	must(t, err)
	found, err := ReadRequests(block)
	must(t, err)
	if !found[0].ComesFrom(public(old.Request)) || found[0].ComesFrom(public(link.Request)) {
		t.Error("the wrong server has agreed")
	}
	r.Replaces = ""
	block, err = r.Seal(link.Request, nil)
	must(t, err)
	found, err = ReadRequests(block)
	must(t, err)
	if !found[0].ComesFrom(public(link.Request)) || found[0].ComesFrom(public(old.Request)) {
		t.Error("the request comes from somebody else")
	}
}
