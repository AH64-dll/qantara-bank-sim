// Command tlsgateway provides a loopback/private HTTPS TLS 1.3 edge proxy with
// hybrid post-quantum key exchange (X25519MLKEM768) and Ed25519 identity certificates
// (zero RSA keys anywhere in handshake or authentication).
package main

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

type Config struct {
	ListenAddr  string
	UpstreamURL string
	CertDir     string
	PortFile    string
}

type Gateway struct {
	server   *http.Server
	listener net.Listener
	caCert   *x509.Certificate
	caPEM    []byte
	addr     string
}

func assertSimulatedEnvironment(listenAddr string) error {
	pay := os.Getenv("PAYMENT_ADAPTER")
	if pay == "" {
		pay = "simulated"
	}
	msg := os.Getenv("MESSAGE_ADAPTER")
	if msg == "" {
		msg = "simulated"
	}
	if pay != "simulated" || msg != "simulated" || os.Getenv("PAYMENT_URL") != "" || os.Getenv("MESSAGE_URL") != "" {
		return errors.New("EG01: tlsgateway permits simulated adapters only")
	}
	host, _, err := net.SplitHostPort(listenAddr)
	if err != nil {
		return fmt.Errorf("invalid listen address %q: %w", listenAddr, err)
	}
	containerMode := strings.EqualFold(os.Getenv("BANK_CONTAINER_MODE"), "true")
	if host != "127.0.0.1" && host != "localhost" && host != "::1" && !containerMode {
		return fmt.Errorf("EG01: non-loopback listen %q requires BANK_CONTAINER_MODE=true", listenAddr)
	}
	return nil
}

func randomSerial() (*big.Int, error) {
	max := new(big.Int).Lsh(big.NewInt(1), 127)
	return rand.Int(rand.Reader, max)
}

func writePrivatePEMAtomic(path string, blockType string, der []byte) error {
	data := pem.EncodeToMemory(&pem.Block{Type: blockType, Bytes: der})
	dir := filepath.Dir(path)
	f, err := os.CreateTemp(dir, filepath.Base(path)+".tmp-*")
	if err != nil {
		return err
	}
	tmpPath := f.Name()
	cleanupTmp := true
	defer func() {
		if cleanupTmp {
			_ = os.Remove(tmpPath)
		}
	}()
	if err := f.Chmod(0o600); err != nil {
		_ = f.Close()
		return err
	}
	if _, err := f.Write(data); err != nil {
		_ = f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		_ = f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmpPath, path); err != nil {
		return err
	}
	cleanupTmp = false
	return nil
}

func writePublicPEM(path string, blockType string, der []byte) error {
	data := pem.EncodeToMemory(&pem.Block{Type: blockType, Bytes: der})
	return os.WriteFile(path, data, 0o644)
}

