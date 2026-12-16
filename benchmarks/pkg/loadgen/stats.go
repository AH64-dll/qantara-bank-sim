package loadgen

import (
	"math"
	"slices"
)

// ComputeLatencyStats computes exact nearest-rank p50, p95, p99, and max in milliseconds.
func ComputeLatencyStats(samplesMs []float64) LatencyStats {
	n := len(samplesMs)
	if n == 0 {
		return LatencyStats{}
	}
	sorted := make([]float64, n)
	copy(sorted, samplesMs)
	slices.Sort(sorted)
	return LatencyStats{
		Count: n,
		P50Ms: nearestRank(sorted, 0.50),
		P95Ms: nearestRank(sorted, 0.95),
		P99Ms: nearestRank(sorted, 0.99),
		MaxMs: round2(sorted[n-1]),
	}
}

func nearestRank(sorted []float64, q float64) float64 {
	n := len(sorted)
	if n == 0 {
		return 0
	}
	idx := int(math.Ceil(q*float64(n))) - 1
	if idx < 0 {
		idx = 0
	}
	if idx >= n {
		idx = n - 1
	}
	return round2(sorted[idx])
}

func round2(v float64) float64 {
	return math.Round(v*100.0) / 100.0
}
