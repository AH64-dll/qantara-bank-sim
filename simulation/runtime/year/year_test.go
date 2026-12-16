package year

import (
	"crypto/ecdsa"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"math/big"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"testing"
	"time"

	worker "bank/simulation/runtime"
	"bank/simulation/runtime/control"
	pb "bank/simulation/worker/v1"
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"
)

func TestComputeTrialBalanceDigestDeterministicAndDetectsDiff(t *testing.T) {
	linesA := []LineRow{
		{Book: "CONV", GL: "1100", Side: "D", Amount: 5000},
		{Book: "CONV", GL: "3010", Side: "C", Amount: 5000},
		{Book: "ISL", GL: "1100", Side: "D", Amount: 3000},
		{Book: "ISL", GL: "3010", Side: "C", Amount: 3000},
	}
	linesReordered := []LineRow{
		linesA[3], linesA[1], linesA[0], linesA[2],
	}
	d1, tb1 := ComputeTrialBalanceDigest(linesA)
	d2, _ := ComputeTrialBalanceDigest(linesReordered)
	if d1 != d2 {
		t.Fatalf("expected order-invariant digest, got %s != %s", d1, d2)
	}
	if tb1["CONV"]["3010"][1] != 5000 {
		t.Fatalf("expected credit 5000, got %+v", tb1)
	}
	linesChanged := append([]LineRow{}, linesA...)
	linesChanged[0].Amount = 5001
	d3, _ := ComputeTrialBalanceDigest(linesChanged)
	if d3 == d1 {
		t.Fatal("expected modified line to change digest")
	}
}

func TestWorkerControlMtlsPauseRestartResumeAndForeignDenial(t *testing.T) {
	dir := t.TempDir()
	runID := "11111111-1111-4111-8111-111111111111"
	otherRun := "22222222-2222-4222-8222-222222222222"

	manifest, err := os.ReadFile(filepath.Join("..", "..", "..", "contracts", "examples", "manifest.json"))
	if err != nil {
		t.Fatalf("read manifest: %v", err)
	}
	opening, err := os.ReadFile(filepath.Join("..", "..", "..", "contracts", "examples", "opening.json"))
	if err != nil {
		t.Fatalf("read opening: %v", err)
	}

	caPool, srvCert, ctrlCert, foreignCert := generateTestMTLS(t, runID, otherRun)

	walPath := filepath.Join(dir, "worker.wal")

	// Start worker 1 -> Start -> Pause -> Close
	w1, err := worker.Open(walPath, manifest, opening, runID)
	if err != nil {
		t.Fatalf("open worker 1: %v", err)
	}
	srv1, err := control.NewServer(w1, srvCert, caPool)
	if err != nil {
		t.Fatalf("new control server 1: %v", err)
	}
	lis1, err := control.ListenLocal()
	if err != nil {
		t.Fatalf("listen 1: %v", err)
	}
	go srv1.Serve(lis1)

	clientCfg := &tls.Config{MinVersion: tls.VersionTLS13, RootCAs: caPool, Certificates: []tls.Certificate{ctrlCert}}
	conn1, err := grpc.NewClient(lis1.Addr().String(), grpc.WithTransportCredentials(credentials.NewTLS(clientCfg)))
	if err != nil {
		t.Fatalf("dial 1: %v", err)
	}
	cli1 := pb.NewWorkerControlClient(conn1)
	if _, err := cli1.StartRun(t.Context(), &pb.RunCommand{RunId: runID, CommandId: "cmd-start"}); err != nil {
		t.Fatalf("start run: %v", err)
	}
	pausedStatus, err := cli1.PauseRun(t.Context(), &pb.RunCommand{RunId: runID, CommandId: "cmd-pause", ExpectedRunVersion: 1})
	if err != nil {
		t.Fatalf("pause run: %v", err)
	}
	if pausedStatus.State != pb.RunStatus_PAUSED || pausedStatus.CheckpointRef == "" {
		t.Fatalf("expected PAUSED state with checkpoint, got %+v", pausedStatus)
	}
	conn1.Close()
	srv1.Stop()
	w1.Close()

	// Re-open worker from durable WAL after simulated restart
	w2, err := worker.Open(walPath, manifest, opening, runID)
	if err != nil {
		t.Fatalf("reopen worker 2: %v", err)
	}
	defer w2.Close()
	srv2, err := control.NewServer(w2, srvCert, caPool)
	if err != nil {
		t.Fatalf("new control server 2: %v", err)
	}
	defer srv2.Stop()
	lis2, err := control.ListenLocal()
	if err != nil {
		t.Fatalf("listen 2: %v", err)
	}
	go srv2.Serve(lis2)

	// Foreign controller certificate MUST be rejected
	foreignCfg := &tls.Config{MinVersion: tls.VersionTLS13, RootCAs: caPool, Certificates: []tls.Certificate{foreignCert}}
	fConn, err := grpc.NewClient(lis2.Addr().String(), grpc.WithTransportCredentials(credentials.NewTLS(foreignCfg)))
	if err != nil {
		t.Fatalf("dial foreign: %v", err)
	}
	defer fConn.Close()
	if _, err := pb.NewWorkerControlClient(fConn).ResumeRun(t.Context(), &pb.RunCommand{
		RunId: runID, CommandId: "cmd-foreign", ExpectedRunVersion: pausedStatus.Version,
	}); err == nil {
		t.Fatal("expected foreign controller cert to be rejected")
	}

	// Authorized controller resumes after restart preserving WAL checkpoint continuity
	conn2, err := grpc.NewClient(lis2.Addr().String(), grpc.WithTransportCredentials(credentials.NewTLS(clientCfg)))
	if err != nil {
		t.Fatalf("dial 2: %v", err)
	}
	defer conn2.Close()
	resumed, err := pb.NewWorkerControlClient(conn2).ResumeRun(t.Context(), &pb.RunCommand{
		RunId: runID, CommandId: "cmd-resume", ExpectedRunVersion: pausedStatus.Version,
	})
	if err != nil {
		t.Fatalf("resume run: %v", err)
	}
	if resumed.State != pb.RunStatus_RUNNING || resumed.CheckpointRef == "" {
		t.Fatalf("expected RUNNING after resume, got %+v", resumed)
	}

	var roundTrip RunReport
	raw, _ := json.Marshal(RunReport{Mode: ModeBaselineResumed, PauseCheckpointRef: resumed.CheckpointRef})
	if err := json.Unmarshal(raw, &roundTrip); err != nil || roundTrip.PauseCheckpointRef != resumed.CheckpointRef {
		t.Fatalf("roundtrip check failed: %v", err)
	}
}

