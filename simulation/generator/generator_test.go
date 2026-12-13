package generator

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	v1 "bank/contracts/generated/go"
)

func loadF0Fixtures(t *testing.T) ([]byte, []byte) {
	t.Helper()
	mRaw, err := os.ReadFile(filepath.Join("..", "..", "contracts", "examples", "manifest.json"))
	if err != nil {
		t.Fatalf("read F0 manifest: %v", err)
	}
	oRaw, err := os.ReadFile(filepath.Join("..", "..", "contracts", "examples", "opening.json"))
	if err != nil {
		t.Fatalf("read F0 opening: %v", err)
	}
	return mRaw, oRaw
}

func mutateManifest(t *testing.T, base []byte, fn func(map[string]any)) []byte {
	t.Helper()
	var obj map[string]any
	if err := json.Unmarshal(base, &obj); err != nil {
		t.Fatalf("unmarshal manifest: %v", err)
	}
	fn(obj)
	out, err := json.Marshal(obj)
	if err != nil {
		t.Fatalf("marshal mutated manifest: %v", err)
	}
	return out
}

func sha256Hex(b []byte) string {
	s := sha256.Sum256(b)
	return hex.EncodeToString(s[:])
}

func TestF0ManifestValidateAndDeterministicTwice(t *testing.T) {
	mRaw, oRaw := loadF0Fixtures(t)

	_, _, report, err := Validate(mRaw, oRaw, DefaultLimits())
	if err != nil {
		t.Fatalf("F0 manifest should validate cleanly: %v", err)
	}
	if !report.Valid || report.FundingPiastres != "500000" {
		t.Fatalf("unexpected report: %+v", report)
	}
	if !report.CapitalAssessment.BelowInstitutionalMinimum {
		t.Fatalf("expected miniature 5000 EGP fixture to be flagged below EG02 5B EGP minimum")
	}

	r1, err := Generate(mRaw, oRaw, Options{})
	if err != nil {
		t.Fatalf("first generate failed: %v", err)
	}
	r2, err := Generate(mRaw, oRaw, Options{})
	if err != nil {
		t.Fatalf("second generate failed: %v", err)
	}

	if r1.StreamDigest != r2.StreamDigest || r1.ChainDigest != r2.ChainDigest {
		t.Fatalf("determinism mismatch: run1=(%s,%s) run2=(%s,%s)", r1.StreamDigest, r1.ChainDigest, r2.StreamDigest, r2.ChainDigest)
	}
	if len(r1.Commands) != 7 || len(r2.Commands) != 7 {
		t.Fatalf("expected 7 commands for F0 timeline, got %d and %d", len(r1.Commands), len(r2.Commands))
	}

	var prevInstant time.Time
	for i := range r1.Commands {
		c1, c2 := r1.Commands[i], r2.Commands[i]
		b1, _ := MarshalCanonicalCommand(c1)
		b2, _ := MarshalCanonicalCommand(c2)
		if !bytes.Equal(b1, b2) {
			t.Fatalf("command %d differs between runs:\n%s\n%s", i+1, b1, b2)
		}
		if c1.Ordinal != uint64(i+1) {
			t.Fatalf("expected ordinal %d, got %d", i+1, c1.Ordinal)
		}
		inst, err := time.Parse(time.RFC3339, c1.BusinessInstant)
		if err != nil {
			t.Fatalf("invalid instant %q: %v", c1.BusinessInstant, err)
		}
		if i > 0 && inst.Before(prevInstant) {
			t.Fatalf("commands out of chronological order at ordinal %d", c1.Ordinal)
		}
		prevInstant = inst
		if !IsValidIdentifier(c1.IdempotencyKey) || !IsValidIdentifier(c1.EventID) || !IsValidIdentifier(c1.ActorID) {
			t.Fatalf("non-compliant OpenAPI ID at ordinal %d", c1.Ordinal)
		}
	}

	// Verify API v1 payload compatibility with contracts/generated/go types.
	var payReq v1.PayrollRequest
	if err := json.Unmarshal(r1.Commands[2].Payload, &payReq); err != nil {
		t.Fatalf("submit payload does not decode into v1.PayrollRequest: %v", err)
	}
	if payReq.DebitAccountId != "company-a" || len(payReq.Items) != 1 || payReq.Items[0].Amount.Piastres != "300000" {
		t.Fatalf("unexpected payroll payload: %+v", payReq)
	}
	var appReq v1.ApprovalRequest
	if err := json.Unmarshal(r1.Commands[4].Payload, &appReq); err != nil {
		t.Fatalf("approve payload does not decode into v1.ApprovalRequest: %v", err)
	}
	if appReq.Decision != "APPROVE" || appReq.Revision != 1 {
		t.Fatalf("unexpected approval payload: %+v", appReq)
	}

	// Verify distinct principals for maker (submit/denySelf) vs checker (approve).
	if r1.Commands[2].PrincipalID != r1.Commands[3].PrincipalID {
		t.Fatalf("denySelf should use preparer principal")
	}
	if r1.Commands[2].PrincipalID == r1.Commands[4].PrincipalID {
		t.Fatalf("approve must use a signatory principal distinct from preparer")
	}
}

