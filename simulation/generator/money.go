package generator

import (
	"fmt"
	"math"
	"strconv"
)

// ParsePositivePiastres strictly parses a positive integer ASCII piastres string
// matching the OpenAPI Money.piastres contract (no leading zeros, no signs,
// no decimals, no whitespace, within signed int64 positive range).
func ParsePositivePiastres(raw string) (int64, error) {
	if len(raw) == 0 || len(raw) > 19 {
		return 0, fmt.Errorf("invalid piastres %q: must be 1..19 ASCII digits", raw)
	}
	if raw[0] < '1' || raw[0] > '9' {
		return 0, fmt.Errorf("invalid piastres %q: must be positive integer without leading zeros", raw)
	}
	for i := 0; i < len(raw); i++ {
		if raw[i] < '0' || raw[i] > '9' {
			return 0, fmt.Errorf("invalid piastres %q: non-ASCII-digit character", raw)
		}
	}
	val, err := strconv.ParseInt(raw, 10, 64)
	if err != nil || val <= 0 || strconv.FormatInt(val, 10) != raw {
		return 0, fmt.Errorf("invalid piastres %q: out of positive int64 range", raw)
	}
	return val, nil
}

// AddPiastres safely adds two non-negative int64 piastres values with overflow detection.
func AddPiastres(a, b int64) (int64, error) {
	if a < 0 || b < 0 {
		return 0, fmt.Errorf("negative piastres in addition: %d + %d", a, b)
	}
	if b > math.MaxInt64-a {
		return 0, fmt.Errorf("piastres overflow: %d + %d", a, b)
	}
	return a + b, nil
}
