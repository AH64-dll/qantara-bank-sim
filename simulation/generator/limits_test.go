package generator

import (
	"errors"
	"testing"
)

func TestPartialLimitsCannotDiscardBudgets(t *testing.T) {
	raw, opening := loadF0Fixtures(t)
	for name, limits := range map[string]Limits{
		"branches":         {MaxBranches: 1},
		"actors":           {MaxActors: 4},
		"storage":          {MaxEstimatedBytes: 1},
		"negative":         {MaxCommandsCeiling: -1},
		"negative storage": {MaxEstimatedBytes: -1},
	} {
		t.Run(name, func(t *testing.T) {
			if _, _, _, err := Validate(raw, opening, limits); !errors.Is(err, ErrLimitExceeded) {
				t.Fatalf("expected budget rejection, got %v", err)
			}
		})
	}
	for name, value := range map[string]int{
		"maxCommands":    DefaultLimits().MaxCommandsCeiling + 1,
		"timeMultiplier": DefaultLimits().MaxTimeMultiplier + 1,
		"stopAfterDays":  DefaultLimits().MaxStopAfterDays + 1,
	} {
		t.Run(name, func(t *testing.T) {
			input := mutateManifest(t, raw, func(m map[string]any) { m[name] = value })
			limits := Limits{MaxCommandsCeiling: DefaultLimits().MaxCommandsCeiling + 1}
			if _, _, _, err := Validate(input, opening, limits); !errors.Is(err, ErrLimitExceeded) {
				t.Fatalf("engine ceiling bypass, got %v", err)
			}
		})
	}
	if _, _, _, err := Validate(raw, opening, Limits{MaxBranches: 2, MaxActors: 5, MaxCommandsCeiling: 100}); err != nil {
		t.Fatal(err)
	}
}