func TestDifferentSeedProducesDifferentStream(t *testing.T) {
	mRaw, oRaw := loadF0Fixtures(t)
	mRaw2 := mutateManifest(t, mRaw, func(obj map[string]any) {
		obj["seed"] = 99
	})
	r1, err := Generate(mRaw, oRaw, Options{})
	if err != nil {
		t.Fatalf("run1: %v", err)
	}
	r2, err := Generate(mRaw2, oRaw, Options{})
	if err != nil {
		t.Fatalf("run2: %v", err)
	}
	if r1.StreamDigest == r2.StreamDigest || r1.RunID == r2.RunID {
		t.Fatalf("different seeds must yield distinct runId and streamDigest")
	}
}

func TestStableKeysIndependentOfRetryCount(t *testing.T) {
	k1 := DeriveIdempotencyKey("sim-1", "actor-preparer-001", "SUBMIT_PAYROLL", "evt-submit-abc")
	k2 := DeriveIdempotencyKey("sim-1", "actor-preparer-001", "SUBMIT_PAYROLL", "evt-submit-abc")
	if k1 != k2 || !IsValidIdentifier(k1) {
		t.Fatalf("idempotency key not stable or invalid: %q vs %q", k1, k2)
	}
	kOtherActor := DeriveIdempotencyKey("sim-1", "actor-signatory-001", "SUBMIT_PAYROLL", "evt-submit-abc")
	if k1 == kOtherActor {
		t.Fatalf("different actors must get different idempotency keys")
	}
}

func TestIdempotentCapitalAllocationNeverMultipliedByBranchesOrDays(t *testing.T) {
	mRaw, oRaw := loadF0Fixtures(t)

	// 1. Direct CapitalAllocator idempotency and conflict test.
	entries, oSHA, err := ParseOpening(oRaw)
	if err != nil {
		t.Fatalf("parse opening: %v", err)
	}
	alloc := NewCapitalAllocator()
	a1, created1, err := alloc.Allocate("sim-cap-1", oSHA, entries)
	if err != nil || !created1 || a1.TotalPiastres != "500000" {
		t.Fatalf("first allocate failed: alloc=%+v created=%v err=%v", a1, created1, err)
	}
	a2, created2, err := alloc.Allocate("sim-cap-1", oSHA, entries)
	if err != nil || created2 || a2.IdempotencyKey != a1.IdempotencyKey || a2.EffectID != a1.EffectID {
		t.Fatalf("second allocate should be idempotent no-op: alloc=%+v created=%v err=%v", a2, created2, err)
	}
	if alloc.AllocationCount("sim-cap-1") != 1 {
		t.Fatalf("expected allocation count 1, got %d", alloc.AllocationCount("sim-cap-1"))
	}
	// Conflicting re-allocation for same run must fail.
	conflictEntries := []OpeningEntry{{Book: "CONV", Currency: "EGP", Branch: "B", Debit: "1020", Credit: "3010", Piastres: "900000"}}
	if _, _, err := alloc.Allocate("sim-cap-1", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", conflictEntries); !errors.Is(err, ErrCapitalConflict) {
		t.Fatalf("expected ErrCapitalConflict, got %v", err)
	}

	// 2. Multi-branch (5 branches) + multi-day (3 days) run must allocate capital ONCE (500000, NOT 2500000 or 1500000).
	multi := mutateManifest(t, mRaw, func(obj map[string]any) {
		obj["branches"] = []string{"A", "B", "C", "D", "E"}
		obj["actors"] = map[string]any{"preparers": 1, "signatories": 1, "employees": 1, "tellers": 5}
		obj["stopAfterDays"] = 3
		obj["maxCommands"] = 100
	})
	res, err := Generate(multi, oRaw, Options{})
	if err != nil {
		t.Fatalf("multi-branch/day generate failed: %v", err)
	}
	if res.CapitalAllocationCount != 1 || res.CapitalPiastres != "500000" {
		t.Fatalf("expected 1 capital allocation of 500000, got count=%d piastres=%s", res.CapitalAllocationCount, res.CapitalPiastres)
	}
	openingCmds := 0
	for _, cmd := range res.Commands {
		if cmd.Operation == "BOOTSTRAP_OPENING" {
			openingCmds++
		}
	}
	if openingCmds != 1 {
		t.Fatalf("expected exactly 1 BOOTSTRAP_OPENING command across 5 branches and 3 days, got %d", openingCmds)
	}
}

