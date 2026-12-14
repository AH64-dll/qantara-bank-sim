package day

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"

	v1 "bank/contracts/generated/go"
)

func TestSignedSnapshot(t *testing.T) {
	pub, private, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	c := Client{key: pub, seed: Seed{RunID: "run", PeriodID: "period", BusinessDate: "2026-03-01", Policy: "ORG-1"}}
	snap := v1.CloseSnapshot{SimulationId: "run", PeriodId: "period", BusinessDate: "2026-03-01", Policy: "ORG-1", Revision: 1, SourceDigest: strings.Repeat("a", 64),
		Totals: []v1.BookTotals{{Book: "CONV", Currency: "EGP", GrossDebitsPiastres: "100", GrossCreditsPiastres: "100"}, {Book: "ISL", Currency: "EGP", GrossDebitsPiastres: "0", GrossCreditsPiastres: "0"}}}
	sign := func(s v1.CloseSnapshot) v1.CloseSnapshot {
		raw, err := json.Marshal(s)
		if err != nil {
			t.Fatal(err)
		}
		var unsigned map[string]any
		if err = json.Unmarshal(raw, &unsigned); err != nil {
			t.Fatal(err)
		}
		delete(unsigned, "signature")
		canonical, err := json.Marshal(unsigned)
		if err != nil {
			t.Fatal(err)
		}
		s.Signature = base64.RawURLEncoding.EncodeToString(ed25519.Sign(private, canonical))
		return s
	}
	snap = sign(snap)
	if err = c.verify(snap); err != nil {
		t.Fatal(err)
	}
	other := snap
	other.SimulationId = "another"
	if c.verify(sign(other)) == nil {
		t.Fatal("accepted another run")
	}
	snap.Totals[0].GrossDebitsPiastres = "101"
	if c.verify(sign(snap)) == nil {
		t.Fatal("accepted unbalanced statement")
	}
	snap.Totals[0].GrossCreditsPiastres = "101"
	if c.verify(snap) == nil {
		t.Fatal("accepted altered balanced totals")
	}
}

func TestLocalOnly(t *testing.T) {
	if !local("http://127.0.0.1:3456", "") {
		t.Fatal("loopback refused")
	}
	for _, origin := range []string{"http://example.com:123", "http://127.0.0.1:123@other:234", "http://127.0.0.1:123?x", "http://localhost:123", "http://127.0.0.1:123/other"} {
		if local(origin, "") {
			t.Fatal(origin)
		}
	}
}
