package gateway

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"encoding/hex"
	"encoding/json/v2"
	"errors"
	"math/big"
	"slices"
	"strconv"
	"strings"
	"testing"
	"testing/synctest"
	"time"

	"echo/push/internal/common"
	"echo/push/internal/golden"
	"echo/push/internal/limits"
	"echo/push/internal/testkit"
)

// The expected values are recorded, see the package golden.

func goldenKeys(t *testing.T, file *golden.File) *common.Keys {
	t.Helper()
	keys := &common.Keys{}
	file.Read(t, file.Keys.Gateway, keys)
	return keys
}

// at runs a test at the simulated time of the records.
func at(t *testing.T, seconds int64, test func(t *testing.T)) {
	synctest.Test(t, func(t *testing.T) {
		time.Sleep(time.Until(time.Unix(seconds, 0)))
		test(t)
	})
}

// halved is the way in which the recorded private keys were made from noise.
func halved(t *testing.T, noise string) *ecdh.PrivateKey {
	t.Helper()
	number, ok := new(big.Int).SetString(noise, 16)
	if !ok {
		t.Fatal("not a number")
	}
	key, err := ecdh.P256().NewPrivateKey(number.Rsh(number, 1).FillBytes(make([]byte, 32)))
	if err != nil {
		t.Fatal(err)
	}
	return key
}

func TestGoldenWebPush(t *testing.T) {
	golden.Each(t, golden.Load(t).WebPush, func(in struct {
		Phone, Key, Salt, Auth, P256dh string
		Code                           *string
	}, out *struct{ Body, Clear string }) {
		phone := halved(t, in.Phone)
		auth, err1 := common.Decode(in.Auth)
		salt, err2 := hex.DecodeString(in.Salt)
		recorded, err3 := common.Decode(out.Body)
		if err := errors.Join(err1, err2, err3); err != nil {
			t.Fatal(err)
		}
		text := signalText
		if in.Code != nil {
			text += ":" + *in.Code
		}
		if string(pad(text)) != out.Clear {
			t.Errorf("wrong text %q", pad(text))
		}
		body, err := encrypt(pad(text), phone.PublicKey(), auth, halved(t, in.Key), salt)
		if err != nil || !bytes.Equal(body, recorded) {
			t.Errorf("another body, %v", err)
		}
		if clear, err := testkit.Decrypt(recorded, auth, phone); err != nil || string(clear) != out.Clear {
			t.Errorf("the phone reads %q, %v", clear, err)
		}
	})
}

func TestGoldenVAPID(t *testing.T) {
	file := golden.Load(t)
	key, err := goldenKeys(t, file).SigningKey()
	if err != nil {
		t.Fatal(err)
	}
	golden.Each(t, file.VAPID, func(contact string, out *struct {
		Head      string
		Claims    map[string]any
		Order     []string
		Signature int
		Public    string
	}) {
		text, err := authorization(key, contact, file.Now)
		if err != nil {
			t.Fatal(err)
		}
		token, public, _ := strings.Cut(strings.TrimPrefix(text, "vapid t="), ", k=")
		parts := strings.Split(token, ".")
		if len(parts) != 3 || parts[0] != out.Head || public != out.Public {
			t.Fatalf("wrong header %q", text)
		}
		raw, err1 := common.Decode(parts[1])
		signature, err2 := common.Decode(parts[2])
		var claims map[string]any
		if err := errors.Join(err1, err2, json.Unmarshal(raw, &claims)); err != nil {
			t.Fatal(err)
		}
		if len(signature) != out.Signature {
			t.Errorf("a signature of %d bytes", len(signature))
		}
		if got, want := testkit.JSON(t, claims), testkit.JSON(t, out.Claims); !bytes.Equal(got, want) {
			t.Errorf("claims %s, want %s", got, want)
		}
	})
}

