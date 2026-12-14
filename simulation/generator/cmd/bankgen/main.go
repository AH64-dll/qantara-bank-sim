package main

import (
	"bytes"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"

	"bank/simulation/generator"
)

const usageText = `bankgen - Deterministic synthetic command generator for the Egyptian bank simulation (F4)

Usage:
  bankgen <command> [flags]

Commands:
  validate        Validate a run manifest and opening fixture (policy/version, roles, balance, funding, limits, EG02)
  generate        Generate deterministic ordered synthetic NDJSON commands and optional checkpoint/summary
  resume          Resume generation from a saved checkpoint and preserve stream digest continuity
  inspect-actors  Emit deterministic synthetic actors for a validated manifest
  help            Show this usage message

Examples:
  bankgen validate -manifest contracts/examples/manifest.json -opening contracts/examples/opening.json
  bankgen generate -manifest contracts/examples/manifest.json -opening contracts/examples/opening.json -out stream.ndjson -summary summary.json
  bankgen generate -manifest contracts/examples/manifest.json -opening contracts/examples/opening.json -stop-at-ordinal 3 -out prefix.ndjson -checkpoint-out cp.json
  bankgen resume   -manifest contracts/examples/manifest.json -opening contracts/examples/opening.json -checkpoint cp.json -out suffix.ndjson -summary resume-summary.json
  bankgen inspect-actors -manifest contracts/examples/manifest.json -opening contracts/examples/opening.json
`

func main() {
	os.Exit(run(os.Args[1:], os.Stdout, os.Stderr))
}

func run(args []string, stdout, stderr io.Writer) int {
	if len(args) == 0 {
		fmt.Fprint(stderr, usageText)
		return 2
	}
	switch args[0] {
	case "validate":
		return runValidate(args[1:], stdout, stderr)
	case "generate":
		return runGenerate(args[1:], stdout, stderr)
	case "resume":
		return runResume(args[1:], stdout, stderr)
	case "inspect-actors":
		return runInspectActors(args[1:], stdout, stderr)
	case "help", "-h", "--help":
		fmt.Fprint(stdout, usageText)
		return 0
	default:
		fmt.Fprintf(stderr, "unknown command %q\n\n%s", args[0], usageText)
		return 2
	}
}

func runValidate(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("validate", flag.ContinueOnError)
	fs.SetOutput(stderr)
	manifestPath := fs.String("manifest", "", "path to bank.run.v1 manifest JSON (required)")
	openingPath := fs.String("opening", "", "path to opening fixture JSON (required)")
	maxCommandsCeiling := fs.Int("max-commands-ceiling", generator.DefaultLimits().MaxCommandsCeiling, "strict upper ceiling for maxCommands")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if *manifestPath == "" || *openingPath == "" {
		fmt.Fprintln(stderr, "validate requires -manifest and -opening")
		return 2
	}
	manifestRaw, openingRaw, err := readInputs(*manifestPath, *openingPath)
	if err != nil {
		fmt.Fprintf(stderr, "error: %v\n", err)
		return 1
	}
	limits := generator.DefaultLimits()
	if *maxCommandsCeiling <= 0 || *maxCommandsCeiling > limits.MaxCommandsCeiling {
		fmt.Fprintln(stderr, "max-commands-ceiling must be positive and within the engine limit")
		return 2
	}
	limits.MaxCommandsCeiling = *maxCommandsCeiling
	_, _, report, err := generator.Validate(manifestRaw, openingRaw, limits)
	if err != nil {
		fmt.Fprintf(stderr, "validation failed: %v\n", err)
		return 1
	}
	if err := writeJSON(stdout, report); err != nil {
		fmt.Fprintf(stderr, "error writing report: %v\n", err)
		return 1
	}
	return 0
}

