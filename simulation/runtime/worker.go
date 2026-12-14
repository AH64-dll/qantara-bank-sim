// Package runtime serializes synthetic bank commands and durable worker control.
package runtime

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sync"
	"syscall"

	"bank/simulation/generator"
)

type Status struct {
	RunID, State, CheckpointRef string
	Version, CommittedOrdinal   uint64
}

type Receipt struct {
	RunID, EventID, IdempotencyKey, Outcome, BankSnapshotRef string
	OpenObligations                                          []string
}

type event struct {
	Kind     string
	ID       string
	Expected uint64
	Receipt  *Receipt
}
type record struct {
	Event  event
	Digest string
}
type answer struct {
	Kind     string
	Expected uint64
	Status   Status
}

var (
	ErrConflict = errors.New("command ID already used for another intent")
	ErrVersion  = errors.New("stale worker version")
	ErrState    = errors.New("invalid worker transition")
	ErrReceipt  = errors.New("receipt does not match outstanding command")
)

type Worker struct {
	mu      sync.Mutex
	file    *os.File
	status  Status
	chain   string
	plan    []generator.Command
	prior   map[string]answer
	pending bool
	last    Receipt
}

// Open takes an exclusive local writer lock. Bind the log to the validated plan,
// including its policy, opening, actor streams and canonical command order.
func Open(path string, manifest, opening []byte, runID string) (*Worker, error) {
	if !generator.IsValidIdentifier(runID) {
		return nil, ErrState
	}
	plan, err := generator.Generate(manifest, opening, generator.Options{RunID: runID})
	if err != nil {
		return nil, err
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR|os.O_APPEND|syscall.O_NOFOLLOW, 0600)
	if err != nil {
		return nil, err
	}
	ok := false
	defer func() {
		if !ok {
			f.Close()
		}
	}()
	if err = syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		return nil, err
	}
	info, err := f.Stat()
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 {
		return nil, errors.New("worker journal requires a private regular file")
	}
	if len(plan.Commands) == 0 {
		return nil, errors.New("empty worker plan")
	}
	w := &Worker{file: f, plan: plan.Commands, prior: map[string]answer{}, status: Status{RunID: runID, State: "STATE_UNSPECIFIED"}}
	header := event{Kind: "PLAN", ID: runID + "|" + plan.ManifestSHA256 + "|" + plan.OpeningSHA256 + "|" + plan.StreamDigest}
	r := bufio.NewReader(f)
	var offset int64
	for {
		line, err := r.ReadBytes('\n')
		if err == io.EOF {
			// Only newline-terminated frames are committed. A torn final append has no acknowledgement.
			if len(line) > 0 {
				if offset == 0 {
					return nil, errors.New("incomplete worker plan header")
				}
				if err = f.Truncate(offset); err != nil {
					return nil, err
				}
			}
			break
		}
		if err != nil {
			return nil, err
		}
		var rec record
		if err = json.Unmarshal(line, &rec); err != nil {
			return nil, err
		}
		frame, digest, err := w.encode(rec.Event)
		if err != nil || !bytes.Equal(frame, line) {
			return nil, fmt.Errorf("corrupt worker log at %d", offset)
		}
		if offset == 0 {
			if rec.Event != header {
				return nil, errors.New("worker plan mismatch")
			}
		} else if err = w.transition(rec.Event, digest, true); err != nil {
			return nil, fmt.Errorf("worker log at %d: %w", offset, err)
		}
		w.chain = digest
		offset += int64(len(line))
	}
	if offset == 0 {
		if err = w.append(header); err != nil {
			return nil, err
		}
		dir, err := os.Open(filepath.Dir(path))
		if err != nil {
			return nil, err
		}
		err = dir.Sync()
		dir.Close()
		if err != nil {
			return nil, err
		}
	}
	ok = true
	return w, nil
}

func (w *Worker) encode(e event) ([]byte, string, error) {
	data, err := json.Marshal(e)
	if err != nil {
		return nil, "", err
	}
	digest := fmt.Sprintf("%x", sha256.Sum256(append([]byte(w.chain), data...)))
	line, err := json.Marshal(record{e, digest})
	return append(line, '\n'), digest, err
}

func (w *Worker) append(e event) error {
	line, digest, err := w.encode(e)
	if err != nil {
		return err
	}
	if _, err = w.file.Write(line); err == nil {
		err = w.file.Sync()
	}
	if err != nil {
		w.file.Close()
		w.file = nil
		return err
	}
	w.chain = digest
	return nil
}

