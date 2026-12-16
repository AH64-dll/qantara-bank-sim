package faultproxy

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
)

func TestPostCommitDropAndIdempotentRetry(t *testing.T) {
	var upstreamCommits atomic.Int64
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upstreamCommits.Add(1)
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusCreated)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"instructionId": "inst-123",
			"idemKey":       r.Header.Get("Idempotency-Key"),
		})
	}))
	defer upstream.Close()

	fp, err := Start(upstream.URL, "/v1/transfers", 1)
	if err != nil {
		t.Fatalf("proxy start: %v", err)
	}
	defer fp.Close()

	// 1. First request commits on upstream, then faultproxy severs connection before returning HTTP response.
	req1, _ := http.NewRequest(http.MethodPost, fp.URL+"/v1/transfers", bytes.NewReader([]byte(`{"x":1}`)))
	req1.Header.Set("Idempotency-Key", "idem-abc-1")
	resp1, err1 := (&http.Client{}).Do(req1)
	if err1 == nil {
		_ = resp1.Body.Close()
		t.Fatalf("expected EOF/connection drop on first call, got status=%d", resp1.StatusCode)
	}
	if upstreamCommits.Load() != 1 || fp.InjectedDrops.Load() != 1 {
		t.Fatalf("expected 1 upstream commit and 1 injected drop, got commits=%d drops=%d",
			upstreamCommits.Load(), fp.InjectedDrops.Load())
	}

	// 2. Retry succeeds cleanly with same Idempotency-Key.
	req2, _ := http.NewRequest(http.MethodPost, fp.URL+"/v1/transfers", bytes.NewReader([]byte(`{"x":1}`)))
	req2.Header.Set("Idempotency-Key", "idem-abc-1")
	resp2, err2 := (&http.Client{}).Do(req2)
	if err2 != nil {
		t.Fatalf("retry failed: %v", err2)
	}
	defer resp2.Body.Close()
	body, _ := io.ReadAll(resp2.Body)
	if resp2.StatusCode != http.StatusCreated || !bytes.Contains(body, []byte(`"idem-abc-1"`)) {
		t.Fatalf("unexpected retry response status=%d body=%s", resp2.StatusCode, string(body))
	}
}
