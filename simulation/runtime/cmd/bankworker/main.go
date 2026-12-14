// bankworker runs the local payroll scenario and serves the worker control RPCs.
package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"

	worker "bank/simulation/runtime"
	"bank/simulation/runtime/control"
	"bank/simulation/runtime/day"
)

func readJSON(file string, dst any) error {
	data, err := os.ReadFile(file)
	if err != nil {
		return err
	}
	return json.Unmarshal(data, dst)
}
func run(ctx context.Context) error {
	dir := flag.String("run-dir", "", "private run directory")
	manifestFile := flag.String("manifest", "contracts/examples/manifest.json", "run manifest")
	openingFile := flag.String("opening", "contracts/examples/opening.json", "opening entries")
	flag.Parse()
	if *dir == "" {
		return errors.New("missing run directory")
	}
	file := func(name string) string { return filepath.Join(*dir, name) }
	var seed day.Seed
	if err := readJSON(file("seed.json"), &seed); err != nil {
		return err
	}
	var users map[string]day.Login
	if err := readJSON(file("users.json"), &users); err != nil {
		return err
	}
	manifest, err := os.ReadFile(*manifestFile)
	if err != nil {
		return err
	}
	opening, err := os.ReadFile(*openingFile)
	if err != nil {
		return err
	}
	signer, err := os.ReadFile(file("keys/close-signer.pub.der"))
	if err != nil {
		return err
	}
	w, err := worker.Open(file("events"), manifest, opening, seed.RunID)
	if err != nil {
		return err
	}
	defer w.Close()
	cert, err := tls.LoadX509KeyPair(file("worker.crt"), file("worker.key"))
	if err != nil {
		return err
	}
	ca, err := os.ReadFile(file("ca.crt"))
	if err != nil {
		return err
	}
	roots := x509.NewCertPool()
	if !roots.AppendCertsFromPEM(ca) {
		return errors.New("invalid controller roots")
	}
	server, err := control.NewServer(w, cert, roots)
	if err != nil {
		return err
	}
	listener, err := control.ListenLocal()
	if err != nil {
		return err
	}
	done := make(chan error, 1)
	go func() { done <- server.Serve(listener) }()
	defer server.Stop()
	if _, err = fmt.Fprintln(os.Stdout, listener.Addr().String()); err != nil {
		return err
	}
	// Reauthenticate after idle periods. Pending work keeps its original key
	// across token renewal, operator pauses and process restarts.
	var api *day.Client
	var authenticated time.Time
	timer := time.NewTicker(100 * time.Millisecond)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case err := <-done:
			return err
		case <-timer.C:
		}
		s, previous := w.Status()
		if s.State != "RUNNING" && s.State != "DRAINING" {
			continue
		}
		if api == nil || time.Since(authenticated) > 30*time.Second {
			api, err = day.Connect(ctx, os.Getenv("BANK_ORIGIN"), os.Getenv("BANK_ISSUER"), seed, users, manifest, opening, signer)
			if err != nil {
				return err
			}
			authenticated = time.Now()
		}
		cmd, err := w.Next()
		if errors.Is(err, worker.ErrState) {
			continue
		}
		if err != nil {
			return err
		}
		step, cancel := context.WithTimeout(ctx, 90*time.Second)
		receipt, err := api.Dispatch(step, cmd, previous)
		cancel()
		if err != nil {
			return fmt.Errorf("%s: %w", cmd.Step, err)
		}
		if err = w.Acknowledge(receipt); err != nil {
			return err
		}
	}
}
func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if err := run(ctx); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
