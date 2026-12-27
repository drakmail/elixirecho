package common

import (
	"encoding/json/jsontext"
	"encoding/json/v2"
	"reflect"
	"testing"

	"echo/push/internal/golden"
)

// The Python servers have recorded all of these, see golden.py.

func TestGoldenEnvelopes(t *testing.T) {
	file := golden.Load(t)
	var w, g Keys
	file.Read(t, file.Keys.Watcher, &w)
	file.Read(t, file.Keys.Gateway, &g)
	lease, err := w.Box(RoleWatcher, "echo/push/v2/lease")
	if err != nil {
		t.Fatal(err)
	}
	delivery, err := g.Box(RoleGateway, "echo/push/v2/delivery")
	if err != nil {
		t.Fatal(err)
	}
	golden.Each(t, file.Sealed, func(in struct{ Context, Box string }, out *map[string]any) {
		box := map[string]*Box{"lease": lease, "delivery": delivery}[in.Context]
		var clear map[string]any
		data, err := box.Open(in.Box)
		if err == nil {
			_, err = Object(data)
		}
		if err == nil {
			err = json.Unmarshal(data, &clear)
		}
		if (err == nil) != (out != nil) {
			t.Fatalf("%.80s: got %v", in.Box, err)
		}
		if out != nil && !reflect.DeepEqual(clear, *out) {
			t.Errorf("got %v, want %v", clear, *out)
		}
	})
	if _, err := w.Box(RoleGateway, "echo/push/v2/delivery"); err == nil {
		t.Error("the keys of a Watcher work for a Gateway")
	}
}

func TestGoldenOperators(t *testing.T) {
	file := golden.Load(t)
	golden.Each(t, file.Operators, func(in jsontext.Value, good *bool) {
		name, err := Text(in)
		if err == nil {
			err = CheckOperator(name)
		}
		if (err == nil) != *good {
			t.Errorf("%s: got %v, want %v", in, err, *good)
		}
	})
	golden.Each(t, file.Same, func(in [2]string, same *bool) {
		if SameOperator(in[0], in[1]) != *same {
			t.Errorf("%q: want %v", in, *same)
		}
	})
}

func TestGoldenCatalogs(t *testing.T) {
	file := golden.Load(t)
	golden.Each(t, file.Catalogs, func(in jsontext.Value, out *string) {
		catalog, err := ParseCatalog(in)
		if (err == nil) != (out != nil) {
			t.Fatalf("%.300s: got %v", in, err)
		}
		if out != nil {
			text, err := json.Marshal(catalog)
			if err != nil || string(text) != *out {
				t.Errorf("got %s, want %s", text, *out)
			}
		}
	})
}

func TestGoldenOnionHosts(t *testing.T) {
	file := golden.Load(t)
	golden.Each(t, file.Hosts, func(in string, good *bool) {
		if IsOnionHost(in) != *good {
			t.Errorf("%q: want %v", in, *good)
		}
	})
}