func TestCheckpointResumeExactStreamDigestContinuity(t *testing.T) {
	mRaw, oRaw := loadF0Fixtures(t)
	full, err := Generate(mRaw, oRaw, Options{})
	if err != nil {
		t.Fatalf("full generate: %v", err)
	}

	// Test stopping and resuming at every ordinal boundary 1..totalPlanned.
	for stopOrd := uint64(1); stopOrd <= full.TotalPlanned; stopOrd++ {
		prefix, err := Generate(mRaw, oRaw, Options{StopAtOrdinal: stopOrd})
		if err != nil {
			t.Fatalf("prefix stop=%d: %v", stopOrd, err)
		}
		if prefix.EndOrdinal != stopOrd || prefix.Checkpoint == nil {
			t.Fatalf("prefix stop=%d bad state: %+v", stopOrd, prefix)
		}
		if stopOrd == 3 || stopOrd == 4 {
			// Payroll submitted at 3, self-approval rejected at 4 -> obligation still open!
			if len(prefix.OpenObligations) != 1 || prefix.OpenObligations[0].Kind != "PENDING_APPROVAL" {
				t.Fatalf("expected 1 PENDING_APPROVAL obligation at ordinal %d, got %+v", stopOrd, prefix.OpenObligations)
			}
		}
		if stopOrd >= 5 && len(prefix.OpenObligations) != 0 {
			t.Fatalf("expected obligations cleared after approval at ordinal %d, got %+v", stopOrd, prefix.OpenObligations)
		}

		resumed, err := Resume(mRaw, oRaw, *prefix.Checkpoint, Options{})
		if err != nil {
			t.Fatalf("resume from stop=%d: %v", stopOrd, err)
		}
		if resumed.StreamDigest != full.StreamDigest {
			t.Fatalf("stop=%d streamDigest mismatch: resumed=%s full=%s", stopOrd, resumed.StreamDigest, full.StreamDigest)
		}
		if resumed.ChainDigest != full.ChainDigest {
			t.Fatalf("stop=%d chainDigest mismatch: resumed=%s full=%s", stopOrd, resumed.ChainDigest, full.ChainDigest)
		}
		if resumed.CapitalAllocationCount != 1 {
			t.Fatalf("stop=%d expected capitalAllocationCount=1, got %d", stopOrd, resumed.CapitalAllocationCount)
		}
		for _, c := range resumed.Commands {
			if c.Operation == "BOOTSTRAP_OPENING" {
				t.Fatalf("stop=%d re-emitted BOOTSTRAP_OPENING on resume", stopOrd)
			}
		}

		// Concatenate prefix + resumed commands and hash raw NDJSON bytes directly.
		combined := append(append([]Command{}, prefix.Commands...), resumed.Commands...)
		if len(combined) != len(full.Commands) {
			t.Fatalf("stop=%d combined len=%d != full len=%d", stopOrd, len(combined), len(full.Commands))
		}
		var buf bytes.Buffer
		for _, c := range combined {
			line, _ := MarshalCanonicalCommand(c)
			buf.Write(line)
			buf.WriteByte('\n')
		}
		if got := sha256Hex(buf.Bytes()); got != full.StreamDigest {
			t.Fatalf("stop=%d raw concatenated stream sha256 %s != full %s", stopOrd, got, full.StreamDigest)
		}
	}
}