func TestGoldenRates(t *testing.T) {
	rates := map[string]limits.Rate{"wake": wakeRate, "confirm": confirmRate}
	if found := golden.CheckRates(t, rates); found != len(rates) {
		t.Errorf("%d rates of %d", found, len(rates))
	}
}

func TestGoldenStory(t *testing.T) {
	file := golden.Load(t)
	at(t, file.Now, func(t *testing.T) {
		keys := goldenKeys(t, file)
		begin := time.Now()
		answers := map[string]int{}
		posts := [][3]any{}
		g, err := prepare(keys, func(_ context.Context, sub *Subscription, code string) error {
			phone := strings.TrimPrefix(sub.Endpoint, "https://fcm.googleapis.com/wp/test")
			number, err := strconv.Atoi(phone)
			if err != nil {
				t.Error(err)
			}
			posts = append(posts, [3]any{round(time.Since(begin)), number, code != ""})
			switch after := answers[phone]; after {
			case 0:
				return nil
			case 1:
				return ErrRefused
			case 2:
				return ErrGone
			case 3:
				return errors.New("no connection")
			default:
				return &limits.Busy{After: time.Duration(after) * time.Second}
			}
		}, 0, 5)
		if err != nil {
			t.Fatal(err)
		}
		g.uniform = func(low, _ time.Duration) time.Duration { return low }
		g.posts = 1     // so that the order of simultaneous requests is certain
		g.repeats = nil // the recorded Gateway gave up after one error of the network
		g.run()
		defer g.Close()
		boxes := map[[2]int]string{}
		for phone := range 9 {
			public := halved(t, hex.EncodeToString(testkit.Fake("phone", phone, 32))).PublicKey()
			for grant := range 3 {
				boxes[[2]int{phone, grant}] = testkit.Seal(t, keys.Public, fields{
					"endpoint": "https://fcm.googleapis.com/wp/test" + strconv.Itoa(phone),
					"auth":     common.Encode(testkit.Fake("auth", phone, 16)),
					"p256dh":   common.Encode(public.Bytes()),
					"gateway":  keys.Public.ID,
					"expires":  file.Now + common.Lease,
				}, deliveryContext)
			}
		}
		results := []int{}
		for _, value := range file.Gateway.Cases {
			var c struct {
				Op                            string
				Pause                         float64
				Watcher, Phone, Grant, Google int
				Code                          bool
			}
			file.Read(t, value, &c)
			if c.Op == "wait" {
				time.Sleep(time.Duration(c.Pause*100+0.5) * 10 * time.Millisecond)
				synctest.Wait()
				continue
			}
			answers[strconv.Itoa(c.Phone)] = c.Google
			var code *string
			if c.Code {
				text := someCode
				code = &text
			}
			err := g.Accept(boxes[[2]int{c.Phone, c.Grant}], code, strconv.Itoa(c.Watcher))
			var busy *limits.Busy
			switch {
			case errors.As(err, &busy):
				results = append(results, int(busy.After/time.Second))
			case err != nil:
				t.Fatal(err)
			default:
				results = append(results, 0)
			}
		}
		synctest.Wait()
		var want struct {
			Answers []int
			Posts   [][3]any
			Stats   Stats
		}
		file.Read(t, file.Gateway.Result, &want)
		if !slices.Equal(results, want.Answers) {
			t.Error("other answers")
		}
		if len(posts) != len(want.Posts) {
			t.Errorf("%d requests, want %d", len(posts), len(want.Posts))
		}
		for i := range min(len(posts), len(want.Posts)) {
			if got, want := testkit.JSON(t, posts[i]), testkit.JSON(t, want.Posts[i]); !bytes.Equal(got, want) {
				t.Fatalf("request %d: %s, want %s", i, got, want)
			}
		}
		if got := g.Stats(); got != want.Stats {
			t.Errorf("%+v, want %+v", got, want.Stats)
		}
	})
}

func round(d time.Duration) float64 {
	return float64((d+5*time.Millisecond)/(10*time.Millisecond)) / 100
}
