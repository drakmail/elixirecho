package common

import (
	"encoding/json/v2"
	"testing"

	"echo/push/internal/golden"
)

func FuzzCatalog(f *testing.F) {
	for _, c := range golden.Load(f).Catalogs {
		f.Add([]byte(c.In))
	}
	f.Fuzz(func(t *testing.T, data []byte) {
		catalog, err := ParseCatalog(data)
		if err != nil {
			return
		}
		again, err := json.Marshal(catalog)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := ParseCatalog(again); err != nil {
			t.Errorf("%s: %v", again, err)
		}
	})
}

func FuzzText(f *testing.F) {
	for _, seed := range []string{`"a"`, `"\ud83d"`, `"\u0000\"\\é"`, `"👋"`, `5`, `null`, `{"a":1,"a":2}`} {
		f.Add([]byte(seed))
	}
	f.Fuzz(func(t *testing.T, data []byte) {
		_, _ = Object(data)
		_, _ = Integer(data)
		text, err := Text(data)
		if err != nil {
			return
		}
		quoted, err := AppendQuoted(nil, text)
		if err != nil {
			return
		}
		if again, err := Text(quoted); err != nil || again != text {
			t.Errorf("%q has become %q, %v", text, again, err)
		}
	})
}
