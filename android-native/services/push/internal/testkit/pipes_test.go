package testkit

import (
	"io"
	"testing"
	"testing/synctest"
	"time"
)

func TestBothEndsOfAPipeCanWriteFirst(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		pipes := NewPipes()
		defer pipes.Close()
		begin := time.Now()
		ended := make(chan string, 1)
		go func() {
			relay, err := pipes.Accept()
			if err != nil {
				t.Error(err)
				return
			}
			io.WriteString(relay, "pong")
			io.WriteString(relay, " and the end")
			relay.Close()
			ended <- "relay"
		}()
		client, err := pipes.Dial(t.Context(), "", "")
		if err != nil {
			t.Fatal(err)
		}
		if n, err := io.WriteString(client, "request"); n != 7 || err != nil {
			t.Errorf("%d bytes, %v", n, err)
		}
		<-ended
		// The relay has gone, but what it said still arrives.
		text, err := io.ReadAll(client)
		if string(text) != "pong and the end" || err != nil {
			t.Errorf("%q, %v", text, err)
		}
		if time.Since(begin) != 0 {
			t.Errorf("waited for %v", time.Since(begin))
		}
		client.Close()
		if _, err := client.Write([]byte("late")); err == nil {
			t.Error("a closed pipe takes data")
		}
	})
}
