package watcher

import (
	"context"
	"crypto/rand"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"net/http"
	"strconv"
	"time"

	"github.com/coder/websocket"

	"echo/push/internal/common"
)

// Question is a request to observe a chat, made by the owner of the list instead of a phone.
//
// It is an ordinary one: a Watcher cannot tell it from a real phone except by the Gateway in it. The
// Watcher sends a code to that Gateway and forgets the request, because nobody confirms it. The chat
// does not exist, and the envelope has no address in it.
type Question struct {
	ID    string // of the event
	Box   string // comes back with the code
	event any
}

const (
	questionLife = 3600 // seconds
	questionSize = 1589 // of an envelope that a phone makes
	publishTime  = time.Minute
	publishPause = 100 * time.Millisecond
)

func NewQuestion(to common.Public, gateway string) (*Question, error) {
	random := make([]byte, 32+16+32+questionSize)
	rand.Read(random)
	now := time.Now().Unix()
	q := &Question{Box: common.Encode(random[80:])}
	clear, err := json.Marshal(struct {
		Op       string `json:"op"`
		Owner    string `json:"owner"`
		Revision int64  `json:"revision"`
		Expires  int64  `json:"expires"`
		Tag      label  `json:"tag"`
		Gateway  string `json:"gateway"`
		Box      string `json:"box"`
		Wake     string `json:"wake"`
		Pace     int64  `json:"pace"`
	}{
		"set", common.Encode(random[:32]), 1, now + questionLife, label(random[32:48]), gateway,
		q.Box, common.Encode(random[48:80]), 120,
	})
	if err != nil {
		return nil, err
	}
	sealed, err := common.Seal(to, clear, leaseContext)
	if err != nil {
		return nil, err
	}
	tags := [][]string{{"h", to.ID}, {"expiration", strconv.FormatInt(now+questionLife, 10)}}
	q.ID, q.event, err = signed(kindGroup, now, tags, prefix+sealed)
	return q, err
}

// Publish gives the questions to one relay and returns how many it has taken.
func Publish(ctx context.Context, client *http.Client, relay string, questions []*Question) (int, error) {
	ctx, cancel := context.WithTimeout(ctx, publishTime)
	defer cancel()
	conn, _, err := websocket.Dial(ctx, relay, &websocket.DialOptions{HTTPClient: client})
	if err != nil {
		return 0, errors.New("no connection")
	}
	defer conn.CloseNow()
	conn.SetReadLimit(maxFrame)
	waiting := map[string]bool{}
	for _, q := range questions {
		waiting[q.ID] = true
	}
	go func() {
		for _, q := range questions {
			data, err := json.Marshal([]any{"EVENT", q.event})
			if err != nil || conn.Write(ctx, websocket.MessageText, data) != nil || !sleep(ctx, publishPause) {
				return
			}
		}
	}()
	taken := 0
	for len(waiting) > 0 {
		_, data, err := conn.Read(ctx)
		if err != nil {
			if taken > 0 {
				err = nil
			} else {
				err = errors.New("no answer")
			}
			return taken, err
		}
		var parts []jsontext.Value
		if json.Unmarshal(data, &parts) != nil || len(parts) < 3 || string(parts[0]) != `"OK"` {
			continue
		}
		if id, err := common.Text(parts[1]); err == nil && waiting[id] {
			delete(waiting, id)
			if parts[2].Kind() == 't' {
				taken++
			}
		}
	}
	conn.Close(websocket.StatusNormalClosure, "")
	if taken == 0 {
		return 0, errors.New("it refuses all requests")
	}
	return taken, nil
}
