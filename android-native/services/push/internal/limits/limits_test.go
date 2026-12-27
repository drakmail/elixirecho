package limits_test

import (
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"

	"echo/push/internal/golden"
	"echo/push/internal/limits"
)

func near(a, b time.Duration) bool {
	return (a - b).Abs() < time.Millisecond
}

func TestRetryAfter(t *testing.T) {
	for value, want := range map[string]int{
		"5": 5, "0": 1, "99999": 3600, "-3": 30, strings.Repeat("9", 5000): 30,
		"Wed, 21 Oct 2026 07:28:00 GMT": 30, "²": 30,
	} {
		got := limits.RetryAfter(http.Header{"Retry-After": {value}})
		if got != time.Duration(want)*time.Second {
			t.Errorf("%.40q: %v, want %d s", value, got, want)
		}
	}
	if got := limits.RetryAfter(http.Header{}); got != 30*time.Second {
		t.Errorf("without a header: %v", got)
	}
}

func TestGoldenRetries(t *testing.T) {
	golden.Each(t, golden.Load(t).Retries, func(in *string, want *int) {
		header := http.Header{}
		if in != nil {
			header.Set("Retry-After", *in)
		}
		if got := limits.RetryAfter(header); got != time.Duration(*want)*time.Second {
			t.Errorf("%.40q: %v, want %d s", header, got, *want)
		}
	})
}

func TestRate(t *testing.T) {
	const now = 100 * time.Second
	rate := limits.NewRate(3, 10*time.Second)
	state := time.Duration(0)
	for _, want := range []time.Duration{100, 100, 100, 110, 120} {
		at := rate.Ready(state, now)
		if !near(at, want*time.Second) {
			t.Errorf("ready at %v, want %d s", at, want)
		}
		state = rate.Spend(state, at)
	}
	if at := rate.Ready(state, 500*time.Second); at != 500*time.Second {
		t.Errorf("ready at %v", at)
	}
	bucket := limits.NewBucket(2, time.Second)
	const five = 5 * time.Second
	if got := []bool{bucket.Take(five), bucket.Take(five), bucket.Take(five)}; !slices.Equal(got, []bool{true, true, false}) {
		t.Errorf("got %v", got)
	}
	if at := bucket.Ready(five); !near(at, 6*time.Second) {
		t.Errorf("ready at %v", at)
	}
}