func ensureEd25519Certificates(certDir string) (tls.Certificate, *x509.Certificate, []byte, error) {
	if err := os.MkdirAll(certDir, 0o700); err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	caCrtPath := filepath.Join(certDir, "ca.crt")
	caKeyPath := filepath.Join(certDir, "ca.key")
	srvCrtPath := filepath.Join(certDir, "server.crt")
	srvKeyPath := filepath.Join(certDir, "server.key")

	if _, err := os.Stat(srvCrtPath); err == nil {
		if _, err2 := os.Stat(srvKeyPath); err2 == nil {
			if caBytes, err3 := os.ReadFile(caCrtPath); err3 == nil {
				leaf, loadErr := tls.LoadX509KeyPair(srvCrtPath, srvKeyPath)
				block, _ := pem.Decode(caBytes)
				if loadErr == nil && block != nil {
					if caParsed, parseErr := x509.ParseCertificate(block.Bytes); parseErr == nil {
						if leaf.Leaf == nil && len(leaf.Certificate) > 0 {
							leaf.Leaf, _ = x509.ParseCertificate(leaf.Certificate[0])
						}
						if leaf.Leaf != nil && leaf.Leaf.PublicKeyAlgorithm == x509.Ed25519 && time.Now().Add(24*time.Hour).Before(leaf.Leaf.NotAfter) {
							return leaf, caParsed, caBytes, nil
						}
					}
				}
			}
		}
	}

	now := time.Now().UTC().Add(-5 * time.Minute)
	caSerial, err := randomSerial()
	if err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	caPub, caPriv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	caTmpl := &x509.Certificate{
		SerialNumber: caSerial,
		Subject: pkix.Name{
			CommonName:   "Qantara Simulation PQC CA (Ed25519)",
			Organization: []string{"Qantara Ledger Lab ORG-1"},
		},
		NotBefore:             now,
		NotAfter:              now.Add(365 * 24 * time.Hour),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageCRLSign,
		BasicConstraintsValid: true,
		IsCA:                  true,
		MaxPathLenZero:        true,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, caTmpl, caTmpl, caPub, caPriv)
	if err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	caParsed, err := x509.ParseCertificate(caDER)
	if err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	caPrivPKCS8, err := x509.MarshalPKCS8PrivateKey(caPriv)
	if err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	if err := writePrivatePEMAtomic(caKeyPath, "PRIVATE KEY", caPrivPKCS8); err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	if err := writePublicPEM(caCrtPath, "CERTIFICATE", caDER); err != nil {
		return tls.Certificate{}, nil, nil, err
	}

	srvSerial, err := randomSerial()
	if err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	srvPub, srvPriv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	dnsNames := []string{"localhost"}
	ipAddrs := []net.IP{net.ParseIP("127.0.0.1"), net.ParseIP("::1")}
	if extra := strings.TrimSpace(os.Getenv("BANK_TLS_EXTRA_SANS")); extra != "" {
		for _, item := range strings.Split(extra, ",") {
			san := strings.TrimSpace(item)
			if san == "" {
				continue
			}
			if ip := net.ParseIP(san); ip != nil {
				ipAddrs = append(ipAddrs, ip)
			} else {
				dnsNames = append(dnsNames, san)
			}
		}
	}
	srvTmpl := &x509.Certificate{
		SerialNumber: srvSerial,
		Subject: pkix.Name{
			CommonName:   "localhost",
			Organization: []string{"Qantara Ledger Lab ORG-1"},
		},
		DNSNames:    dnsNames,
		IPAddresses: ipAddrs,
		NotBefore:   now,
		NotAfter:    now.Add(30 * 24 * time.Hour),
		KeyUsage:    x509.KeyUsageDigitalSignature,
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	srvDER, err := x509.CreateCertificate(rand.Reader, srvTmpl, caParsed, srvPub, caPriv)
	if err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	srvPrivPKCS8, err := x509.MarshalPKCS8PrivateKey(srvPriv)
	if err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	if err := writePrivatePEMAtomic(srvKeyPath, "PRIVATE KEY", srvPrivPKCS8); err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	if err := writePublicPEM(srvCrtPath, "CERTIFICATE", srvDER); err != nil {
		return tls.Certificate{}, nil, nil, err
	}

	leafParsed, err := x509.ParseCertificate(srvDER)
	if err != nil {
		return tls.Certificate{}, nil, nil, err
	}
	leaf := tls.Certificate{
		Certificate: [][]byte{srvDER, caDER},
		PrivateKey:  srvPriv,
		Leaf:        leafParsed,
	}
	caPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})
	return leaf, caParsed, caPEM, nil
}

func setSecurityHeaders(h http.Header) {
	h.Set("Strict-Transport-Security", "max-age=31536000; includeSubDomains")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("X-Frame-Options", "DENY")
	h.Set("Referrer-Policy", "no-referrer")
	h.Set("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=()")
}

func validateTlsPolicyEnv() error {
	if minVer := strings.TrimSpace(os.Getenv("BANK_TLS_MIN_VERSION")); minVer != "" && minVer != "TLSv1.3" {
		return fmt.Errorf("unsupported BANK_TLS_MIN_VERSION %q (requires TLSv1.3)", minVer)
	}
	if certAlg := strings.TrimSpace(os.Getenv("BANK_TLS_CERT_ALG")); certAlg != "" && certAlg != "Ed25519" {
		return fmt.Errorf("unsupported BANK_TLS_CERT_ALG %q (requires Ed25519)", certAlg)
	}
	if groupsRaw := strings.TrimSpace(os.Getenv("BANK_TLS_KEM_GROUPS")); groupsRaw != "" {
		hasPqc := false
		for _, item := range strings.Split(groupsRaw, ",") {
			g := strings.TrimSpace(item)
			switch g {
			case "":
			case "X25519MLKEM768":
				hasPqc = true
			case "X25519":
			default:
				return fmt.Errorf("unsupported BANK_TLS_KEM_GROUPS entry %q", g)
			}
		}
		if !hasPqc {
			return errors.New("BANK_TLS_KEM_GROUPS must include X25519MLKEM768")
		}
	}
	return nil
}

