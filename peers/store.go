// Package peerstore implements the independent simulated peer settlement ledger (P1).
// Per SCHEMA.md and DATABASE.md, the peer ledger is physically separate from the bank's
// PostgreSQL database, keys independent journal lines by (run, peer, settlement_ref, line_no),
// shares external references only, and stores full replay payloads as immutable
// content-addressed synthetic artifacts.
package peerstore

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
)

var (
	ErrInvalidInput   = errors.New("invalid peer store input")
	ErrDuplicateLine  = errors.New("duplicate peer journal line with conflicting payload")
	ErrArtifactTamper = errors.New("content-addressed artifact digest mismatch")
	ErrUnsafeAdapter  = errors.New("only simulated SIM-* adapters are permitted (EG01)")
	adapterPattern    = regexp.MustCompile(`^SIM-[A-Z0-9_-]{2,40}$`)
	datePattern       = regexp.MustCompile(`^[0-9]{4}-[0-9]{2}-[0-9]{2}$`)
	sha256HexPattern  = regexp.MustCompile(`^[a-f0-9]{64}$`)
)

// JournalLine is a single immutable peer-side ledger record keyed by
// (RunID, PeerCode, SettlementRef, LineNo). Shares external references only.
type JournalLine struct {
	RunID          string `json:"runId"`
	PeerCode       string `json:"peerCode"`
	Adapter        string `json:"adapter"`
	SettlementRef  string `json:"settlementRef"`
	LineNo         int    `json:"lineNo"`
	ExternalRef    string `json:"externalRef"`
	PeerRef        string `json:"peerRef"`
	Book           string `json:"book"`
	Currency       string `json:"currency"`
	AmountPiastres int64  `json:"amountPiastres"`
	Direction      string `json:"direction"` // Bank perspective: OUTGOING or INCOMING
	CutoffDate     string `json:"cutoffDate"`
	SettlementDate string `json:"settlementDate"`
	PayloadDigest  string `json:"payloadDigest"`
}

// StatementLine is an exported synthetic peer clearing statement entry for bank reconciliation.
type StatementLine struct {
	Seq            int    `json:"seq"`
	ExternalRef    string `json:"externalRef"`
	PeerRef        string `json:"peerRef"`
	Book           string `json:"book"`
	Currency       string `json:"currency"`
	AmountPiastres int64  `json:"amountPiastres"`
	Direction      string `json:"direction"`
	SettlementDate string `json:"settlementDate"`
}

// Statement is a deterministic content-addressed external peer statement for one cutoff.
type Statement struct {
	SimulationBanner   string          `json:"simulationBanner"`
	RunID              string          `json:"runId"`
	Adapter            string          `json:"adapter"`
	PeerCode           string          `json:"peerCode"`
	StatementRef       string          `json:"statementRef"`
	Book               string          `json:"book"`
	Currency           string          `json:"currency"`
	CutoffDate         string          `json:"cutoffDate"`
	OutgoingTotal      int64           `json:"outgoingTotalPiastres"`
	IncomingTotal      int64           `json:"incomingTotalPiastres"`
	NetSettlementDelta int64           `json:"netSettlementDeltaPiastres"`
	Lines              []StatementLine `json:"lines"`
	StatementDigest    string          `json:"statementDigest"`
}

// Store persists independent peer journal lines and content-addressed artifacts under RootDir.
type Store struct {
	RootDir string
	mu      sync.Mutex
}

// Open initializes an isolated peer ledger directory (separate from bank PostgreSQL).
func Open(rootDir string) (*Store, error) {
	if strings.TrimSpace(rootDir) == "" {
		return nil, fmt.Errorf("%w: rootDir is required", ErrInvalidInput)
	}
	for _, sub := range []string{"journals", "artifacts"} {
		if err := os.MkdirAll(filepath.Join(rootDir, sub), 0o700); err != nil {
			return nil, fmt.Errorf("create peer store dir: %w", err)
		}
	}
	return &Store{RootDir: rootDir}, nil
}

// WriteArtifact stores canonical JSON bytes at artifacts/<sha256>.json immutably.
func (s *Store) WriteArtifact(payload any) (string, string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.writeArtifactLocked(payload)
}

