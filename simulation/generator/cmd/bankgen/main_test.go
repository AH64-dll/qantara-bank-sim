package main

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"bank/simulation/generator"
)

func TestBankgenCLIEndToEnd(t *testing.T) {
	manifestPath := filepath.Join("..", "..", "..", "..", "contracts", "examples", "manifest.json")
	openingPath := filepath.Join("..", "..", "..", "..", "contracts", "examples", "opening.json")
	tmp := t.TempDir()

	// 1. help
	var out, errBuf bytes.Buffer
	if code := run([]string{"help"}, &out, &errBuf); code != 0 {
		t.Fatalf("help exit=%d stderr=%s", code, errBuf.String())
	}

	// 2. validate
	out.Reset()
	errBuf.Reset()
	if code := run([]string{"validate", "-manifest", manifestPath, "-opening", openingPath}, &out, &errBuf); code != 0 {
		t.Fatalf("validate exit=%d stderr=%s", code, errBuf.String())
	}
	var report generator.ValidationReport
	if err := json.Unmarshal(out.Bytes(), &report); err != nil || !report.Valid {
		t.Fatalf("unexpected validate output: %s err=%v", out.String(), err)
	}

	// 3. generate full
	fullNDJSON := filepath.Join(tmp, "full.ndjson")
	fullSummary := filepath.Join(tmp, "full-summary.json")
	out.Reset()
	errBuf.Reset()
	if code := run([]string{"generate", "-manifest", manifestPath, "-opening", openingPath, "-out", fullNDJSON, "-summary", fullSummary}, &out, &errBuf); code != 0 {
		t.Fatalf("generate exit=%d stderr=%s", code, errBuf.String())
	}

	// 4. generate prefix + checkpoint at ordinal 3, then resume
	prefixNDJSON := filepath.Join(tmp, "prefix.ndjson")
	suffixNDJSON := filepath.Join(tmp, "suffix.ndjson")
	cpPath := filepath.Join(tmp, "cp.json")
	resumeSummary := filepath.Join(tmp, "resume-summary.json")
	if code := run([]string{"generate", "-manifest", manifestPath, "-opening", openingPath, "-stop-at-ordinal", "3", "-out", prefixNDJSON, "-checkpoint-out", cpPath}, &out, &errBuf); code != 0 {
		t.Fatalf("prefix generate exit=%d stderr=%s", code, errBuf.String())
	}
	if code := run([]string{"resume", "-manifest", manifestPath, "-opening", openingPath, "-checkpoint", cpPath, "-out", suffixNDJSON, "-summary", resumeSummary}, &out, &errBuf); code != 0 {
		t.Fatalf("resume exit=%d stderr=%s", code, errBuf.String())
	}

	fullBytes, _ := os.ReadFile(fullNDJSON)
	prefixBytes, _ := os.ReadFile(prefixNDJSON)
	suffixBytes, _ := os.ReadFile(suffixNDJSON)
	if !bytes.Equal(fullBytes, append(prefixBytes, suffixBytes...)) {
		t.Fatalf("prefix + suffix NDJSON does not match full NDJSON")
	}

	var sFull, sResume generator.RunResult
	fullSumRaw, _ := os.ReadFile(fullSummary)
	resSumRaw, _ := os.ReadFile(resumeSummary)
	_ = json.Unmarshal(fullSumRaw, &sFull)
	_ = json.Unmarshal(resSumRaw, &sResume)
	if sFull.StreamDigest != sResume.StreamDigest || sFull.ChainDigest != sResume.ChainDigest {
		t.Fatalf("CLI digest mismatch: full=%s resume=%s", sFull.StreamDigest, sResume.StreamDigest)
	}

	raw, err := os.ReadFile(cpPath)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(cpPath, append(raw, []byte("{}")...), 0600); err != nil {
		t.Fatal(err)
	}
	if run([]string{"resume", "-manifest", manifestPath, "-opening", openingPath, "-checkpoint", cpPath}, &out, &errBuf) == 0 {
		t.Fatal("accepted trailing JSON in checkpoint")
	}
	if run([]string{"validate", "-manifest", manifestPath, "-opening", openingPath, "-max-commands-ceiling", "0"}, &out, &errBuf) != 2 {
		t.Fatal("invalid ceiling was ignored")
	}
	// 5. inspect-actors
	out.Reset()
	errBuf.Reset()
	if code := run([]string{"inspect-actors", "-manifest", manifestPath, "-opening", openingPath}, &out, &errBuf); code != 0 {
		t.Fatalf("inspect-actors exit=%d stderr=%s", code, errBuf.String())
	}
	var actors []generator.Actor
	if err := json.Unmarshal(out.Bytes(), &actors); err != nil || len(actors) == 0 {
		t.Fatalf("unexpected inspect-actors output: %s err=%v", out.String(), err)
	}

	// 6. generate -day-plan
	out.Reset()
	errBuf.Reset()
	if code := run([]string{"generate", "-manifest", manifestPath, "-opening", openingPath, "-day-plan"}, &out, &errBuf); code != 0 {
		t.Fatalf("day-plan exit=%d stderr=%s", code, errBuf.String())
	}
	var dayPlan generator.DayPlan
	if err := json.Unmarshal(out.Bytes(), &dayPlan); err != nil || len(dayPlan.Requests) != 7 || dayPlan.Version != "1.1.0" {
		t.Fatalf("unexpected day-plan output: %s err=%v", out.String(), err)
	}
	for _, badArgs := range [][]string{
		{"generate", "-manifest", manifestPath, "-opening", openingPath, "-day-plan", "-out", fullNDJSON},
		{"generate", "-manifest", manifestPath, "-opening", openingPath, "-day-plan", "-summary", fullSummary},
		{"generate", "-manifest", manifestPath, "-opening", openingPath, "-day-plan", "-checkpoint-out", cpPath},
		{"generate", "-manifest", manifestPath, "-opening", openingPath, "-day-plan", "-stop-at-ordinal", "3"},
	} {
		out.Reset()
		errBuf.Reset()
		if code := run(badArgs, &out, &errBuf); code != 2 {
			t.Fatalf("expected exit 2 for %v, got %d", badArgs, code)
		}
	}
}
