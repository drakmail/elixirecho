package tor

import (
	"bytes"
	"fmt"
	"net/netip"
	"regexp"
	"strings"
	"time"
	"unicode"

	"echo/push/internal/limits"
)

// voice reads the log of Tor and passes on what an operator has to know: warnings, without the
// addresses of others, and the same one only once in an hour.
type voice struct {
	say    func(string)
	now    func() time.Duration
	line   []byte // that has not ended yet
	said   map[string]*warning
	budget *limits.Bucket
}

type warning struct {
	at   time.Duration
	more int // how often it came again
}

const (
	repeatAfter = time.Hour
	maxWarnings = 100 // that are remembered
	maxLine     = 500
)

func newVoice(say func(string)) *voice {
	begin := time.Now()
	return &voice{
		say: say, now: func() time.Duration { return time.Since(begin) }, said: map[string]*warning{},
		budget: limits.NewBucket(20, 5*time.Minute),
	}
}

func (v *voice) Write(data []byte) (int, error) {
	for rest := data; len(rest) > 0; {
		line, after, ended := bytes.Cut(rest, []byte("\n"))
		v.line = append(v.line, line[:min(len(line), maxLine-min(len(v.line), maxLine))]...)
		if ended {
			v.hear(string(v.line))
			v.line = v.line[:0]
		}
		rest = after
	}
	return len(data), nil
}

// Tor writes "Dec 27 12:00:00.000 [warn] text". Other lines come from the system if it cannot even
// start.
var logLine = regexp.MustCompile(`^[A-Z][a-z]{2} [0-9]{2} [0-9:.]+ \[([a-z]+)\] (.*)$`)

func (v *voice) hear(line string) {
	if parts := logLine.FindStringSubmatch(line); parts != nil {
		if parts[1] != "warn" && parts[1] != "err" {
			return
		}
		line = parts[2]
	}
	line = strings.TrimSpace(discreet(strings.Map(func(c rune) rune {
		if unicode.IsPrint(c) {
			return c
		}
		return -1
	}, line)))
	if line == "" {
		return
	}
	// Two warnings that differ only in numbers are the same.
	key := strings.Map(func(c rune) rune {
		if unicode.IsDigit(c) {
			return -1
		}
		return c
	}, line)
	now := v.now()
	last := v.said[key]
	if last != nil && now-last.at < repeatAfter || !v.budget.Take(now) {
		if last != nil {
			last.more++
		}
		return
	}
	if last == nil && len(v.said) >= maxWarnings {
		clear(v.said)
	}
	if last != nil && last.more > 0 {
		line = fmt.Sprintf("%s (%d times since the last message)", line, last.more+1)
	}
	v.said[key] = &warning{at: now}
	v.say("Tor: " + line)
}

var (
	onionName   = regexp.MustCompile(`[a-zA-Z2-7]{56}(\.onion)?`)
	fingerprint = regexp.MustCompile(`\$?[0-9A-Fa-f]{40}([~=][0-9A-Za-z]{1,19})?`)
	address     = regexp.MustCompile(`[0-9]{1,3}(\.[0-9]{1,3}){3}|[0-9A-Fa-f]*:[0-9A-Fa-f]*:[0-9A-Fa-f:.]*`)
)

// discreet hides the addresses of other computers. Tor does this too, but not in every message.
func discreet(line string) string {
	const hidden = "[hidden]"
	line = onionName.ReplaceAllString(line, hidden)
	line = fingerprint.ReplaceAllString(line, hidden)
	return address.ReplaceAllStringFunc(line, func(text string) string {
		ip, err := netip.ParseAddr(text)
		// A version of Tor looks like an address that begins with zero.
		if err != nil || ip.IsLoopback() || strings.HasPrefix(text, "0.") {
			return text
		}
		return hidden
	})
}
