package loadgen

import (
	"testing"
	"time"
)

func TestComputeLatencyStatsNearestRank(t *testing.T) {
	samples := []float64{10, 20, 30, 40, 50, 60, 70, 80, 90, 100}
	st := ComputeLatencyStats(samples)
	if st.Count != 10 || st.P50Ms != 50 || st.P95Ms != 100 || st.P99Ms != 100 || st.MaxMs != 100 {
		t.Fatalf("unexpected stats: %+v", st)
	}
}

func TestScaleCommandMixExactRatio(t *testing.T) {
	counts := map[string]int{}
	for i := 0; i < 200; i++ {
		counts[SelectCommandKind(i)]++
	}
	if counts["transfer"] != 80 || counts["card_auth"] != 40 || counts["card_capture"] != 30 ||
		counts["card_release"] != 10 || counts["cash_op"] != 20 || counts["external_peer"] != 20 {
		t.Fatalf("command mix deviated from 40/20/15/5/10/10: %+v", counts)
	}
}

func TestSsePairCorrelationUsesSlowerSession(t *testing.T) {
	custs := []CustomerInfo{
		{Index: 0, Username: "u0", AccountID: "a0"},
		{Index: 1, Username: "u1", AccountID: "a1"},
	}
	st := NewSseTracker("http://127.0.0.1:1", NewTokenProvider("http://127.0.0.1:1/realms/bank-sim"), custs, 1)
	t0 := time.Now().Add(-500 * time.Millisecond)
	st.RegisterTransfer("inst-1", 0, 1, "ar", t0)
	st.RecordArrival("inst-1", 0, t0.Add(120*time.Millisecond))
	st.RecordArrival("inst-1", 1, t0.Add(340*time.Millisecond))

	sum := st.Summarize()
	if sum.CompletedPairs != 1 || sum.MissingDeliveries != 0 || sum.ArCompleted != 1 || sum.Within2sCount != 1 {
		t.Fatalf("unexpected SSE summary: %+v", sum)
	}
	if sum.ArStats.MaxMs < 339 || sum.ArStats.MaxMs > 341 {
		t.Fatalf("expected slower session ~340ms, got %.2fms", sum.ArStats.MaxMs)
	}
}