func TestMultiHopCheckpointResumeAndAdversarialCheckpoints(t *testing.T) {
	mRaw, oRaw := loadF0Fixtures(t)
	full, err := Generate(mRaw, oRaw, Options{})
	if err != nil {
		t.Fatalf("full: %v", err)
	}

	// Multi-hop: 0 -> 2 -> 5 -> 7
	hop1, err := Generate(mRaw, oRaw, Options{StopAtOrdinal: 2})
	if err != nil {
		t.Fatalf("hop1: %v", err)
	}
	hop2, err := Resume(mRaw, oRaw, *hop1.Checkpoint, Options{StopAtOrdinal: 5})
	if err != nil {
		t.Fatalf("hop2: %v", err)
	}
	hop3, err := Resume(mRaw, oRaw, *hop2.Checkpoint, Options{})
	if err != nil {
		t.Fatalf("hop3: %v", err)
	}
	if hop3.StreamDigest != full.StreamDigest || hop3.ChainDigest != full.ChainDigest {
		t.Fatalf("multi-hop digest mismatch")
	}

	// Adversarial: tampered checkpoint digest.
	tampered := *hop1.Checkpoint
	tampered.Ordinal = 3
	if _, err := Resume(mRaw, oRaw, tampered, Options{}); !errors.Is(err, ErrCheckpointCorrupted) {
		t.Fatalf("expected ErrCheckpointCorrupted on tampered checkpoint, got %v", err)
	}

	// Adversarial: mismatched manifest seed.
	otherSeed := mutateManifest(t, mRaw, func(obj map[string]any) { obj["seed"] = 999 })
	if _, err := Resume(otherSeed, oRaw, *hop1.Checkpoint, Options{}); !errors.Is(err, ErrCheckpointMismatch) {
		t.Fatalf("expected ErrCheckpointMismatch on seed mismatch, got %v", err)
	}

	// Adversarial: stopAtOrdinal before checkpoint ordinal.
	if _, err := Resume(mRaw, oRaw, *hop2.Checkpoint, Options{StopAtOrdinal: 3}); !errors.Is(err, ErrInvalidOrdinal) {
		t.Fatalf("expected ErrInvalidOrdinal when stopAtOrdinal < checkpoint ordinal, got %v", err)
	}
}

func TestAdversarialImpossibleRoleCounts(t *testing.T) {
	mRaw, oRaw := loadF0Fixtures(t)
	cases := []struct {
		name   string
		mutate func(map[string]any)
	}{
		{"negative-tellers", func(o map[string]any) {
			o["actors"] = map[string]any{"preparers": 1, "signatories": 1, "employees": 1, "tellers": -1}
		}},
		{"zero-preparers", func(o map[string]any) {
			o["actors"] = map[string]any{"preparers": 0, "signatories": 1, "employees": 1, "tellers": 2}
		}},
		{"zero-signatories", func(o map[string]any) {
			o["actors"] = map[string]any{"preparers": 1, "signatories": 0, "employees": 1, "tellers": 2}
		}},
		{"zero-employees", func(o map[string]any) {
			o["actors"] = map[string]any{"preparers": 1, "signatories": 1, "employees": 0, "tellers": 2}
		}},
		{"insufficient-tellers-for-branches", func(o map[string]any) {
			o["actors"] = map[string]any{"preparers": 1, "signatories": 1, "employees": 1, "tellers": 1}
		}},
		{"zero-total-actors", func(o map[string]any) {
			o["actors"] = map[string]any{"preparers": 0, "signatories": 0, "employees": 0, "tellers": 0}
		}},
		{"empty-branches", func(o map[string]any) {
			o["branches"] = []string{}
		}},
		{"single-branch-for-two-branch-payroll", func(o map[string]any) {
			o["branches"] = []string{"A"}
		}},
		{"single-external-auditor-eg05", func(o map[string]any) {
			o["actors"] = map[string]any{"preparers": 1, "signatories": 1, "employees": 1, "tellers": 2, "externalAuditors": 1}
		}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			bad := mutateManifest(t, mRaw, tc.mutate)
			_, _, _, err := Validate(bad, oRaw, DefaultLimits())
			if !errors.Is(err, ErrInvalidRoles) {
				t.Fatalf("%s: expected ErrInvalidRoles, got %v", tc.name, err)
			}
		})
	}
}