func runGenerate(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("generate", flag.ContinueOnError)
	fs.SetOutput(stderr)
	manifestPath := fs.String("manifest", "", "path to bank.run.v1 manifest JSON (required)")
	openingPath := fs.String("opening", "", "path to opening fixture JSON (required)")
	dayPlan := fs.Bool("day-plan", false, "emit only the complete two-branch payroll API v1.1 plan to stdout")
	outPath := fs.String("out", "", "path to write NDJSON command stream (default: stdout)")
	summaryPath := fs.String("summary", "", "optional path to write run summary JSON")
	checkpointOut := fs.String("checkpoint-out", "", "optional path to write checkpoint JSON")
	runID := fs.String("run-id", "", "optional explicit synthetic run ID")
	stopAt := fs.Uint64("stop-at-ordinal", 0, "optional ordinal to stop at (0 = full stream)")
	maxCommandsCeiling := fs.Int("max-commands-ceiling", generator.DefaultLimits().MaxCommandsCeiling, "strict upper ceiling for maxCommands")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if *manifestPath == "" || *openingPath == "" {
		fmt.Fprintln(stderr, "generate requires -manifest and -opening")
		return 2
	}
	if *dayPlan && (*outPath != "" || *summaryPath != "" || *checkpointOut != "" || *stopAt != 0) {
		fmt.Fprintln(stderr, "-day-plan requires a complete run and stdout only")
		return 2
	}
	manifestRaw, openingRaw, err := readInputs(*manifestPath, *openingPath)
	if err != nil {
		fmt.Fprintf(stderr, "error: %v\n", err)
		return 1
	}
	limits := generator.DefaultLimits()
	if *maxCommandsCeiling <= 0 || *maxCommandsCeiling > limits.MaxCommandsCeiling {
		fmt.Fprintln(stderr, "max-commands-ceiling must be positive and within the engine limit")
		return 2
	}
	limits.MaxCommandsCeiling = *maxCommandsCeiling
	res, err := generator.Generate(manifestRaw, openingRaw, generator.Options{
		Limits:        limits,
		RunID:         *runID,
		StopAtOrdinal: *stopAt,
	})
	if err != nil {
		fmt.Fprintf(stderr, "generate failed: %v\n", err)
		return 1
	}
	if *dayPlan {
		plan, err := generator.PayrollDay(res)
		if err == nil {
			err = writeJSON(stdout, plan)
		}
		if err != nil {
			fmt.Fprintln(stderr, "day plan failed:", err)
			return 1
		}
		return 0
	}
	if err := writeRunOutputs(res, *outPath, *summaryPath, *checkpointOut, stdout); err != nil {
		fmt.Fprintf(stderr, "error writing output: %v\n", err)
		return 1
	}
	return 0
}

func runResume(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("resume", flag.ContinueOnError)
	fs.SetOutput(stderr)
	manifestPath := fs.String("manifest", "", "path to bank.run.v1 manifest JSON (required)")
	openingPath := fs.String("opening", "", "path to opening fixture JSON (required)")
	checkpointPath := fs.String("checkpoint", "", "path to saved checkpoint JSON (required)")
	outPath := fs.String("out", "", "path to write resumed NDJSON command stream (default: stdout)")
	summaryPath := fs.String("summary", "", "optional path to write resumed run summary JSON")
	checkpointOut := fs.String("checkpoint-out", "", "optional path to write updated checkpoint JSON")
	runID := fs.String("run-id", "", "optional explicit synthetic run ID matching checkpoint")
	stopAt := fs.Uint64("stop-at-ordinal", 0, "optional ordinal to stop at (0 = run to completion)")
	maxCommandsCeiling := fs.Int("max-commands-ceiling", generator.DefaultLimits().MaxCommandsCeiling, "strict upper ceiling for maxCommands")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if *manifestPath == "" || *openingPath == "" || *checkpointPath == "" {
		fmt.Fprintln(stderr, "resume requires -manifest, -opening, and -checkpoint")
		return 2
	}
	manifestRaw, openingRaw, err := readInputs(*manifestPath, *openingPath)
	if err != nil {
		fmt.Fprintf(stderr, "error: %v\n", err)
		return 1
	}
	cpRaw, err := os.ReadFile(*checkpointPath)
	if err != nil {
		fmt.Fprintf(stderr, "error reading checkpoint: %v\n", err)
		return 1
	}
	cp, err := generator.ParseCheckpoint(cpRaw)
	if err != nil {
		fmt.Fprintln(stderr, "expected exactly one checkpoint JSON object:", err)
		return 1
	}

	limits := generator.DefaultLimits()
	if *maxCommandsCeiling <= 0 || *maxCommandsCeiling > limits.MaxCommandsCeiling {
		fmt.Fprintln(stderr, "max-commands-ceiling must be positive and within the engine limit")
		return 2
	}
	limits.MaxCommandsCeiling = *maxCommandsCeiling
	res, err := generator.Resume(manifestRaw, openingRaw, cp, generator.Options{
		Limits:        limits,
		RunID:         *runID,
		StopAtOrdinal: *stopAt,
	})
	if err != nil {
		fmt.Fprintf(stderr, "resume failed: %v\n", err)
		return 1
	}
	if err := writeRunOutputs(res, *outPath, *summaryPath, *checkpointOut, stdout); err != nil {
		fmt.Fprintf(stderr, "error writing output: %v\n", err)
		return 1
	}
	return 0
}

