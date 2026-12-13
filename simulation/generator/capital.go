package generator

import (
	"fmt"
	"strconv"
)

// CapitalAllocator enforces idempotent, single-allocation opening capital per simulation run.
// Capital is never multiplied by branch count, and repeated calls with the same run and
// opening digest return the original allocation without creating a duplicate economic effect.
type CapitalAllocator struct {
	allocations map[string]CapitalAllocation
}

// NewCapitalAllocator constructs an empty capital allocator.
func NewCapitalAllocator() *CapitalAllocator {
	return &CapitalAllocator{
		allocations: make(map[string]CapitalAllocation),
	}
}

// Allocate records the opening capital entries once for runID.
// Returns (allocation, created=true, nil) on the first allocation.
// Returns (existing, created=false, nil) on an idempotent retry with identical digest and total.
// Returns ErrCapitalConflict if runID was already allocated with different opening data.
func (c *CapitalAllocator) Allocate(runID, openingSHA256 string, entries []OpeningEntry) (CapitalAllocation, bool, error) {
	if runID == "" || !sha256HexPattern.MatchString(openingSHA256) || len(entries) == 0 {
		return CapitalAllocation{}, false, fmt.Errorf("%w: missing runId, openingSha256, or opening entries", ErrUnbalancedOpening)
	}

	var total int64
	copied := make([]OpeningEntry, len(entries))
	copy(copied, entries)
	for _, e := range entries {
		var amt int64
		var err error
		if e.Side != "" {
			if e.Side == "CREDIT" && e.Account == CapitalGLAccount {
				amt, err = ParsePositivePiastres(e.Piastres)
				if err != nil {
					return CapitalAllocation{}, false, fmt.Errorf("%w: %v", ErrUnbalancedOpening, err)
				}
			}
		} else if e.Credit == CapitalGLAccount {
			raw := e.Piastres
			if raw == "" {
				raw = e.CreditPiastres
			}
			amt, err = ParsePositivePiastres(raw)
			if err != nil {
				return CapitalAllocation{}, false, fmt.Errorf("%w: %v", ErrUnbalancedOpening, err)
			}
		}
		if amt > 0 {
			total, err = AddPiastres(total, amt)
			if err != nil {
				return CapitalAllocation{}, false, fmt.Errorf("%w: %v", ErrUnbalancedOpening, err)
			}
		}
	}
	if total <= 0 {
		return CapitalAllocation{}, false, fmt.Errorf("%w: no capital GL %s credit found", ErrFundingMismatch, CapitalGLAccount)
	}

	totalStr := strconv.FormatInt(total, 10)
	if existing, ok := c.allocations[runID]; ok {
		if existing.OpeningSHA256 == openingSHA256 && existing.TotalPiastres == totalStr {
			return existing, false, nil
		}
		return CapitalAllocation{}, false, fmt.Errorf(
			"%w: run %s already allocated capital (%s, %s piastres), cannot re-allocate (%s, %s piastres)",
			ErrCapitalConflict, runID, existing.OpeningSHA256, existing.TotalPiastres, openingSHA256, totalStr,
		)
	}

	intent := "opening-" + openingSHA256[:16]
	eventID := DeriveEventID(runID, "opening", 1, "actor-bootstrap-001", 1)
	alloc := CapitalAllocation{
		RunID:           runID,
		OpeningSHA256:   openingSHA256,
		IdempotencyKey:  DeriveIdempotencyKey(runID, "actor-bootstrap-001", "BOOTSTRAP_OPENING", eventID),
		EffectID:        DeriveEffectID(runID, "BOOTSTRAP_OPENING", intent),
		TotalPiastres:   totalStr,
		EntryCount:      len(copied),
		Entries:         copied,
		AllocationCount: 1,
	}
	c.allocations[runID] = alloc
	return alloc, true, nil
}

// Restore restores an already-committed capital allocation from a checkpoint so
// subsequent Allocate calls are idempotent no-ops.
func (c *CapitalAllocator) Restore(alloc CapitalAllocation) error {
	if alloc.RunID == "" || alloc.OpeningSHA256 == "" || alloc.TotalPiastres == "" {
		return fmt.Errorf("%w: incomplete capital allocation state", ErrCheckpointCorrupted)
	}
	if _, err := ParsePositivePiastres(alloc.TotalPiastres); err != nil {
		return fmt.Errorf("%w: invalid capital amount in checkpoint: %v", ErrCheckpointCorrupted, err)
	}
	alloc.AllocationCount = 1
	c.allocations[alloc.RunID] = alloc
	return nil
}

// AllocationCount returns 1 if capital has been allocated for runID, else 0.
func (c *CapitalAllocator) AllocationCount(runID string) int {
	if a, ok := c.allocations[runID]; ok {
		return a.AllocationCount
	}
	return 0
}
