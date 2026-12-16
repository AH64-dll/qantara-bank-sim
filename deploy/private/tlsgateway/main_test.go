package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"
)

func TestHybridPQCTLS13Ed25519ZeroRSA(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/upload" {
			if _, err := io.ReadAll(r.Body); err != nil {
				http.Error(w, "request body too large", http.StatusRequestEntityTooLarge)
				return
			}
			w.WriteHeader(http.StatusOK)
			return
		}
		if r.URL.Path == "/events" {
			w.Header().Set("Content-Type", "text/event-stream")
			w.WriteHeader(http.StatusOK)
			_, _ = io.WriteString(w, "id: 1\nevent: ping\ndata: {\"ok\":true}\n\n")
			if fl, ok := w.(http.Flusher); ok {
				fl.Flush()
			}
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, `{"forwardedProto":"`+r.Header.Get("X-Forwarded-Proto")+`","xff":"`+r.Header.Get("X-Forwarded-For")+`"}`)
	}))
	defer upstream.Close()

	t.Setenv("BANK_TLS_EXTRA_SANS", "qantara-bank-server.qantara-bank-sim.svc,10.20.30.40")
	certDir := t.TempDir()
	gw, err := StartGateway(Config{
		ListenAddr:  "127.0.0.1:0",
		UpstreamURL: upstream.URL,
		CertDir:     certDir,
	})
	if err != nil {
		t.Fatalf("StartGateway failed: %v", err)
	}
	defer func() {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = gw.Close(ctx)
	}()

	// Verify 0600 permissions on private keys.
	for _, k := range []string{"ca.key", "server.key"} {
		st, err := os.Stat(certDir + "/" + k)
		if err != nil {
			t.Fatalf("missing key %s: %v", k, err)
		}
		if st.Mode().Perm() != 0o600 {
			t.Fatalf("expected 0600 permissions on %s, got %o", k, st.Mode().Perm())
		}
	}

	pool := x509.NewCertPool()
	pool.AddCert(gw.CACert())

	// 1. Verify TLS 1.3 + X25519MLKEM768 hybrid PQ key exchange + PureEd25519 cert chain (zero RSA).
	pqcClient := &http.Client{
		Transport: &http.Transport{
			TLSClientConfig: &tls.Config{
				RootCAs:          pool,
				MinVersion:       tls.VersionTLS13,
				CurvePreferences: []tls.CurveID{tls.X25519MLKEM768},
			},
		},
	}
	if gw.server.ReadTimeout != 30*time.Second || gw.server.MaxHeaderBytes != 64<<10 {
		t.Fatalf("unexpected gateway timeout/header bounds: ReadTimeout=%v MaxHeaderBytes=%d", gw.server.ReadTimeout, gw.server.MaxHeaderBytes)
	}

	probeReq, _ := http.NewRequest(http.MethodGet, gw.URL()+"/probe", nil)
	probeReq.Header.Set("X-Forwarded-For", "203.0.113.99")
	resp, err := pqcClient.Do(probeReq)
	if err != nil {
		t.Fatalf("HTTPS request failed: %v", err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()

	if resp.TLS == nil {
		t.Fatal("missing TLS ConnectionState")
	}
	if resp.TLS.Version != tls.VersionTLS13 {
		t.Fatalf("expected TLS 1.3, got %x", resp.TLS.Version)
	}
	if resp.TLS.CurveID != tls.X25519MLKEM768 {
		t.Fatalf("expected negotiated X25519MLKEM768 (4588), got %v (%d)", resp.TLS.CurveID, resp.TLS.CurveID)
	}
	for i, c := range resp.TLS.PeerCertificates {
		if c.PublicKeyAlgorithm != x509.Ed25519 {
			t.Fatalf("cert %d uses %v instead of Ed25519", i, c.PublicKeyAlgorithm)
		}
	}
	if err := resp.TLS.PeerCertificates[0].VerifyHostname("qantara-bank-server.qantara-bank-sim.svc"); err != nil {
		t.Fatalf("expected BANK_TLS_EXTRA_SANS DNS SAN verified: %v", err)
	}
	if err := resp.TLS.PeerCertificates[0].VerifyHostname("10.20.30.40"); err != nil {
		t.Fatalf("expected BANK_TLS_EXTRA_SANS IP SAN verified: %v", err)
	}
	if !strings.Contains(string(body), `"forwardedProto":"https"`) {
		t.Fatalf("expected X-Forwarded-Proto=https, got %s", string(body))
	}
	if !strings.Contains(string(body), `"xff":"127.0.0.1"`) {
		t.Fatalf("expected X-Forwarded-For overwritten to 127.0.0.1, got %s", string(body))
	}
	if resp.Header.Get("Strict-Transport-Security") == "" ||
		resp.Header.Get("X-Frame-Options") != "DENY" ||
		resp.Header.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("missing security headers: %v", resp.Header)
	}

	// 2. Verify SSE streaming works over HTTPS without buffering.
	sseResp, err := pqcClient.Get(gw.URL() + "/events")
	if err != nil {
		t.Fatalf("HTTPS SSE failed: %v", err)
	}
	sseBody, _ := io.ReadAll(sseResp.Body)
	sseResp.Body.Close()
	if !strings.Contains(string(sseBody), "event: ping") {
		t.Fatalf("unexpected SSE body: %s", string(sseBody))
	}

	// 3. Verify TLS 1.2 client is strictly rejected.
	legacyClient := &http.Client{
		Transport: &http.Transport{
			TLSClientConfig: &tls.Config{
				RootCAs:    pool,
				MinVersion: tls.VersionTLS12,
				MaxVersion: tls.VersionTLS12,
			},
		},
	}
	if r2, err := legacyClient.Get(gw.URL() + "/probe"); err == nil {
		r2.Body.Close()
		t.Fatal("expected TLS 1.2 client handshake to be rejected")
	}

	// 4. Verify request body >4 MiB is rejected with 413 + security headers.
	bigResp, err := pqcClient.Post(gw.URL()+"/upload", "application/octet-stream", bytes.NewReader(make([]byte, 5<<20)))
	if err != nil {
		t.Fatalf("large upload probe failed: %v", err)
	}
	bigResp.Body.Close()
	if bigResp.StatusCode != http.StatusRequestEntityTooLarge {
		t.Fatalf("expected 413 Request Entity Too Large for 5 MiB body, got %d", bigResp.StatusCode)
	}
	if bigResp.Header.Get("Strict-Transport-Security") == "" ||
		bigResp.Header.Get("X-Frame-Options") != "DENY" ||
		bigResp.Header.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("missing security headers on 413 response: %v", bigResp.Header)
	}

	// 4b. Verify ErrorHandler 502 response preserves security headers.
	upstream.Close()
	badGwResp, err := pqcClient.Get(gw.URL() + "/probe")
	if err != nil {
		t.Fatalf("502 probe failed: %v", err)
	}
	badGwResp.Body.Close()
	if badGwResp.StatusCode != http.StatusBadGateway {
		t.Fatalf("expected 502 Bad Gateway after upstream close, got %d", badGwResp.StatusCode)
	}
	if badGwResp.Header.Get("Strict-Transport-Security") == "" ||
		badGwResp.Header.Get("X-Frame-Options") != "DENY" ||
		badGwResp.Header.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("missing security headers on 502 response: %v", badGwResp.Header)
	}

	// 4c. Verify TLS policy env vars fail closed on weaker/RSA values.
	t.Setenv("BANK_TLS_MIN_VERSION", "TLSv1.2")
	if err := validateTlsPolicyEnv(); err == nil {
		t.Fatal("expected validateTlsPolicyEnv to reject TLSv1.2")
	}
	t.Setenv("BANK_TLS_MIN_VERSION", "TLSv1.3")
	t.Setenv("BANK_TLS_CERT_ALG", "RSA")
	if err := validateTlsPolicyEnv(); err == nil {
		t.Fatal("expected validateTlsPolicyEnv to reject RSA")
	}

	// 5. Verify writePrivatePEMAtomic enforces 0600 even when overwriting an existing 0644 file.
	looseFile := certDir + "/loose.key"
	if err := os.WriteFile(looseFile, []byte("old"), 0o644); err != nil {
		t.Fatalf("setup loose file failed: %v", err)
	}
	if err := writePrivatePEMAtomic(looseFile, "PRIVATE KEY", []byte("secret-bytes")); err != nil {
		t.Fatalf("writePrivatePEMAtomic failed: %v", err)
	}
	st, err := os.Stat(looseFile)
	if err != nil {
		t.Fatalf("stat loose file failed: %v", err)
	}
	if st.Mode().Perm() != 0o600 {
		t.Fatalf("expected atomic overwrite to enforce 0600 permissions, got %o", st.Mode().Perm())
	}
}