func (s *Store) writeArtifactLocked(payload any) (string, string, error) {
	raw, err := json.Marshal(payload)
	if err != nil {
		return "", "", fmt.Errorf("marshal artifact: %w", err)
	}
	sum := sha256.Sum256(raw)
	digest := hex.EncodeToString(sum[:])
	artifactsDir := filepath.Join(s.RootDir, "artifacts")
	artifactPath := filepath.Join(artifactsDir, digest+".json")
	if existing, err := os.ReadFile(artifactPath); err == nil {
		exSum := sha256.Sum256(existing)
		if hex.EncodeToString(exSum[:]) != digest {
			return "", "", fmt.Errorf("%w: existing artifact %s corrupted", ErrArtifactTamper, digest)
		}
		return digest, artifactPath, nil
	}
	tmp, err := os.CreateTemp(artifactsDir, digest+".*.tmp")
	if err != nil {
		return "", "", fmt.Errorf("create temp artifact: %w", err)
	}
	tmpPath := tmp.Name()
	if _, err := tmp.Write(raw); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpPath)
		return "", "", fmt.Errorf("write temp artifact: %w", err)
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpPath)
		return "", "", fmt.Errorf("sync temp artifact: %w", err)
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return "", "", fmt.Errorf("close temp artifact: %w", err)
	}
	if err := os.Chmod(tmpPath, 0o600); err != nil {
		_ = os.Remove(tmpPath)
		return "", "", fmt.Errorf("chmod temp artifact: %w", err)
	}
	if err := os.Rename(tmpPath, artifactPath); err != nil {
		_ = os.Remove(tmpPath)
		return "", "", fmt.Errorf("rename artifact: %w", err)
	}
	return digest, artifactPath, nil
}

// VerifyArtifact reads and verifies the SHA-256 digest of a stored artifact.
func (s *Store) VerifyArtifact(digest string) ([]byte, error) {
	if !sha256HexPattern.MatchString(digest) {
		return nil, fmt.Errorf("%w: invalid sha256 hex digest", ErrInvalidInput)
	}
	artifactPath := filepath.Join(s.RootDir, "artifacts", digest+".json")
	raw, err := os.ReadFile(artifactPath)
	if err != nil {
		return nil, err
	}
	sum := sha256.Sum256(raw)
	if hex.EncodeToString(sum[:]) != digest {
		return nil, fmt.Errorf("%w: artifact %s failed digest verification", ErrArtifactTamper, digest)
	}
	return raw, nil
}

// RecordLine appends a peer journal line keyed by (RunID, PeerCode, SettlementRef, LineNo).
// Idempotent when identical; fails with ErrDuplicateLine on conflicting duplicate key.
func (s *Store) RecordLine(line JournalLine) (JournalLine, error) {
	if err := validateLine(line); err != nil {
		return JournalLine{}, err
	}
	s.mu.Lock()
	defer s.mu.Unlock()

	payloadForHash := line
	payloadForHash.PayloadDigest = ""
	digest, _, err := s.writeArtifactLocked(payloadForHash)
	if err != nil {
		return JournalLine{}, err
	}
	line.PayloadDigest = digest

	lines, err := s.loadRunPeerLines(line.RunID, line.PeerCode)
	if err != nil {
		return JournalLine{}, err
	}
	for _, existing := range lines {
		if existing.SettlementRef == line.SettlementRef && existing.LineNo == line.LineNo {
			if existing.PayloadDigest == line.PayloadDigest {
				return existing, nil
			}
			return JournalLine{}, fmt.Errorf("%w: (%s,%s,%s,%d)",
				ErrDuplicateLine, line.RunID, line.PeerCode, line.SettlementRef, line.LineNo)
		}
	}

	journalFile := s.journalPath(line.RunID, line.PeerCode)
	raw, err := json.Marshal(line)
	if err != nil {
		return JournalLine{}, err
	}
	f, err := os.OpenFile(journalFile, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return JournalLine{}, fmt.Errorf("open peer journal: %w", err)
	}
	defer f.Close()
	if _, err := f.Write(append(raw, '\n')); err != nil {
		return JournalLine{}, fmt.Errorf("append peer journal: %w", err)
	}
	if err := f.Sync(); err != nil {
		return JournalLine{}, fmt.Errorf("sync peer journal: %w", err)
	}
	return line, nil
}

