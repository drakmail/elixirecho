package lists

import (
	"bytes"
	"testing"

	"echo/push/internal/common"
)

func FuzzServers(f *testing.F) {
	good := text(f, newList(f, 2, 2))
	f.Add(good)
	f.Add([]byte(noServers))
	f.Add([]byte(`{"watchers":[{"operator":"a"}],"gateways":[]}`))
	f.Fuzz(func(t *testing.T, data []byte) {
		list, err := ParseList(data)
		if err != nil {
			return
		}
		if again := text(t, list); !bytes.Equal(again, data) {
			t.Errorf("%q has another spelling %q", data, again)
		}
	})
}

func FuzzSigned(f *testing.F) {
	for _, kind := range []*Kind{Phones, Servers} {
		file, err := kind.Sign(primary, 5, []byte(noServers))
		must(f, err)
		f.Add(file)
	}
	f.Fuzz(func(t *testing.T, data []byte) {
		_, stamp, err := OpenServers(data, trusted)
		if again, _ := Servers.Stamp(data, trusted); err == nil && again != stamp {
			t.Error("two answers for one file")
		}
		if _, _, other := OpenPhones(data, trusted); err == nil && other == nil {
			t.Error("a file is good for both lists")
		}
	})
}

func FuzzRemote(f *testing.F) {
	f.Add([]byte(`{"addresses":[],"keys":[]}`))
	f.Add([]byte(`{"addresses":["https://a.example.org/x","https://b.example.org/x"],` +
		`"keys":["11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo","PUAXw-hDiVqStwqnTRt-vJyYLM8uxJaMwM1V8Sr0Zgw"]}`))
	f.Fuzz(func(t *testing.T, data []byte) {
		r, err := ParseRemote(data)
		if err == nil && len(r.Addresses) != 0 && (len(r.Addresses) != 2 || len(r.Keys) != 2) {
			t.Errorf("%q is accepted", data)
		}
	})
}

func FuzzRequest(f *testing.F) {
	for _, role := range []string{common.RoleWatcher, common.RoleGateway} {
		r, link := newRequest(f, role)
		block, err := r.Seal(link.Request, nil)
		must(f, err)
		f.Add(block)
	}
	f.Fuzz(func(t *testing.T, message string) {
		found, err := ReadRequests(message)
		if err != nil {
			return
		}
		for _, r := range found {
			if err := r.check(); err != nil || r.Proof == "" {
				t.Errorf("a wrong request is accepted: %v", err)
			}
		}
	})
}
