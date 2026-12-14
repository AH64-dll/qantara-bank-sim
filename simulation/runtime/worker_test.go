package runtime

import (
	"bank/simulation/generator"
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

func TestDurableControl(t *testing.T) {
	load := func(name string) []byte {
		b, err := os.ReadFile(filepath.Join("../../contracts/examples", name+".json"))
		if err != nil {
			t.Fatal(err)
		}
		return b
	}
	manifest, opening := load("manifest"), load("opening")
	path := filepath.Join(t.TempDir(), "run.log")
	open := func() *Worker {
		w, err := Open(path, manifest, opening, "control-1")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { w.Close() })
		return w
	}
	w := open()
	if other, err := Open(path, manifest, opening, "control-1"); err == nil {
		other.Close()
		t.Fatal("second writer")
	}
	if _, err := w.Next(); err != ErrState {
		t.Fatal(err)
	}
	start, err := w.Control("StartRun", "start", 0)
	if err != nil || start.Version != 1 {
		t.Fatal(start, err)
	}
	first, err := w.Next()
	if err != nil {
		t.Fatal(err)
	}
	if _, err = w.Control("PauseRun", "pause", 0); err != ErrVersion {
		t.Fatal(err)
	}
	drain, err := w.Control("PauseRun", "pause", 1)
	if err != nil || drain.State != "DRAINING" {
		t.Fatal(drain, err)
	}
	if _, err = w.Control("ResumeRun", "resume", 2); err != ErrState {
		t.Fatal(err)
	}
	w.Close()
	if other, err := Open(path, manifest, opening, "control-2"); err == nil {
		other.Close()
		t.Fatal("foreign run")
	}
	w = open()
	replay, err := w.Control("StartRun", "start", 0)
	if err != nil || replay != start {
		t.Fatal(replay, err)
	}
	if _, err = w.Control("PauseRun", "start", 0); err != ErrConflict {
		t.Fatal(err)
	}
	retried, err := w.Next()
	if err != nil || !reflect.DeepEqual(first, retried) {
		t.Fatal("intent changed", err)
	}
	receipt := func(c generator.Command) Receipt {
		return Receipt{c.RunID, c.EventID, c.IdempotencyKey, "ACCEPTED", "snapshot-" + c.EventID, []string{"pending-bill"}}
	}
	wrong := receipt(first)
	wrong.RunID = "wrong"
	if err = w.Acknowledge(wrong); err != ErrReceipt {
		t.Fatal(err)
	}
	if err = w.Acknowledge(receipt(first)); err != nil {
		t.Fatal(err)
	}
	status, _ := w.Status()
	if status.State != "PAUSED" || status.CommittedOrdinal != 1 || status.CheckpointRef == "" {
		t.Fatal(status)
	}
	if _, err = w.Next(); err != ErrState {
		t.Fatal(err)
	}
	w.Close()
	f, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = f.WriteString(`{"torn"`); err != nil {
		t.Fatal(err)
	}
	f.Close()
	w = open()
	recovered, r := w.Status()
	if status != recovered || !reflect.DeepEqual(r, receipt(first)) {
		t.Fatal(recovered, r)
	}
	replies := make(chan error, 2)
	for _, id := range []string{"r1", "r2"} {
		go func() { _, err := w.Control("ResumeRun", id, status.Version); replies <- err }()
	}
	a, b := <-replies, <-replies
	if !(a == nil && b == ErrVersion || b == nil && a == ErrVersion) {
		t.Fatal(a, b)
	}
	plan, err := generator.Generate(manifest, opening, generator.Options{RunID: "control-1"})
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range plan.Commands[1:] {
		c, err := w.Next()
		if err != nil || !reflect.DeepEqual(c, want) {
			t.Fatal(err, c.Ordinal)
		}
		if err = w.Acknowledge(receipt(c)); err != nil {
			t.Fatal(err)
		}
	}
	w.Close()
	w = open()
	done, _ := w.Status()
	if done.State != "COMPLETED" || done.CommittedOrdinal != plan.TotalPlanned {
		t.Fatal(done)
	}
	if _, err = w.Next(); err != ErrState {
		t.Fatal(err)
	}
	w.Close()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	data[len(data)/2] ^= 1
	if err = os.WriteFile(path, data, 0600); err != nil {
		t.Fatal(err)
	}
	if other, err := Open(path, manifest, opening, "control-1"); err == nil {
		other.Close()
		t.Fatal("corrupt journal accepted")
	}
}
