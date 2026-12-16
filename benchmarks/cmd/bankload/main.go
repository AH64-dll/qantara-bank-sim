package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"

	"bank/benchmarks/pkg/loadgen"
)

func main() {
	var (
		baseURL      = flag.String("base-url", "", "Target Qantara bank server URL (e.g. http://127.0.0.1:8080)")
		issuer       = flag.String("issuer", "", "Keycloak realm issuer URL")
		manifest     = flag.String("manifest", "", "Path to scale-manifest.json")
		rate         = flag.Float64("rate", 25, "Open-loop new write commands per second")
		duration     = flag.Duration("duration", 15*time.Second, "Sustained steady load duration")
		concurrency  = flag.Int("concurrency", 100, "Concurrent worker sessions")
		hotspots     = flag.Bool("hotspots", true, "Enable 50% primary-branch concentration & single-account contention")
		ssePairs     = flag.Int("sse-pairs", 4, "Concurrent EN/AR SSE customer pairs to monitor")
		satSteps     = flag.Int("saturation-steps", 0, "Number of +25% saturation step-up phases")
		recDuration  = flag.Duration("recovery-duration", 5*time.Second, "Post-saturation recovery baseline duration")
		faultDrill   = flag.Bool("fault-drill", false, "Execute commit-timeout FaultProxy dropped-response & retry drill")
		outReport    = flag.String("out-report", "capacity-report.json", "Output JSON report path")
		outEffects   = flag.String("out-effects", "acked-effects.ndjson", "Output NDJSON file of acknowledged effects")
		runTag       = flag.String("run-tag", "", "Unique idempotency prefix for this load run")
	)
	flag.Parse()

	if *baseURL == "" || *issuer == "" || *manifest == "" {
		fmt.Fprintln(os.Stderr, "Usage: bankload --base-url URL --issuer ISSUER --manifest scale-manifest.json [flags]")
		os.Exit(2)
	}

	cfg := loadgen.Config{
		BaseURL:          *baseURL,
		Issuer:           *issuer,
		ManifestPath:     *manifest,
		Rate:             *rate,
		Duration:         *duration,
		Concurrency:      *concurrency,
		Hotspots:         *hotspots,
		SsePairs:         *ssePairs,
		SaturationSteps:  *satSteps,
		RecoveryDuration: *recDuration,
		RunFaultDrill:    *faultDrill,
		OutReport:        *outReport,
		OutEffects:       *outEffects,
		RunTag:           *runTag,
	}

	runner, err := loadgen.NewRunner(cfg)
	if err != nil {
		fmt.Fprintf(os.Stderr, "bankload init error: %v\n", err)
		os.Exit(1)
	}
	defer runner.Close()

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	report, err := runner.Execute(ctx)
	if err != nil {
		fmt.Fprintf(os.Stderr, "bankload execution failed: %v\n", err)
		os.Exit(1)
	}

	if err := os.MkdirAll(filepath.Dir(*outReport), 0o700); err != nil {
		fmt.Fprintf(os.Stderr, "mkdir report dir: %v\n", err)
		os.Exit(1)
	}
	raw, _ := json.MarshalIndent(report, "", "  ")
	if err := os.WriteFile(*outReport, append(raw, '\n'), 0o600); err != nil {
		fmt.Fprintf(os.Stderr, "write report: %v\n", err)
		os.Exit(1)
	}

	fmt.Printf("BANKLOAD_OK scheduled=%d dispatched=%d rate=%.2f/s techErr=%d techFailRate=%.5f sseWithin2s=%.4f\n",
		report.ScheduledCommands,
		report.DispatchedCommands,
		report.AchievedCommandRate,
		report.WriteTechnicalErrors+report.ReadTechnicalErrors,
		report.TechnicalFailureRate,
		report.SSE.Within2sRatio,
	)
}