func TestAdversarialUnbalancedOpeningAndFunding(t *testing.T) {
	mRaw, oRaw := loadF0Fixtures(t)

	// 1. Wrong openingSha256 digest.
	badDigest := mutateManifest(t, mRaw, func(o map[string]any) {
		o["openingSha256"] = "0000000000000000000000000000000000000000000000000000000000000000"
	})
	if _, _, _, err := Validate(badDigest, oRaw, DefaultLimits()); !errors.Is(err, ErrOpeningDigest) {
		t.Fatalf("expected ErrOpeningDigest, got %v", err)
	}

	// Helper to pair modified opening bytes with matching openingSha256.
	withOpening := func(openingJSON string, mutateM func(map[string]any)) ([]byte, []byte) {
		raw := []byte(openingJSON)
		m := mutateManifest(t, mRaw, func(o map[string]any) {
			o["openingSha256"] = sha256Hex(raw)
			if mutateM != nil {
				mutateM(o)
			}
		})
		return m, raw
	}

	unbalancedCases := []struct {
		name    string
		opening string
		mutateM func(map[string]any)
		wantErr error
	}{
		{"empty-opening", `[]`, nil, ErrUnbalancedOpening},
		{"missing-credit-gl", `[{"book":"CONV","currency":"EGP","branch":"B","debit":"1020","credit":"","piastres":"500000"}]`, nil, ErrUnbalancedOpening},
		{"missing-debit-gl", `[{"book":"CONV","currency":"EGP","branch":"B","debit":"","credit":"3010","piastres":"500000"}]`, nil, ErrUnbalancedOpening},
		{"same-debit-and-credit-gl", `[{"book":"CONV","currency":"EGP","branch":"B","debit":"1020","credit":"1020","piastres":"500000"}]`, nil, ErrUnbalancedOpening},
		{"unequal-debit-credit-piastres", `[{"book":"CONV","currency":"EGP","branch":"B","debit":"1020","credit":"3010","debitPiastres":"500000","creditPiastres":"400000"}]`, nil, ErrUnbalancedOpening},
		{"line-mode-unbalanced", `[{"book":"CONV","currency":"EGP","branch":"B","side":"DEBIT","account":"1020","piastres":"500000"},{"book":"CONV","currency":"EGP","branch":"B","side":"CREDIT","account":"3010","piastres":"400000"}]`, nil, ErrUnbalancedOpening},
		{"cross-book-imbalance", `[{"book":"CONV","currency":"EGP","branch":"B","side":"DEBIT","account":"1020","piastres":"500000"},{"book":"ISL","currency":"EGP","branch":"B","side":"CREDIT","account":"3010","piastres":"500000"}]`, func(o map[string]any) {
			o["books"] = []string{"CONV", "ISL"}
		}, ErrUnbalancedOpening},
		{"fractional-piastres", `[{"book":"CONV","currency":"EGP","branch":"B","debit":"1020","credit":"3010","piastres":"500000.50"}]`, nil, ErrUnbalancedOpening},
		{"zero-piastres", `[{"book":"CONV","currency":"EGP","branch":"B","debit":"1020","credit":"3010","piastres":"0"}]`, nil, ErrUnbalancedOpening},
		{"non-egp-currency", `[{"book":"CONV","currency":"USD","branch":"B","debit":"1020","credit":"3010","piastres":"500000"}]`, nil, ErrUnbalancedOpening},
		{"branch-not-in-manifest", `[{"book":"CONV","currency":"EGP","branch":"Z","debit":"1020","credit":"3010","piastres":"500000"}]`, nil, ErrUnbalancedOpening},
		{"funding-mismatch", `[{"book":"CONV","currency":"EGP","branch":"B","debit":"1020","credit":"3010","piastres":"600000"}]`, nil, ErrFundingMismatch},
		{"non-capital-opening", `[{"book":"CONV","currency":"EGP","branch":"B","debit":"1020","credit":"2010","piastres":"500000"}]`, nil, ErrFundingMismatch},
	}

	for _, tc := range unbalancedCases {
		t.Run(tc.name, func(t *testing.T) {
			m, o := withOpening(tc.opening, tc.mutateM)
			_, _, _, err := Validate(m, o, DefaultLimits())
			if !errors.Is(err, tc.wantErr) {
				t.Fatalf("%s: expected %v, got %v", tc.name, tc.wantErr, err)
			}
		})
	}
}

