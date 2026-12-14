package peerstore

import (
	"errors"
	"os"
	"testing"
)

func TestRecordAndExportDeterministicStatement(t *testing.T) {
	dir := t.TempDir()
	store, err := Open(dir)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}

	line1 := JournalLine{
		RunID:          "run-001",
		PeerCode:       "PEER-EG-01",
		Adapter:        "SIM-IPN",
		SettlementRef:  "STMT-2026-05-03",
		LineNo:         1,
		ExternalRef:    "EXT-OUT-001",
		PeerRef:        "PR-OUT-001",
		Book:           "CONV",
		Currency:       "EGP",
		AmountPiastres: 50000,
		Direction:      "OUTGOING",
		CutoffDate:     "2026-05-03",
		SettlementDate: "2026-05-03",
	}
	saved1, err := store.RecordLine(line1)
	if err != nil {
		t.Fatalf("RecordLine 1: %v", err)
	}
	// Idempotent replay succeeds with identical digest.
	replay1, err := store.RecordLine(line1)
	if err != nil {
		t.Fatalf("RecordLine replay: %v", err)
	}
	if replay1.PayloadDigest != saved1.PayloadDigest {
		t.Fatalf("replay digest mismatch: %s != %s", replay1.PayloadDigest, saved1.PayloadDigest)
	}

	// Conflicting duplicate line key is rejected.
	conflict := line1
	conflict.AmountPiastres = 99900
	if _, err := store.RecordLine(conflict); !errors.Is(err, ErrDuplicateLine) {
		t.Fatalf("expected ErrDuplicateLine, got %v", err)
	}

	// Non-simulated adapter is rejected (EG01).
	unsafe := line1
	unsafe.LineNo = 2
	unsafe.Adapter = "LIVE-SWIFT"
	if _, err := store.RecordLine(unsafe); !errors.Is(err, ErrUnsafeAdapter) {
		t.Fatalf("expected ErrUnsafeAdapter, got %v", err)
	}

	// Second incoming settled line.
	line2 := JournalLine{
		RunID:          "run-001",
		PeerCode:       "PEER-EG-01",
		Adapter:        "SIM-IPN",
		SettlementRef:  "STMT-2026-05-03",
		LineNo:         2,
		ExternalRef:    "EXT-IN-001",
		PeerRef:        "PR-IN-001",
		Book:           "CONV",
		Currency:       "EGP",
		AmountPiastres: 30000,
		Direction:      "INCOMING",
		CutoffDate:     "2026-05-03",
		SettlementDate: "2026-05-03",
	}
	if _, err := store.RecordLine(line2); err != nil {
		t.Fatalf("RecordLine 2: %v", err)
	}

	// Isolated run-002 line must never bleed into run-001 statement.
	otherRun := line2
	otherRun.RunID = "run-002"
	otherRun.AmountPiastres = 777700
	if _, err := store.RecordLine(otherRun); err != nil {
		t.Fatalf("RecordLine run-002: %v", err)
	}

	stmtA, pathA, err := store.ExportStatement("run-001", "SIM-IPN", "PEER-EG-01", "STMT-2026-05-03", "CONV", "2026-05-03")
	if err != nil {
		t.Fatalf("ExportStatement A: %v", err)
	}
	stmtB, _, err := store.ExportStatement("run-001", "SIM-IPN", "PEER-EG-01", "STMT-2026-05-03", "CONV", "2026-05-03")
	if err != nil {
		t.Fatalf("ExportStatement B: %v", err)
	}
	if stmtA.StatementDigest != stmtB.StatementDigest {
		t.Fatalf("non-deterministic statement digest: %s vs %s", stmtA.StatementDigest, stmtB.StatementDigest)
	}
	if len(stmtA.Lines) != 2 || stmtA.OutgoingTotal != 50000 || stmtA.IncomingTotal != 30000 || stmtA.NetSettlementDelta != -20000 {
		t.Fatalf("unexpected statement totals: %+v", stmtA)
	}

	// Verify content-addressed artifact and detect tampering.
	if _, err := store.VerifyArtifact(stmtA.StatementDigest); err != nil {
		t.Fatalf("VerifyArtifact valid: %v", err)
	}
	if err := os.WriteFile(pathA, []byte(`{"tampered":true}`), 0o600); err != nil {
		t.Fatalf("tamper write: %v", err)
	}
	if _, err := store.VerifyArtifact(stmtA.StatementDigest); !errors.Is(err, ErrArtifactTamper) {
		t.Fatalf("expected ErrArtifactTamper after tamper, got %v", err)
	}
}