func (w *Worker) transition(e event, digest string, recovering bool) error {
	if w.file == nil {
		return os.ErrClosed
	}
	next, pending := w.status, w.pending
	control := false
	switch e.Kind {
	case "StartRun", "PauseRun", "ResumeRun":
		control = true
		if !generator.IsValidIdentifier(e.ID) {
			return ErrState
		}
		if _, exists := w.prior[e.ID]; exists {
			return ErrConflict
		}
		if e.Expected != next.Version {
			return ErrVersion
		}
		switch {
		case e.Kind == "StartRun" && next.State == "STATE_UNSPECIFIED":
			next.State = "RUNNING"
		case e.Kind == "PauseRun" && next.State == "RUNNING":
			next.State = "PAUSED"
			if pending {
				next.State = "DRAINING"
			}
		case e.Kind == "ResumeRun" && next.State == "PAUSED":
			next.State = "RUNNING"
		default:
			return ErrState
		}
		next.Version++
	case "dispatch":
		if next.State != "RUNNING" || pending || next.CommittedOrdinal >= uint64(len(w.plan)) || e.ID != w.plan[next.CommittedOrdinal].EventID {
			return ErrState
		}
		pending = true
	case "receipt":
		if !pending || e.Receipt == nil {
			return ErrState
		}
		c, r := w.plan[next.CommittedOrdinal], e.Receipt
		if r.RunID != next.RunID || r.EventID != c.EventID || r.IdempotencyKey != c.IdempotencyKey || r.Outcome == "" || r.BankSnapshotRef == "" {
			return ErrReceipt
		}
		pending = false
		next.CommittedOrdinal++
		if next.CommittedOrdinal == uint64(len(w.plan)) {
			next.State = "COMPLETED"
			next.Version++
		} else if next.State == "DRAINING" {
			next.State = "PAUSED"
			next.Version++
		}
	default:
		return ErrState
	}
	if !recovering {
		if err := w.append(e); err != nil {
			return err
		}
		digest = w.chain
	}
	if next.State == "PAUSED" || next.State == "COMPLETED" {
		next.CheckpointRef = digest
	}
	if control {
		w.prior[e.ID] = answer{e.Kind, e.Expected, next}
	}
	if e.Receipt != nil {
		w.last = *e.Receipt
		w.last.OpenObligations = append([]string(nil), e.Receipt.OpenObligations...)
	}
	w.status, w.pending = next, pending
	return nil
}

func (w *Worker) Control(kind, id string, expected uint64) (Status, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.file == nil {
		return Status{}, os.ErrClosed
	}
	if a, ok := w.prior[id]; ok {
		if a.Kind != kind || a.Expected != expected {
			return Status{}, ErrConflict
		}
		return a.Status, nil
	}
	if kind != "StartRun" && kind != "PauseRun" && kind != "ResumeRun" {
		return Status{}, ErrState
	}
	err := w.transition(event{Kind: kind, ID: id, Expected: expected}, "", false)
	return w.status, err
}

// Next returns the same outstanding intent until a matching receipt is durable.
// During draining only that outstanding command may be retried.
func (w *Worker) Next() (generator.Command, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.file == nil {
		return generator.Command{}, os.ErrClosed
	}
	if w.status.State != "RUNNING" && !w.pending {
		return generator.Command{}, ErrState
	}
	c := w.plan[w.status.CommittedOrdinal]
	if !w.pending {
		if err := w.transition(event{Kind: "dispatch", ID: c.EventID}, "", false); err != nil {
			return generator.Command{}, err
		}
	}
	c.Payload = bytes.Clone(c.Payload)
	c.LedgerLegs = append([]generator.LedgerLeg(nil), c.LedgerLegs...)
	return c, nil
}
func (w *Worker) Acknowledge(r Receipt) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.transition(event{Kind: "receipt", Receipt: &r}, "", false)
}
func (w *Worker) Status() (Status, Receipt) {
	w.mu.Lock()
	defer w.mu.Unlock()
	r := w.last
	r.OpenObligations = append([]string(nil), r.OpenObligations...)
	return w.status, r
}
func (w *Worker) Close() error {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.file == nil {
		return nil
	}
	err := w.file.Close()
	w.file = nil
	return err
}