func TestStrictLimitsAndPolicyVersionChecks(t *testing.T) {
	mRaw, oRaw := loadF0Fixtures(t)

	limitCases := []struct {
		name   string
		mutate func(map[string]any)
	}{
		{"zero-maxCommands", func(o map[string]any) { o["maxCommands"] = 0 }},
		{"maxCommands-below-timeline", func(o map[string]any) { o["maxCommands"] = 3 }},
		{"maxCommands-above-ceiling", func(o map[string]any) { o["maxCommands"] = 2_000_000 }},
		{"zero-stopAfterDays", func(o map[string]any) { o["stopAfterDays"] = 0 }},
		{"zero-timeMultiplier", func(o map[string]any) { o["timeMultiplier"] = 0 }},
	}
	for _, tc := range limitCases {
		t.Run(tc.name, func(t *testing.T) {
			bad := mutateManifest(t, mRaw, tc.mutate)
			if _, _, _, err := Validate(bad, oRaw, DefaultLimits()); !errors.Is(err, ErrLimitExceeded) {
				t.Fatalf("%s: expected ErrLimitExceeded, got %v", tc.name, err)
			}
		})
	}

	policyCases := []struct {
		name    string
		mutate  func(map[string]any)
		wantErr error
	}{
		{"wrong-format", func(o map[string]any) { o["format"] = "bank.run.v2" }, ErrUnsupportedVersion},
		{"wrong-engine", func(o map[string]any) { o["engine"] = "2.0.0" }, ErrUnsupportedVersion},
		{"wrong-policy", func(o map[string]any) { o["policy"] = "ORG-2" }, ErrUnsupportedVersion},
		{"wrong-chart", func(o map[string]any) { o["chart"] = "USD-1" }, ErrUnsupportedVersion},
		{"unknown-scenario", func(o map[string]any) { o["scenario"] = "mystery-v1" }, ErrUnsupportedVersion},
		{"wrong-calendar", func(o map[string]any) { o["calendar"] = "UTC" }, ErrUnsupportedVersion},
		{"unknown-book", func(o map[string]any) { o["books"] = []string{"CRYPTO"} }, ErrUnsupportedVersion},
		{"unknown-mode", func(o map[string]any) { o["mode"] = "live" }, ErrInvalidManifest},
		{"invalid-leap-date", func(o map[string]any) { o["startDate"] = "2026-02-29" }, ErrInvalidManifest},
		{"unknown-field", func(o map[string]any) { o["unexpectedField"] = true }, ErrInvalidManifest},
		{"duplicate-opening", func(o map[string]any) { o["timeline"] = []string{"opening", "opening", "close"} }, ErrCapitalConflict},
		{"approve-before-submit", func(o map[string]any) { o["timeline"] = []string{"opening", "approve", "submit", "close"} }, ErrInvalidManifest},
	}
	for _, tc := range policyCases {
		t.Run(tc.name, func(t *testing.T) {
			bad := mutateManifest(t, mRaw, tc.mutate)
			if _, _, _, err := Validate(bad, oRaw, DefaultLimits()); !errors.Is(err, tc.wantErr) {
				t.Fatalf("%s: expected %v, got %v", tc.name, tc.wantErr, err)
			}
		})
	}
}

