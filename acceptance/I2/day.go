// Black-box worker process. Exit 75 simulates loss of the acknowledgement
// between the bank's committed approval and the worker's durable log.
package main

import (
	worker "bank/simulation/runtime"
	"bank/simulation/runtime/day"
	pb "bank/simulation/worker/v1"
	"context"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"time"
)

func check(err error) {
	if err != nil {
		panic(err)
	}
}
func read(path string) []byte { b, err := os.ReadFile(path); check(err); return b }
func main() {
	dir := os.Args[1]
	mode := os.Args[2]
	if mode == "control" {
		controller(dir, os.Args[3:])
		return
	}
	file := func(name string) string { return filepath.Join(dir, name) }
	var seed day.Seed
	var users map[string]day.Login
	check(json.Unmarshal(read(file("seed.json")), &seed))
	check(json.Unmarshal(read(file("users.json")), &users))
	manifest, opening := read("contracts/examples/manifest.json"), read("contracts/examples/opening.json")
	w, err := worker.Open(file("events"), manifest, opening, seed.RunID)
	check(err)
	defer w.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	api, err := day.Connect(ctx, os.Getenv("BANK_ORIGIN"), os.Getenv("BANK_ISSUER"), seed, users, manifest, opening, read(file("keys/close-signer.pub.der")))
	check(err)
	addr, stop := serveControl(w, dir)
	defer stop()
	call := func(op, id string, v uint64) *pb.RunStatus { return remote(ctx, dir, addr, seed.RunID, op, id, v) }
	if mode == "prepare" {
		call("StartRun", "start", 0)
		call("CheckDenials", "probe", 0)
		call("ForeignCertificate", "probe", 0)
		call("MissingCertificate", "probe", 0)
	} else if mode == "recover" {
		_, r := w.Status()
		s := call("GetRunStatus", "status", 0)
		if replay := call("StartRun", "start", 0); replay.State.String() != "RUNNING" || replay.Version != 1 {
			panic("start replay changed")
		}
		if s.State.String() != "DRAINING" || s.CommittedOrdinal != 4 || len(r.OpenObligations) != 1 {
			panic("lost outstanding payroll")
		}
	} else {
		panic("invalid phase")
	}
	for {
		status, prev := w.Status()
		if status.State == "COMPLETED" {
			snap, err := api.VerifiedSnapshot(ctx)
			check(err)
			if snap.SourceDigest != prev.BankSnapshotRef {
				panic("sealed snapshot changed")
			}
			check(json.NewEncoder(os.Stdout).Encode(map[string]any{"status": status, "snapshot": snap}))
			break
		}
		cmd, err := w.Next()
		check(err)
		if cmd.Step == "approve" && mode == "prepare" {
			call("PauseRun", "pause", status.Version)
		}
		result, err := api.Dispatch(ctx, cmd, prev)
		if err != nil {
			panic(fmt.Errorf("%s: %w", cmd.Step, err))
		}
		if cmd.Step == "approve" && mode == "prepare" {
			// Test observer only. The restarted worker never reads this response.
			check(json.NewEncoder(os.Stdout).Encode(result))
			os.Exit(75)
		}
		check(w.Acknowledge(result))
		if cmd.Step == "approve" {
			s, _ := w.Status()
			if s.State != "PAUSED" || s.CommittedOrdinal != 5 || s.CheckpointRef == "" {
				panic("pause did not drain")
			}
			call("ResumeRun", "resume", s.Version)
		}
	}
}
