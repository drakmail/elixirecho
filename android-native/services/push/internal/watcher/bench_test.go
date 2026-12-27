package watcher

import (
	"fmt"
	"path/filepath"
	"testing"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/testkit"
)

// crowded is a Watcher with 2000 subscriptions in a file. The function returns a confirmed command
// for another one.
func crowded(b *testing.B) (*Watcher, func() string) {
	s := testkit.NewServers(b)
	options := Defaults()
	options.Capacity, options.MaxGroups = 1<<20, 1<<20
	w, err := New(s.W, filepath.Join(b.TempDir(), "db"), []string{s.G.Public.ID}, options)
	if err != nil {
		b.Fatal(err)
	}
	b.Cleanup(func() { w.Close() })
	expires := time.Now().Unix() + 13*86400
	number := 0
	next := func() string {
		number++
		token, box := owner(), common.Encode(testkit.Bytes(520))
		tag := fmt.Sprintf("%032x", number%2000)
		chat, err := parseLabel(tag)
		if err != nil {
			b.Fatal(err)
		}
		return s.Command(b, fields{
			"op": "set", "owner": token, "revision": 1, "expires": expires, "box": box,
			"gateway": s.G.Public.ID, "tag": tag, "wake": common.Encode(testkit.Bytes(32)),
			"pace": 120, "code": w.code(ownerHash(b, token), chat, s.G.Public.ID, expires, box),
		})
	}
	for range 2000 {
		if _, err := w.command(next(), true); err != nil {
			b.Fatal(err)
		}
	}
	w.cleanup()
	return w, next
}

func BenchmarkRegistration(b *testing.B) {
	w, next := crowded(b)
	for b.Loop() {
		b.StopTimer()
		command := next()
		b.StartTimer()
		if _, err := w.command(command, true); err != nil {
			b.Fatal(err)
		}
	}
}

// BenchmarkCleanup is what happens once a minute, here after 300 new subscriptions. The
// database grows all the time, so use -benchtime 50x.
func BenchmarkCleanup(b *testing.B) {
	w, next := crowded(b)
	w.synced["relay"] = true
	for b.Loop() {
		b.StopTimer()
		for range 300 {
			if _, err := w.command(next(), true); err != nil {
				b.Fatal(err)
			}
		}
		b.StartTimer()
		w.cleanup()
	}
}