func TestEG02InstitutionalCapitalAndEG08AdverseStress(t *testing.T) {
	mRaw, oRaw := loadF0Fixtures(t)

	// EG02: institutional-capital-v1 rejects below-minimum capital (500,000 < 500,000,000,000).
	belowOpening := bytes.ReplaceAll(oRaw, []byte("1020"), []byte("1100"))
	belowMin := mutateManifest(t, mRaw, func(o map[string]any) {
		o["openingSha256"] = sha256Hex(belowOpening)
		o["scenario"] = ScenarioInstitutionalCap
		o["timeline"] = []string{"opening", "close"}
	})
	if _, _, _, err := Validate(belowMin, belowOpening, DefaultLimits()); !errors.Is(err, ErrCapitalBelowMin) {
		t.Fatalf("expected ErrCapitalBelowMin, got %v", err)
	}

	// EG02: 5 billion EGP (500,000,000,000 piastres) passes and is allocated once.
	instOpening := []byte(`[{"book":"CONV","currency":"EGP","branch":"B","debit":"1100","credit":"3010","piastres":"500000000000"}]`)
	instManifest := mutateManifest(t, mRaw, func(o map[string]any) {
		o["scenario"] = ScenarioInstitutionalCap
		o["openingSha256"] = sha256Hex(instOpening)
		o["fundingPiastres"] = "500000000000"
		o["timeline"] = []string{"opening", "close"}
	})
	instRes, err := Generate(instManifest, instOpening, Options{})
	if err != nil {
		t.Fatalf("institutional capital generate failed: %v", err)
	}
	if instRes.CapitalAssessment.BelowInstitutionalMinimum || instRes.CapitalAllocationCount != 1 {
		t.Fatalf("unexpected EG02 institutional result: %+v", instRes.CapitalAssessment)
	}

	// EG08: adverse-stress-v1 deterministic replay and checkpoint continuity.
	stressManifest := mutateManifest(t, mRaw, func(o map[string]any) {
		o["scenario"] = ScenarioAdverseStress
		o["timeline"] = []string{"opening", "deposit", "depositFlight", "creditLoss", "fundingDisruption", "supervisoryReview", "close"}
	})
	s1, err := Generate(stressManifest, oRaw, Options{})
	if err != nil {
		t.Fatalf("stress generate 1: %v", err)
	}
	s2, err := Generate(stressManifest, oRaw, Options{})
	if err != nil {
		t.Fatalf("stress generate 2: %v", err)
	}
	if s1.StreamDigest != s2.StreamDigest || s1.ChainDigest != s2.ChainDigest {
		t.Fatalf("EG08 stress run not deterministic")
	}
	sPrefix, err := Generate(stressManifest, oRaw, Options{StopAtOrdinal: 4})
	if err != nil {
		t.Fatalf("stress prefix: %v", err)
	}
	sResume, err := Resume(stressManifest, oRaw, *sPrefix.Checkpoint, Options{})
	if err != nil {
		t.Fatalf("stress resume: %v", err)
	}
	if sResume.StreamDigest != s1.StreamDigest {
		t.Fatalf("EG08 stress resume digest mismatch")
	}
}

func TestScaleWorkloadStrictLimitsAndDuplicateApprovalIdempotency(t *testing.T) {
	mRaw, oRaw := loadF0Fixtures(t)

	// Scale workload strictly bounded by maxCommands=50 across 10 branches, deterministic & resumable.
	scaleManifest := mutateManifest(t, mRaw, func(o map[string]any) {
		o["scenario"] = ScenarioScaleWorkload
		o["branches"] = []string{"A", "B", "C", "D", "E", "F", "G", "H", "I", "J"}
		o["books"] = []string{"CONV", "ISL"}
		o["actors"] = map[string]any{
			"preparers": 2, "signatories": 2, "employees": 5, "tellers": 10, "customers": 20,
		}
		o["timeline"] = []string{"opening", "close"}
		o["stopAfterDays"] = 2
		o["maxCommands"] = 50
	})
	w1, err := Generate(scaleManifest, oRaw, Options{})
	if err != nil {
		t.Fatalf("scale generate 1: %v", err)
	}
	w2, err := Generate(scaleManifest, oRaw, Options{})
	if err != nil {
		t.Fatalf("scale generate 2: %v", err)
	}
	if w1.EmittedCount != 50 || w1.StreamDigest != w2.StreamDigest || w1.CapitalAllocationCount != 1 {
		t.Fatalf("scale mismatch: count=%d cap=%d d1=%s d2=%s", w1.EmittedCount, w1.CapitalAllocationCount, w1.StreamDigest, w2.StreamDigest)
	}
	wp, err := Generate(scaleManifest, oRaw, Options{StopAtOrdinal: 23})
	if err != nil {
		t.Fatalf("scale prefix: %v", err)
	}
	wr, err := Resume(scaleManifest, oRaw, *wp.Checkpoint, Options{})
	if err != nil {
		t.Fatalf("scale resume: %v", err)
	}
	if wr.StreamDigest != w1.StreamDigest || wr.ChainDigest != w1.ChainDigest {
		t.Fatalf("scale resume digest mismatch")
	}

	// Duplicate approval reuses original approve idempotency key & effect ID and does not post twice.
	dupManifest := mutateManifest(t, mRaw, func(o map[string]any) {
		o["timeline"] = []string{"opening", "deposit", "submit", "denySelf", "approve", "duplicateApproval", "withdraw", "close"}
	})
	dupRes, err := Generate(dupManifest, oRaw, Options{})
	if err != nil {
		t.Fatalf("dup approval generate: %v", err)
	}
	approveCmd := dupRes.Commands[4]
	retryCmd := dupRes.Commands[5]
	if approveCmd.Step != "approve" || retryCmd.Step != "duplicateApproval" {
		t.Fatalf("unexpected steps: %s, %s", approveCmd.Step, retryCmd.Step)
	}
	if approveCmd.IdempotencyKey != retryCmd.IdempotencyKey || approveCmd.EffectID != retryCmd.EffectID {
		t.Fatalf("duplicate approval must reuse original idempotency key and effect ID")
	}
	if retryCmd.PostsLedger {
		t.Fatalf("duplicate approval must not post to ledger")
	}
}