func generateTestMTLS(t *testing.T, runID, otherRun string) (*x509.CertPool, tls.Certificate, tls.Certificate, tls.Certificate) {
	t.Helper()
	caPub, caPriv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caTmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "test-sim-ca"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageCRLSign,
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, caTmpl, caTmpl, caPub, caPriv)
	if err != nil {
		t.Fatal(err)
	}
	caCert, _ := x509.ParseCertificate(caDER)
	pool := x509.NewCertPool()
	pool.AddCert(caCert)

	signLeaf := func(serial int64, cn string, isServer bool, spiffeRun string) tls.Certificate {
		pub, priv, err := ed25519.GenerateKey(rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		tmpl := &x509.Certificate{
			SerialNumber: big.NewInt(serial),
			Subject:      pkix.Name{CommonName: cn},
			NotBefore:    time.Now().Add(-time.Hour),
			NotAfter:     time.Now().Add(time.Hour),
		}
		if isServer {
			tmpl.ExtKeyUsage = []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}
			tmpl.IPAddresses = []net.IP{net.ParseIP("127.0.0.1")}
		} else {
			tmpl.ExtKeyUsage = []x509.ExtKeyUsage{x509.ExtKeyUsageClientAuth}
			u, _ := url.Parse("spiffe://bank.sim/controller/" + spiffeRun)
			tmpl.URIs = []*url.URL{u}
		}
		der, err := x509.CreateCertificate(rand.Reader, tmpl, caCert, pub, caPriv)
		if err != nil {
			t.Fatal(err)
		}
		privBytes, _ := x509.MarshalPKCS8PrivateKey(priv)
		certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
		keyPEM := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: privBytes})
		pair, err := tls.X509KeyPair(certPEM, keyPEM)
		if err != nil {
			t.Fatal(err)
		}
		_ = ecdsa.PublicKey{}
		return pair
	}
	return pool, signLeaf(2, "worker", true, ""), signLeaf(3, "controller", false, runID), signLeaf(4, "foreign", false, otherRun)
}
