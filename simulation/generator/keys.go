package generator

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"regexp"
	"strings"
)

// OpenAPIIdentifierPattern matches contracts/openapi.json identifier schema: ^[A-Za-z0-9._:-]{1,128}$
var OpenAPIIdentifierPattern = regexp.MustCompile(`^[A-Za-z0-9._:-]{1,128}$`)

// IsValidIdentifier reports whether s conforms to the API v1 identifier contract.
func IsValidIdentifier(s string) bool {
	return OpenAPIIdentifierPattern.MatchString(s)
}

func sha256HexPrefix(domain string, parts []string, hexLen int) string {
	h := sha256.New()
	h.Write([]byte(domain))
	for _, p := range parts {
		h.Write([]byte{0})
		h.Write([]byte(p))
	}
	full := hex.EncodeToString(h.Sum(nil))
	if hexLen > len(full) {
		hexLen = len(full)
	}
	return full[:hexLen]
}

// DeriveRunID returns a deterministic synthetic run identifier scoped to the manifest digest.
// If override is non-empty, it is returned directly (caller validates IsValidIdentifier).
func DeriveRunID(manifestSHA256, override string) string {
	if override != "" {
		return override
	}
	return "sim-" + manifestSHA256[:16]
}

// DeriveEventID creates a stable event identifier from run, scenario step, day, actor, and sequence.
func DeriveEventID(runID, step string, day int, actorID string, actorSeq uint64) string {
	tag := sha256HexPrefix("bank.event.v1", []string{
		runID, step, fmt.Sprintf("%d", day), actorID, fmt.Sprintf("%d", actorSeq),
	}, 20)
	return fmt.Sprintf("evt-%s-%s", sanitizeToken(step), tag)
}

// DeriveIdempotencyKey derives a stable API v1 Idempotency-Key from run, actor,
// operation, and event identity. It intentionally excludes retry count per SIMULATION.md.
func DeriveIdempotencyKey(runID, actorID, operation, eventID string) string {
	tag := sha256HexPrefix("bank.idem.v1", []string{runID, actorID, operation, eventID}, 24)
	return fmt.Sprintf("idem-%s-%s", sanitizeToken(operation), tag)
}

// DeriveClientInstructionID derives a stable business-intent clientInstructionId
// scoped to run, initiating actor, operation, and logical intent.
func DeriveClientInstructionID(runID, actorID, operation, intent string) string {
	tag := sha256HexPrefix("bank.intent.v1", []string{runID, actorID, operation, intent}, 20)
	return fmt.Sprintf("inst-%s-%s", sanitizeToken(operation), tag)
}

// DeriveEffectID derives a permanent economic effect ID independent of transport retry keys.
func DeriveEffectID(runID, operation, intent string) string {
	tag := sha256HexPrefix("bank.effect.v1", []string{runID, operation, intent}, 24)
	return fmt.Sprintf("eff-%s-%s", sanitizeToken(operation), tag)
}

// DeriveBankSnapshotRef produces a deterministic snapshot reference for checkpoint tracking.
func DeriveBankSnapshotRef(runID string, ordinal uint64, chainDigest string) string {
	tag := sha256HexPrefix("bank.snap.v1", []string{runID, fmt.Sprintf("%d", ordinal), chainDigest}, 16)
	return fmt.Sprintf("snap-%06d-%s", ordinal, tag)
}

func sanitizeToken(raw string) string {
	var b strings.Builder
	for i := 0; i < len(raw) && b.Len() < 16; i++ {
		c := raw[i]
		switch {
		case c >= 'A' && c <= 'Z':
			b.WriteByte(c + ('a' - 'A'))
		case (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'):
			b.WriteByte(c)
		case c == '_' || c == '-' || c == '.':
			b.WriteByte('-')
		}
	}
	if b.Len() == 0 {
		return "op"
	}
	return b.String()
}