// ExportStatement builds a deterministic clearing statement for (runID, adapter, peerCode, book, cutoffDate)
// and persists it as an immutable content-addressed artifact.
func (s *Store) ExportStatement(runID, adapter, peerCode, statementRef, book, cutoffDate string) (Statement, string, error) {
	if strings.TrimSpace(runID) == "" || strings.TrimSpace(peerCode) == "" || strings.TrimSpace(statementRef) == "" {
		return Statement{}, "", fmt.Errorf("%w: runID, peerCode and statementRef are required", ErrInvalidInput)
	}
	if !adapterPattern.MatchString(adapter) {
		return Statement{}, "", fmt.Errorf("%w: %s", ErrUnsafeAdapter, adapter)
	}
	if book != "CONV" && book != "ISL" {
		return Statement{}, "", fmt.Errorf("%w: invalid book %s", ErrInvalidInput, book)
	}
	if !datePattern.MatchString(cutoffDate) {
		return Statement{}, "", fmt.Errorf("%w: invalid cutoffDate %s", ErrInvalidInput, cutoffDate)
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	all, err := s.loadRunPeerLines(runID, peerCode)
	if err != nil {
		return Statement{}, "", err
	}
	var matching []JournalLine
	for _, l := range all {
		if l.Adapter == adapter && l.Book == book && l.CutoffDate <= cutoffDate {
			matching = append(matching, l)
		}
	}
	sort.Slice(matching, func(i, j int) bool {
		if matching[i].SettlementRef != matching[j].SettlementRef {
			return matching[i].SettlementRef < matching[j].SettlementRef
		}
		return matching[i].LineNo < matching[j].LineNo
	})

	stmt := Statement{
		SimulationBanner: "SIMULATION ONLY · ORG-1 · SYNTHETIC PEER LEDGER",
		RunID:            runID,
		Adapter:          adapter,
		PeerCode:         peerCode,
		StatementRef:     statementRef,
		Book:             book,
		Currency:         "EGP",
		CutoffDate:       cutoffDate,
		Lines:            make([]StatementLine, 0, len(matching)),
	}
	for idx, l := range matching {
		stmt.Lines = append(stmt.Lines, StatementLine{
			Seq:            idx + 1,
			ExternalRef:    l.ExternalRef,
			PeerRef:        l.PeerRef,
			Book:           l.Book,
			Currency:       l.Currency,
			AmountPiastres: l.AmountPiastres,
			Direction:      l.Direction,
			SettlementDate: l.SettlementDate,
		})
		if l.Direction == "OUTGOING" {
			stmt.OutgoingTotal += l.AmountPiastres
		} else {
			stmt.IncomingTotal += l.AmountPiastres
		}
	}
	stmt.NetSettlementDelta = stmt.IncomingTotal - stmt.OutgoingTotal

	digest, path, err := s.writeArtifactLocked(stmt)
	if err != nil {
		return Statement{}, "", err
	}
	stmt.StatementDigest = digest
	return stmt, path, nil
}

func (s *Store) loadRunPeerLines(runID, peerCode string) ([]JournalLine, error) {
	path := s.journalPath(runID, peerCode)
	data, err := os.ReadFile(path)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil, nil
		}
		return nil, err
	}
	var out []JournalLine
	for _, rawLine := range strings.Split(strings.TrimSpace(string(data)), "\n") {
		if strings.TrimSpace(rawLine) == "" {
			continue
		}
		var item JournalLine
		if err := json.Unmarshal([]byte(rawLine), &item); err != nil {
			return nil, fmt.Errorf("corrupted peer journal line: %w", err)
		}
		out = append(out, item)
	}
	return out, nil
}

func (s *Store) journalPath(runID, peerCode string) string {
	key := sha256.Sum256([]byte(runID + "|" + peerCode))
	return filepath.Join(s.RootDir, "journals", hex.EncodeToString(key[:])+".ndjson")
}

func validateLine(l JournalLine) error {
	if strings.TrimSpace(l.RunID) == "" || strings.TrimSpace(l.PeerCode) == "" ||
		strings.TrimSpace(l.SettlementRef) == "" || strings.TrimSpace(l.ExternalRef) == "" ||
		strings.TrimSpace(l.PeerRef) == "" {
		return fmt.Errorf("%w: runId, peerCode, settlementRef, externalRef and peerRef are required", ErrInvalidInput)
	}
	if !adapterPattern.MatchString(l.Adapter) {
		return fmt.Errorf("%w: %s", ErrUnsafeAdapter, l.Adapter)
	}
	if l.LineNo <= 0 {
		return fmt.Errorf("%w: lineNo must be positive", ErrInvalidInput)
	}
	if l.Book != "CONV" && l.Book != "ISL" {
		return fmt.Errorf("%w: book must be CONV or ISL", ErrInvalidInput)
	}
	if l.Currency != "EGP" {
		return fmt.Errorf("%w: currency must be EGP", ErrInvalidInput)
	}
	if l.AmountPiastres <= 0 {
		return fmt.Errorf("%w: amountPiastres must be positive", ErrInvalidInput)
	}
	if l.Direction != "OUTGOING" && l.Direction != "INCOMING" {
		return fmt.Errorf("%w: direction must be OUTGOING or INCOMING", ErrInvalidInput)
	}
	if !datePattern.MatchString(l.CutoffDate) || !datePattern.MatchString(l.SettlementDate) {
		return fmt.Errorf("%w: cutoffDate and settlementDate must be YYYY-MM-DD", ErrInvalidInput)
	}
	return nil
}