func runInspectActors(args []string, stdout, stderr io.Writer) int {
	fs := flag.NewFlagSet("inspect-actors", flag.ContinueOnError)
	fs.SetOutput(stderr)
	manifestPath := fs.String("manifest", "", "path to bank.run.v1 manifest JSON (required)")
	openingPath := fs.String("opening", "", "path to opening fixture JSON (required)")
	runID := fs.String("run-id", "", "optional explicit synthetic run ID")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if *manifestPath == "" || *openingPath == "" {
		fmt.Fprintln(stderr, "inspect-actors requires -manifest and -opening")
		return 2
	}
	manifestRaw, openingRaw, err := readInputs(*manifestPath, *openingPath)
	if err != nil {
		fmt.Fprintf(stderr, "error: %v\n", err)
		return 1
	}
	m, _, report, err := generator.Validate(manifestRaw, openingRaw, generator.DefaultLimits())
	if err != nil {
		fmt.Fprintf(stderr, "validation failed: %v\n", err)
		return 1
	}
	id := report.RunID
	if *runID != "" {
		if !generator.IsValidIdentifier(*runID) {
			fmt.Fprintf(stderr, "invalid run-id %q\n", *runID)
			return 1
		}
		id = *runID
	}
	actors := generator.GenerateActors(&m, id)
	if err := writeJSON(stdout, actors); err != nil {
		fmt.Fprintf(stderr, "error writing actors: %v\n", err)
		return 1
	}
	return 0
}

func readInputs(manifestPath, openingPath string) ([]byte, []byte, error) {
	manifestRaw, err := os.ReadFile(manifestPath)
	if err != nil {
		return nil, nil, fmt.Errorf("read manifest %s: %w", manifestPath, err)
	}
	openingRaw, err := os.ReadFile(openingPath)
	if err != nil {
		return nil, nil, fmt.Errorf("read opening %s: %w", openingPath, err)
	}
	return manifestRaw, openingRaw, nil
}

func writeRunOutputs(res *generator.RunResult, outPath, summaryPath, checkpointOut string, stdout io.Writer) error {
	var buf bytes.Buffer
	for _, cmd := range res.Commands {
		line, err := generator.MarshalCanonicalCommand(cmd)
		if err != nil {
			return err
		}
		buf.Write(line)
		buf.WriteByte('\n')
	}

	if outPath != "" {
		if err := writeFileAtomically(outPath, buf.Bytes()); err != nil {
			return err
		}
	} else {
		if _, err := stdout.Write(buf.Bytes()); err != nil {
			return err
		}
	}

	if checkpointOut != "" && res.Checkpoint != nil {
		b, err := json.MarshalIndent(res.Checkpoint, "", "  ")
		if err != nil {
			return err
		}
		b = append(b, '\n')
		if err := writeFileAtomically(checkpointOut, b); err != nil {
			return err
		}
	}

	if summaryPath != "" {
		b, err := json.MarshalIndent(res, "", "  ")
		if err != nil {
			return err
		}
		b = append(b, '\n')
		if err := writeFileAtomically(summaryPath, b); err != nil {
			return err
		}
	}
	return nil
}

func writeJSON(w io.Writer, v any) error {
	enc := json.NewEncoder(w)
	enc.SetIndent("", "  ")
	return enc.Encode(v)
}

func writeFileAtomically(path string, data []byte) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	return os.WriteFile(path, data, 0o644)
}