func TestResumeRejectsRehashedButInconsistentCheckpoint(t *testing.T) {
	manifest, opening := loadF0Fixtures(t)
	prefix, err := Generate(manifest, opening, Options{StopAtOrdinal: 3})
	if err != nil {
		t.Fatal(err)
	}
	for _, change := range []func(*Checkpoint){
		func(c *Checkpoint) { c.CapitalPiastres = "99999" },
		func(c *Checkpoint) { c.Ordinal++ },
		func(c *Checkpoint) { c.OpenObligations = nil },
		func(c *Checkpoint) { c.BankSnapshotRef = "unrelated" },
	} {
		cp := *prefix.Checkpoint
		change(&cp)
		cp.CheckpointDigest, err = ComputeCheckpointDigest(cp)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := Resume(manifest, opening, cp, Options{}); !errors.Is(err, ErrCheckpointMismatch) {
			t.Fatalf("inconsistent checkpoint accepted or wrong error: %v", err)
		}
	}
}

func TestSortedActorCursors(t *testing.T) {
	m, o := loadF0Fixtures(t)
	for _, scenario := range []string{ScenarioScaleWorkload, ScenarioTwoBranchPayroll} {
		input := mutateManifest(t, m, func(obj map[string]any) {
			obj["scenario"] = scenario
			obj["timeline"] = []string{"opening", "missedSalary", "submit", "denySelf", "approve", "close"}
		})
		run, err := Generate(input, o, Options{})
		if err != nil {
			t.Fatal(err)
		}
		seq := map[string]uint64{}
		for _, cmd := range run.Commands {
			seq[cmd.ActorID]++
			if cmd.ActorSequence != seq[cmd.ActorID] {
				t.Fatalf("unordered cursor at %d", cmd.Ordinal)
			}
		}
		for actor, n := range seq {
			if run.Checkpoint.ActorSequences[actor] != n {
				t.Fatal("checkpoint cursor mismatch")
			}
		}
	}
}

func TestLineModeSplitCapital(t *testing.T) {
	m, _ := loadF0Fixtures(t)
	opening := []byte(`[
        {"book":"CONV","currency":"EGP","branch":"B","side":"CREDIT","account":"3010","piastres":"500000"},
        {"book":"CONV","currency":"EGP","branch":"B","side":"DEBIT","account":"1020","piastres":"200000"},
        {"book":"CONV","currency":"EGP","branch":"B","side":"DEBIT","account":"1020","piastres":"300000"}]`)
	input := mutateManifest(t, m, func(obj map[string]any) { obj["openingSha256"] = sha256Hex(opening) })
	run, err := Generate(input, opening, Options{})
	if err != nil {
		t.Fatal(err)
	}
	legs := run.Commands[0].LedgerLegs
	if len(legs) != 2 || legs[0].Piastres != "200000" || legs[1].Piastres != "300000" {
		t.Fatalf("split amounts: %v", legs)
	}
	for _, leg := range legs {
		if leg.DebitGL != "1020" || leg.DebitAccount != "branch-cash-B" || leg.CreditGL != "3010" || leg.CreditAccount != "capital-3010" {
			t.Fatalf("bad opening leg: %v", leg)
		}
	}
}