func StartGateway(cfg Config) (*Gateway, error) {
	if err := assertSimulatedEnvironment(cfg.ListenAddr); err != nil {
		return nil, err
	}
	if err := validateTlsPolicyEnv(); err != nil {
		return nil, err
	}
	upstream, err := url.Parse(cfg.UpstreamURL)
	if err != nil || (upstream.Scheme != "http" && upstream.Scheme != "https") || upstream.Host == "" {
		return nil, fmt.Errorf("invalid upstream URL %q", cfg.UpstreamURL)
	}
	leafCert, caCert, caPEM, err := ensureEd25519Certificates(cfg.CertDir)
	if err != nil {
		return nil, fmt.Errorf("failed provisioning Ed25519 certificates: %w", err)
	}

	proxy := httputil.NewSingleHostReverseProxy(upstream)
	proxy.FlushInterval = -1 // Unbuffered live SSE delivery
	origDirector := proxy.Director
	proxy.Director = func(req *http.Request) {
		inHost := req.Host
		origDirector(req)
		if inHost != "" {
			req.Host = inHost
			req.Header.Set("X-Forwarded-Host", inHost)
		}
		req.Header.Set("X-Forwarded-Proto", "https")
		req.Header.Del("X-Forwarded-For")
	}
	proxy.ModifyResponse = func(resp *http.Response) error {
		setSecurityHeaders(resp.Header)
		return nil
	}
	proxy.ErrorHandler = func(w http.ResponseWriter, r *http.Request, proxyErr error) {
		setSecurityHeaders(w.Header())
		var maxErr *http.MaxBytesError
		if errors.As(proxyErr, &maxErr) {
			w.Header().Set("Content-Type", "application/json; charset=utf-8")
			w.Header().Set("Cache-Control", "no-store")
			w.WriteHeader(http.StatusRequestEntityTooLarge)
			_, _ = io.WriteString(w, `{"code":"PAYLOAD_TOO_LARGE","retryable":false}`)
			return
		}
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(http.StatusBadGateway)
		_, _ = io.WriteString(w, `{"code":"UPSTREAM_UNAVAILABLE","retryable":true}`)
	}

	tlsCfg := &tls.Config{
		MinVersion: tls.VersionTLS13,
		MaxVersion: tls.VersionTLS13,
		CurvePreferences: []tls.CurveID{
			tls.X25519MLKEM768,
			tls.X25519,
		},
		Certificates: []tls.Certificate{leafCert},
	}

	tcpLn, err := net.Listen("tcp", cfg.ListenAddr)
	if err != nil {
		return nil, err
	}
	tlsLn := tls.NewListener(tcpLn, tlsCfg)

	// Cap request body at 4 MiB and enforce bounded request read timeout while leaving WriteTimeout unset for SSE.
	limitedProxy := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.ContentLength > 4<<20 {
			setSecurityHeaders(w.Header())
			w.Header().Set("Content-Type", "application/json; charset=utf-8")
			w.Header().Set("Cache-Control", "no-store")
			w.WriteHeader(http.StatusRequestEntityTooLarge)
			_, _ = io.WriteString(w, `{"code":"PAYLOAD_TOO_LARGE","retryable":false}`)
			return
		}
		if r.Body != nil {
			r.Body = http.MaxBytesReader(w, r.Body, 4<<20)
		}
		proxy.ServeHTTP(w, r)
	})

	srv := &http.Server{
		Handler:           limitedProxy,
		ReadTimeout:       30 * time.Second,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
		ErrorLog:          log.New(io.Discard, "", 0),
	}

	gw := &Gateway{
		server:   srv,
		listener: tlsLn,
		caCert:   caCert,
		caPEM:    caPEM,
		addr:     tcpLn.Addr().String(),
	}

	if cfg.PortFile != "" {
		_, port, _ := net.SplitHostPort(gw.addr)
		if err := os.WriteFile(cfg.PortFile, []byte(port+"\n"), 0o600); err != nil {
			_ = tlsLn.Close()
			return nil, err
		}
	}

	go func() {
		if err := srv.Serve(tlsLn); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Printf("tlsgateway serve error: %v", err)
		}
	}()
	return gw, nil
}

func (g *Gateway) Addr() string             { return g.addr }
func (g *Gateway) URL() string              { return "https://" + g.addr }
func (g *Gateway) CACert() *x509.Certificate { return g.caCert }
func (g *Gateway) CAPEM() []byte            { return g.caPEM }

func (g *Gateway) Close(ctx context.Context) error {
	return g.server.Shutdown(ctx)
}

func main() {
	listenDef := os.Getenv("BANK_TLS_LISTEN")
	if listenDef == "" {
		listenDef = "127.0.0.1:0"
	}
	upstreamDef := os.Getenv("BANK_UPSTREAM_URL")
	certDirDef := os.Getenv("BANK_TLS_CERT_DIR")
	if certDirDef == "" {
		certDirDef = ".local/tlsgateway"
	}
	portFileDef := os.Getenv("BANK_TLS_PORT_FILE")

	listenAddr := flag.String("listen", listenDef, "HTTPS listen address")
	upstreamURL := flag.String("upstream", upstreamDef, "Upstream HTTP bank URL")
	certDir := flag.String("cert-dir", certDirDef, "Directory for Ed25519 CA and server certs")
	portFile := flag.String("port-file", portFileDef, "Optional file to write bound port")
	flag.Parse()

	if *upstreamURL == "" {
		log.Fatal("--upstream or BANK_UPSTREAM_URL is required")
	}

	gw, err := StartGateway(Config{
		ListenAddr:  *listenAddr,
		UpstreamURL: *upstreamURL,
		CertDir:     *certDir,
		PortFile:    *portFile,
	})
	if err != nil {
		log.Fatalf("tlsgateway startup failed: %v", err)
	}
	fmt.Printf("QANTARA_TLS_GATEWAY_READY url=%s minTls=1.3 pqcGroup=X25519MLKEM768 sigAlg=Ed25519 zeroRsa=true\n", gw.URL())
	_ = os.Stdout.Sync()

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	<-sigCh
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = gw.Close(ctx)
}
