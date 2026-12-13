package generator

import (
	"crypto/sha256"
	"encoding"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"hash"
)

// MarshalCanonicalCommand serializes a Command as a deterministic single-line JSON byte slice
// (without trailing newline). Go encodes struct fields in declaration order and sorts map keys.
func MarshalCanonicalCommand(cmd Command) ([]byte, error) {
	return json.Marshal(cmd)
}

// StreamDigestTracker tracks both the exact SHA-256 of the emitted NDJSON command stream
// (using crypto/sha256 binary state marshaling for seamless checkpoint/resume) and a
// cryptographic hash chain seeded with run metadata.
type StreamDigestTracker struct {
	streamHasher hash.Hash
	chainDigest  string
}

// NewStreamDigestTracker initializes a fresh tracker at ordinal 0.
func NewStreamDigestTracker(runID, manifestSHA256, openingSHA256 string) *StreamDigestTracker {
	h0 := sha256.New()
	h0.Write([]byte("bank.stream.v1|"))
	h0.Write([]byte(runID))
	h0.Write([]byte("|"))
	h0.Write([]byte(manifestSHA256))
	h0.Write([]byte("|"))
	h0.Write([]byte(openingSHA256))
	return &StreamDigestTracker{
		streamHasher: sha256.New(),
		chainDigest:  hex.EncodeToString(h0.Sum(nil)),
	}
}

// RestoreStreamDigestTracker restores a tracker from checkpoint state.
func RestoreStreamDigestTracker(streamHashStateHex, chainDigest string) (*StreamDigestTracker, error) {
	if !sha256HexPattern.MatchString(chainDigest) {
		return nil, fmt.Errorf("%w: invalid chainDigest format", ErrCheckpointCorrupted)
	}
	stateBytes, err := hex.DecodeString(streamHashStateHex)
	if err != nil {
		return nil, fmt.Errorf("%w: decode streamHashStateHex: %v", ErrCheckpointCorrupted, err)
	}
	h := sha256.New()
	unmarshaler, ok := h.(encoding.BinaryUnmarshaler)
	if !ok {
		return nil, fmt.Errorf("sha256 hash does not implement BinaryUnmarshaler")
	}
	if err := unmarshaler.UnmarshalBinary(stateBytes); err != nil {
		return nil, fmt.Errorf("%w: unmarshal sha256 state: %v", ErrCheckpointCorrupted, err)
	}
	return &StreamDigestTracker{
		streamHasher: h,
		chainDigest:  chainDigest,
	}, nil
}

// Append writes the canonical NDJSON line for cmd into the stream hasher and advances the hash chain.
func (t *StreamDigestTracker) Append(line []byte) {
	t.streamHasher.Write(line)
	t.streamHasher.Write([]byte("\n"))

	hc := sha256.New()
	hc.Write([]byte(t.chainDigest))
	hc.Write([]byte("\n"))
	hc.Write(line)
	t.chainDigest = hex.EncodeToString(hc.Sum(nil))
}

// StreamDigest returns the hex SHA-256 of the entire NDJSON stream emitted so far.
// Calling Sum does not mutate the underlying sha256 hasher state.
func (t *StreamDigestTracker) StreamDigest() string {
	return hex.EncodeToString(t.streamHasher.Sum(nil))
}

// ChainDigest returns the current hash chain digest.
func (t *StreamDigestTracker) ChainDigest() string {
	return t.chainDigest
}

// MarshalHashStateHex exports the internal sha256 state for checkpoint persistence.
func (t *StreamDigestTracker) MarshalHashStateHex() (string, error) {
	marshaler, ok := t.streamHasher.(encoding.BinaryMarshaler)
	if !ok {
		return "", fmt.Errorf("sha256 hash does not implement BinaryMarshaler")
	}
	b, err := marshaler.MarshalBinary()
	if err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

// ComputeCheckpointDigest computes the canonical SHA-256 integrity digest of a Checkpoint
// with CheckpointDigest cleared.
func ComputeCheckpointDigest(cp Checkpoint) (string, error) {
	cp.CheckpointDigest = ""
	raw, err := json.Marshal(cp)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:]), nil
}

// VerifyCheckpointIntegrity validates that a checkpoint's format and integrity digest match.
func VerifyCheckpointIntegrity(cp Checkpoint) error {
	if cp.Format != SupportedCheckpointFmt {
		return fmt.Errorf("%w: unsupported checkpoint format %q", ErrCheckpointCorrupted, cp.Format)
	}
	if !sha256HexPattern.MatchString(cp.CheckpointDigest) {
		return fmt.Errorf("%w: missing or malformed checkpointDigest", ErrCheckpointCorrupted)
	}
	expected, err := ComputeCheckpointDigest(cp)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrCheckpointCorrupted, err)
	}
	if cp.CheckpointDigest != expected {
		return fmt.Errorf("%w: digest mismatch (expected %s, got %s)", ErrCheckpointCorrupted, expected, cp.CheckpointDigest)
	}
	return nil
}
