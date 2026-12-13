package generator

import (
	"crypto/sha256"
	"encoding/binary"
	"math/bits"
)

// PRNG implements a deterministic, serializable Xoshiro256** generator seeded
// via domain-separated SHA-256 + SplitMix64. State is explicitly capturable in
// checkpoints so resume produces identical draws.
type PRNG struct {
	s     [4]uint64
	calls uint64
}

// NewPRNG creates a deterministic PRNG stream for the given seed and domain parts.
func NewPRNG(seed int64, domainParts ...string) *PRNG {
	h := sha256.New()
	h.Write([]byte("bank.prng.v1|"))
	var buf [8]byte
	binary.BigEndian.PutUint64(buf[:], uint64(seed))
	h.Write(buf[:])
	for _, part := range domainParts {
		h.Write([]byte("|"))
		h.Write([]byte(part))
	}
	sum := h.Sum(nil)

	// Expand SHA-256 digest through SplitMix64 to guarantee a non-zero initial state.
	sm := binary.BigEndian.Uint64(sum[0:8]) ^ binary.BigEndian.Uint64(sum[8:16]) ^
		binary.BigEndian.Uint64(sum[16:24]) ^ binary.BigEndian.Uint64(sum[24:32])
	var s [4]uint64
	for i := 0; i < 4; i++ {
		sm += 0x9e3779b97f4a7c15
		z := sm
		z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9
		z = (z ^ (z >> 27)) * 0x94d049bb133111eb
		s[i] = z ^ (z >> 31)
	}
	if s == [4]uint64{} {
		s[0] = 1
	}
	return &PRNG{s: s}
}

// PRNGFromState restores a PRNG from checkpoint state.
func PRNGFromState(st PRNGState) *PRNG {
	s := st.S
	if s == [4]uint64{} {
		s[0] = 1
	}
	return &PRNG{s: s, calls: st.Calls}
}

// State returns an immutable snapshot of the current PRNG state.
func (p *PRNG) State() PRNGState {
	return PRNGState{S: p.s, Calls: p.calls}
}

// Uint64 returns the next deterministic pseudo-random uint64.
func (p *PRNG) Uint64() uint64 {
	result := bits.RotateLeft64(p.s[1]*5, 7) * 9
	t := p.s[1] << 17

	p.s[2] ^= p.s[0]
	p.s[3] ^= p.s[1]
	p.s[1] ^= p.s[2]
	p.s[0] ^= p.s[3]

	p.s[2] ^= t
	p.s[3] = bits.RotateLeft64(p.s[3], 45)
	p.calls++
	return result
}

// Intn returns a uniform integer in [0, n) using rejection sampling to avoid modulo bias.
func (p *PRNG) Intn(n int) int {
	if n <= 1 {
		return 0
	}
	bound := uint64(n)
	limit := ^uint64(0) - (^uint64(0) % bound)
	for {
		v := p.Uint64()
		if v < limit {
			return int(v % bound)
		}
	}
}
