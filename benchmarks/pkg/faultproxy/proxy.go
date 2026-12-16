package faultproxy

import (
	"bytes"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strings"
	"sync/atomic"
)

// FaultProxy forwards HTTP traffic to an authoritative bank server and deterministically injects
// post-commit lost TCP responses (abruptly closing the client socket AFTER the upstream commits 2xx)
// to test idempotent client retries under ambiguous commit timeouts.
type FaultProxy struct {
	server           *http.Server
	listener         net.Listener
	Addr             string
	URL              string
	dropPathContains string
	dropRemaining    atomic.Int64
	InjectedDrops    atomic.Int64
	ForwardedTotal   atomic.Int64
}

func Start(targetRawURL string, dropPathContains string, initialDrops int64) (*FaultProxy, error) {
	target, err := url.Parse(targetRawURL)
	if err != nil {
		return nil, fmt.Errorf("invalid target URL: %w", err)
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("listen failed: %w", err)
	}
	fp := &FaultProxy{
		listener:         ln,
		Addr:             ln.Addr().String(),
		URL:              "http://" + ln.Addr().String(),
		dropPathContains: dropPathContains,
	}
	fp.dropRemaining.Store(initialDrops)

	client := &http.Client{}
	mux := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fp.ForwardedTotal.Add(1)
		bodyBytes, err := io.ReadAll(r.Body)
		if err != nil {
			http.Error(w, "bad body", http.StatusBadRequest)
			return
		}
		_ = r.Body.Close()

		outURL := *target
		outURL.Path = singleJoinPath(target.Path, r.URL.Path)
		outURL.RawQuery = r.URL.RawQuery

		req, err := http.NewRequestWithContext(r.Context(), r.Method, outURL.String(), bytes.NewReader(bodyBytes))
		if err != nil {
			http.Error(w, "bad upstream request", http.StatusBadGateway)
			return
		}
		for k, vals := range r.Header {
			for _, v := range vals {
				req.Header.Add(k, v)
			}
		}

		resp, err := client.Do(req)
		if err != nil {
			http.Error(w, "upstream error: "+err.Error(), http.StatusBadGateway)
			return
		}
		defer resp.Body.Close()
		respBody, err := io.ReadAll(resp.Body)
		if err != nil {
			http.Error(w, "upstream read error", http.StatusBadGateway)
			return
		}

		if r.Method == http.MethodPost &&
			resp.StatusCode >= 200 && resp.StatusCode < 300 &&
			(fp.dropPathContains == "" || strings.Contains(r.URL.Path, fp.dropPathContains)) {
			if fp.tryConsumeDrop() {
				if hj, ok := w.(http.Hijacker); ok {
					conn, _, hErr := hj.Hijack()
					if hErr == nil {
						fp.InjectedDrops.Add(1)
						_ = conn.Close()
						return
					}
				}
			}
		}

		for k, vals := range resp.Header {
			for _, v := range vals {
				w.Header().Add(k, v)
			}
		}
		w.WriteHeader(resp.StatusCode)
		_, _ = w.Write(respBody)
	})

	fp.server = &http.Server{Handler: mux}
	go func() {
		_ = fp.server.Serve(ln)
	}()
	return fp, nil
}

func (fp *FaultProxy) tryConsumeDrop() bool {
	for {
		cur := fp.dropRemaining.Load()
		if cur <= 0 {
			return false
		}
		if fp.dropRemaining.CompareAndSwap(cur, cur-1) {
			return true
		}
	}
}

func (fp *FaultProxy) Close() error {
	if fp.server != nil {
		return fp.server.Close()
	}
	return nil
}

func singleJoinPath(a, b string) string {
	_ = httputil.ErrPersistEOF
	aslash := strings.HasSuffix(a, "/")
	bslash := strings.HasPrefix(b, "/")
	switch {
	case aslash && bslash:
		return a + b[1:]
	case !aslash && !bslash:
		return a + "/" + b
	}
	return a + b
}
