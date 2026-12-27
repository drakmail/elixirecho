// Package golden reads testdata/golden.json, for tests only.
//
// The first version of the servers was written in Python. In December 2026, just before it was
// removed, it recorded golden.json: inputs and what it made of them. testdata/behaviour.tsv is the
// table of its tests. Both are fixed vectors. They prove that the format has not moved since then, so
// nobody generates them again, and there is no program for that any more. If a test with them fails,
// the change breaks phones and servers in use.
package golden

import (
	"encoding/json/jsontext"
	"encoding/json/v2"
	"math"
	"os"
	"path/filepath"
	"runtime"
	"testing"
	"time"

	"echo/push/internal/limits"
)

// Case is an input and what was made of it. A nil output means that it was rejected.
type Case struct {
	In  jsontext.Value `json:"in"`
	Out jsontext.Value `json:"out"`
}

type Story struct {
	Cases  []jsontext.Value `json:"cases"`
	Result jsontext.Value   `json:"result"`
}

// File holds throwaway keys. Never use them for a server.
type File struct {
	Warning string `json:"warning"`
	Now     int64  `json:"now"`
	Keys    struct {
		Watcher      jsontext.Value `json:"watcher"`
		Gateway      jsontext.Value `json:"gateway"`
		Access       jsontext.Value `json:"access"`
		AccessPublic jsontext.Value `json:"access_public"`
	} `json:"keys"`
	Sealed    []Case `json:"sealed"`
	Codes     []Case `json:"codes"`
	Marks     []Case `json:"marks"`
	Messages  []Case `json:"messages"`
	Events    []Case `json:"events"`
	Auth      []Case `json:"auth"`
	Batches   []Case `json:"batches"`
	WebPush   []Case `json:"webpush"`
	VAPID     []Case `json:"vapid"`
	Rates     []Case `json:"rates"`
	Retries   []Case `json:"retries"`
	Operators []Case `json:"operators"`
	Same      []Case `json:"same"`
	Catalogs  []Case `json:"catalogs"`
	Addresses []Case `json:"addresses"`
	Hosts     []Case `json:"hosts"`
	HTTP      Story  `json:"http"`
	Watcher   Story  `json:"watcher"`
	Gateway   Story  `json:"gateway"`
}

var lenient = json.JoinOptions(
	jsontext.AllowDuplicateNames(true), jsontext.AllowInvalidUTF8(true),
	json.MatchCaseInsensitiveNames(true),
)

func Load(t testing.TB) *File {
	t.Helper()
	_, here, _, _ := runtime.Caller(0)
	data, err := os.ReadFile(filepath.Join(filepath.Dir(here), "../../testdata/golden.json"))
	if err != nil {
		t.Fatal(err)
	}
	file := &File{}
	if err := json.Unmarshal(data, file, lenient, json.RejectUnknownMembers(true)); err != nil {
		t.Fatal(err)
	}
	return file
}

func (f *File) Read(t testing.TB, value jsontext.Value, into any) {
	t.Helper()
	if err := json.Unmarshal(value, into, lenient); err != nil {
		t.Fatalf("%.200s: %v", value, err)
	}
}

// Each calls the check for every case.
func Each[In, Out any](t *testing.T, cases []Case, check func(in In, out *Out)) {
	t.Helper()
	if len(cases) == 0 {
		t.Fatal("no recorded cases")
	}
	for _, c := range cases {
		var in In
		var out *Out
		if err := json.Unmarshal(c.In, &in, lenient); err != nil {
			t.Fatalf("%.200s: %v", c.In, err)
		}
		if err := json.Unmarshal(c.Out, &out, lenient); err != nil {
			t.Fatalf("%.200s: %v", c.Out, err)
		}
		check(in, out)
	}
}

// CheckRates compares the limits and returns how many of them the file has.
func CheckRates(t *testing.T, rates map[string]limits.Rate) (found int) {
	t.Helper()
	near := func(got time.Duration, want float64) bool {
		return math.Abs(got.Seconds()-want) < 0.002
	}
	Each(t, Load(t).Rates, func(in struct {
		Name  string
		Times []float64
	}, out *[][2]float64) {
		rate, known := rates[in.Name]
		if !known {
			return // of the other role
		}
		found++
		var state time.Duration
		for i, seconds := range in.Times {
			at := rate.Ready(state, time.Duration(seconds*float64(time.Second)))
			state = rate.Spend(state, at)
			if want := (*out)[i]; !near(at, want[0]) || !near(state, want[1]) {
				t.Fatalf("%s: action %d at %v, then %v, want %v", in.Name, i, at, state, want)
			}
		}
	})
	return found
}
