// Command bankyear executes isolated accelerated institutional year simulations and mTLS pause/resume recovery checks.
package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"net"
	"os"
	"os/exec"
	"time"

	worker "bank/simulation/runtime"
	"bank/simulation/runtime/control"
	"bank/simulation/runtime/year"
)

func main() {
	if err := execute(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func execute(args []string) error {
	fs := flag.NewFlagSet("bankyear", flag.ContinueOnError)
	modeStr := fs.String("mode", string(year.ModeBaselineUninterrupted), "simulation mode")
	phase := fs.String("phase", "all", "all | part1 | part2")
	origin := fs.String("origin", os.Getenv("BANK_ORIGIN"), "Bank HTTP origin")
	issuer := fs.String("issuer", os.Getenv("BANK_ISSUER"), "Keycloak issuer")
	seedFile := fs.String("seed", "", "seed.json path")
	usersFile := fs.String("users", "", "users.json path")
	reportFile := fs.String("report", "", "output year-report.json path")
	peerBin := fs.String("peer-bin", "", "peerledger binary path")
	peerDir := fs.String("peer-dir", "", "peer store directory")
	controlDir := fs.String("control-dir", "", "durable worker & mTLS directory")
	bankctlBin := fs.String("bankctl", "", "bankctl binary path")
	manifestFile := fs.String("manifest", "contracts/examples/manifest.json", "manifest fixture")
	openingFile := fs.String("opening", "contracts/examples/opening.json", "opening fixture")
	if err := fs.Parse(args); err != nil {
		return err
	}
	if *seedFile == "" || *usersFile == "" || *reportFile == "" || *origin == "" || *issuer == "" {
		return errors.New("seed, users, report, origin, and issuer are required")
	}

	var seed year.Seed
	seedBytes, err := os.ReadFile(*seedFile)
	if err != nil {
		return err
	}
	if err := json.Unmarshal(seedBytes, &seed); err != nil {
		return err
	}
	var users map[string]year.UserCred
	usersBytes, err := os.ReadFile(*usersFile)
	if err != nil {
		return err
	}
	if err := json.Unmarshal(usersBytes, &users); err != nil {
		return err
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	defer cancel()

	client, err := year.Connect(ctx, *origin, *issuer, seed, users)
	if err != nil {
		return err
	}

	state := &year.RunReport{Mode: year.Mode(*modeStr)}
	if *phase == "part2" {
		raw, err := os.ReadFile(*reportFile)
		if err != nil {
			return err
		}
		if err := json.Unmarshal(raw, state); err != nil {
			return err
		}
	}

	switch year.Mode(*modeStr) {
	case year.ModeBaselineUninterrupted:
		if err := year.RunBaselinePart1(ctx, client, *peerBin, *peerDir, state); err != nil {
			return err
		}
		if err := year.RunBaselinePart2(ctx, client, state, false); err != nil {
			return err
		}
	case year.ModeBaselineResumed:
		if *controlDir == "" || *bankctlBin == "" {
			return errors.New("baseline-resumed requires -control-dir and -bankctl")
		}
		manifest, err := os.ReadFile(*manifestFile)
		if err != nil {
			return err
		}
		opening, err := os.ReadFile(*openingFile)
		if err != nil {
			return err
		}
		endpoint, stopWorker, err := startMTLSControlServer(*controlDir, manifest, opening, seed.RunID)
		if err != nil {
			return err
		}
		defer stopWorker()

		if *phase == "part1" || *phase == "all" {
			if _, err := callBankctl(ctx, *bankctlBin, endpoint, seed.RunID, *controlDir, "controller", "start", "yr-ctl-start", 0); err != nil {
				return fmt.Errorf("bankctl start: %w", err)
			}
			if err := year.RunBaselinePart1(ctx, client, *peerBin, *peerDir, state); err != nil {
				return err
			}
			out, err := callBankctl(ctx, *bankctlBin, endpoint, seed.RunID, *controlDir, "controller", "pause", "yr-ctl-pause", 1)
			if err != nil {
				return fmt.Errorf("bankctl pause: %w", err)
			}
			state.PauseCheckpointRef = out.CheckpointRef
			state.WorkerVersionAfterPause = out.Version
		}
		if *phase == "part2" || *phase == "all" {
			if _, err := callBankctl(ctx, *bankctlBin, endpoint, seed.RunID, *controlDir, "foreign", "resume", "yr-ctl-for", state.WorkerVersionAfterPause); err != nil {
				state.ForeignControllerDenied = true
			} else {
				return errors.New("expected foreign controller cert to be rejected")
			}
			resumed, err := callBankctl(ctx, *bankctlBin, endpoint, seed.RunID, *controlDir, "controller", "resume", "yr-ctl-res", state.WorkerVersionAfterPause)
			if err != nil {
				return fmt.Errorf("bankctl resume: %w", err)
			}
			if resumed.State != "RUNNING" {
				return fmt.Errorf("expected RUNNING after resume, got %s", resumed.State)
			}
			if err := year.RunBaselinePart2(ctx, client, state, true); err != nil {
				return err
			}
		}
	case year.ModeStressDepositFlight:
		if err := year.RunStressDepositFlight(ctx, client, state); err != nil {
			return err
		}
	case year.ModeStressCreditLoss:
		if err := year.RunStressCreditLoss(ctx, client, state); err != nil {
			return err
		}
	default:
		return fmt.Errorf("unknown mode: %s", *modeStr)
	}

	return year.SaveJSONAtomic(*reportFile, state)
}

func startMTLSControlServer(controlDir string, manifest, opening []byte, runID string) (string, func(), error) {
	w, err := worker.Open(controlDir+"/worker.wal", manifest, opening, runID)
	if err != nil {
		return "", nil, err
	}
	caBytes, err := os.ReadFile(controlDir + "/ca.crt")
	if err != nil {
		w.Close()
		return "", nil, err
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(caBytes) {
		w.Close()
		return "", nil, errors.New("invalid simulation ca.crt")
	}
	srvCert, err := tls.LoadX509KeyPair(controlDir+"/worker.crt", controlDir+"/worker.key")
	if err != nil {
		w.Close()
		return "", nil, err
	}
	srv, err := control.NewServer(w, srvCert, pool)
	if err != nil {
		w.Close()
		return "", nil, err
	}
	lis, err := control.ListenLocal()
	if err != nil {
		srv.Stop()
		w.Close()
		return "", nil, err
	}
	go srv.Serve(lis)
	addr := lis.Addr().(*net.TCPAddr).String()
	return addr, func() {
		srv.Stop()
		w.Close()
	}, nil
}

type bankctlOut struct {
	State         string `json:"state"`
	Version       uint64 `json:"version,string"`
	CheckpointRef string `json:"checkpointRef"`
}

func callBankctl(ctx context.Context, bin, endpoint, runID, dir, role, op, cmdID string, version uint64) (bankctlOut, error) {
	args := []string{
		"-endpoint", endpoint,
		"-run", runID,
		"-ca", dir + "/ca.crt",
		"-cert", dir + "/" + role + ".crt",
		"-key", dir + "/" + role + ".key",
	}
	if op != "status" {
		args = append(args, "-id", cmdID, "-version", fmt.Sprintf("%d", version))
	}
	args = append(args, op)
	cmd := exec.CommandContext(ctx, bin, args...)
	raw, err := cmd.CombinedOutput()
	if err != nil {
		return bankctlOut{}, fmt.Errorf("%w (%s)", err, string(raw))
	}
	var out bankctlOut
	if err := json.Unmarshal(raw, &out); err != nil {
		return bankctlOut{}, fmt.Errorf("decode bankctl %s: %w (%s)", op, err, string(raw))
	}
	return out, nil
}
