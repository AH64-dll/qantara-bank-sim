package generator

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"sort"
	"strconv"
	"time"

	v1 "bank/contracts/generated/go"
)

// Options configures Generate and Resume execution.
type Options struct {
	Limits        Limits
	RunID         string
	StopAtOrdinal uint64
}

// Generate validates the manifest and opening data, plans the deterministic ordered
// command stream, allocates opening capital once, and emits commands up to StopAtOrdinal
// (or the full stream if StopAtOrdinal == 0).
func Generate(manifestRaw, openingRaw []byte, opts Options) (*RunResult, error) {
	m, entries, report, err := Validate(manifestRaw, openingRaw, opts.Limits)
	if err != nil {
		return nil, err
	}

	runID := report.RunID
	if opts.RunID != "" {
		if !IsValidIdentifier(opts.RunID) {
			return nil, fmt.Errorf("%w: runId %q does not match API v1 identifier pattern", ErrInvalidManifest, opts.RunID)
		}
		runID = opts.RunID
	}

	actors := GenerateActors(&m, runID)
	allocator := NewCapitalAllocator()
	planned, rngStates, err := planCommands(&m, entries, runID, report.OpeningSHA256, actors, allocator)
	if err != nil {
		return nil, err
	}

	totalPlanned := uint64(len(planned))
	if int(totalPlanned) > *m.MaxCommands {
		return nil, fmt.Errorf("%w: planned %d commands exceeds strict maxCommands %d", ErrLimitExceeded, totalPlanned, *m.MaxCommands)
	}

	endOrdinal := totalPlanned
	if opts.StopAtOrdinal > 0 {
		if opts.StopAtOrdinal > totalPlanned {
			return nil, fmt.Errorf("%w: stopAtOrdinal %d exceeds totalPlanned %d", ErrInvalidOrdinal, opts.StopAtOrdinal, totalPlanned)
		}
		endOrdinal = opts.StopAtOrdinal
	}

	tracker := NewStreamDigestTracker(runID, report.ManifestSHA256, report.OpeningSHA256)
	segHasher := sha256.New()
	actorSeqs := make(map[string]uint64)
	var obligations []Obligation
	capitalAllocated := false
	capitalKey := ""
	capitalEffectID := ""
	capitalPiastres := report.FundingPiastres
	capitalEmitCount := 0

	emitted := make([]Command, 0, endOrdinal)
	for i := uint64(0); i < endOrdinal; i++ {
		cmd := planned[i]
		line, err := MarshalCanonicalCommand(cmd)
		if err != nil {
			return nil, fmt.Errorf("marshal command ordinal %d: %w", cmd.Ordinal, err)
		}
		tracker.Append(line)
		segHasher.Write(line)
		segHasher.Write([]byte("\n"))
		actorSeqs[cmd.ActorID] = cmd.ActorSequence
		obligations = applyObligations(obligations, cmd)
		if cmd.Operation == "BOOTSTRAP_OPENING" {
			capitalAllocated = true
			capitalKey = cmd.IdempotencyKey
			capitalEffectID = cmd.EffectID
			capitalPiastres = cmd.AmountPiastres
			capitalEmitCount++
		}
		emitted = append(emitted, cmd)
	}

	cp, err := buildCheckpoint(
		&m, runID, report.ManifestSHA256, report.OpeningSHA256,
		endOrdinal, totalPlanned,
		capitalAllocated, capitalKey, capitalEffectID, capitalPiastres,
		actorSeqs, rngStates, obligations, tracker,
	)
	if err != nil {
		return nil, err
	}

	startOrd := uint64(0)
	if len(emitted) > 0 {
		startOrd = 1
	}

	return &RunResult{
		RunID:                  runID,
		ManifestSHA256:         report.ManifestSHA256,
		OpeningSHA256:          report.OpeningSHA256,
		Engine:                 m.Engine,
		Policy:                 m.Policy,
		Chart:                  m.Chart,
		Scenario:               m.Scenario,
		Seed:                   *m.Seed,
		StartOrdinal:           startOrd,
		EndOrdinal:             endOrdinal,
		TotalPlanned:           totalPlanned,
		EmittedCount:           len(emitted),
		Completed:              endOrdinal == totalPlanned,
		StreamDigest:           tracker.StreamDigest(),
		SegmentDigest:          hex.EncodeToString(segHasher.Sum(nil)),
		ChainDigest:            tracker.ChainDigest(),
		CapitalAllocationCount: capitalEmitCount,
		CapitalPiastres:        capitalPiastres,
		CapitalAssessment:      report.CapitalAssessment,
		OpenObligations:        obligations,
		Actors:                 actors,
		Commands:               emitted,
		Checkpoint:             &cp,
	}, nil
}

// Resume validates a saved Checkpoint against the manifest and opening data,
// restores digest and capital allocation state, and emits remaining commands from
// checkpoint.Ordinal+1 up to StopAtOrdinal (or completion) with exact stream digest continuity.
func Resume(manifestRaw, openingRaw []byte, cp Checkpoint, opts Options) (*RunResult, error) {
	if err := VerifyCheckpointIntegrity(cp); err != nil {
		return nil, err
	}

	m, entries, report, err := Validate(manifestRaw, openingRaw, opts.Limits)
	if err != nil {
		return nil, err
	}

	runID := report.RunID
	if opts.RunID != "" {
		if !IsValidIdentifier(opts.RunID) {
			return nil, fmt.Errorf("%w: runId %q does not match API v1 identifier pattern", ErrInvalidManifest, opts.RunID)
		}
		runID = opts.RunID
	}

	// Strictly match checkpoint identity against manifest & opening.
	if cp.Engine != m.Engine || cp.Policy != m.Policy || cp.Chart != m.Chart || cp.Scenario != m.Scenario {
		return nil, fmt.Errorf(
			"%w: version/policy mismatch (checkpoint=%s/%s/%s/%s, manifest=%s/%s/%s/%s)",
			ErrCheckpointMismatch, cp.Engine, cp.Policy, cp.Chart, cp.Scenario,
			m.Engine, m.Policy, m.Chart, m.Scenario,
		)
	}
	if cp.ManifestSHA256 != report.ManifestSHA256 {
		return nil, fmt.Errorf("%w: manifestSha256 mismatch (checkpoint=%s, actual=%s)", ErrCheckpointMismatch, cp.ManifestSHA256, report.ManifestSHA256)
	}
	if cp.OpeningSHA256 != report.OpeningSHA256 {
		return nil, fmt.Errorf("%w: openingSha256 mismatch (checkpoint=%s, actual=%s)", ErrCheckpointMismatch, cp.OpeningSHA256, report.OpeningSHA256)
	}
	if cp.Seed != *m.Seed {
		return nil, fmt.Errorf("%w: seed mismatch (checkpoint=%d, manifest=%d)", ErrCheckpointMismatch, cp.Seed, *m.Seed)
	}
	if cp.RunID != runID {
		return nil, fmt.Errorf("%w: runId mismatch (checkpoint=%s, expected=%s)", ErrCheckpointMismatch, cp.RunID, runID)
	}

	tracker, err := RestoreStreamDigestTracker(cp.StreamHashStateHex, cp.ChainDigest)
	if err != nil {
		return nil, err
	}
	if tracker.StreamDigest() != cp.PrefixStreamDigest {
		return nil, fmt.Errorf(
			"%w: restored sha256 state digest %s != prefixStreamDigest %s",
			ErrCheckpointCorrupted, tracker.StreamDigest(), cp.PrefixStreamDigest,
		)
	}

	actors := GenerateActors(&m, runID)
	allocator := NewCapitalAllocator()
	planned, rngStates, err := planCommands(&m, entries, runID, report.OpeningSHA256, actors, allocator)
	if err != nil {
		return nil, err
	}

	totalPlanned := uint64(len(planned))
	if cp.TotalPlanned != totalPlanned {
		return nil, fmt.Errorf("%w: totalPlanned mismatch (checkpoint=%d, current=%d)", ErrCheckpointMismatch, cp.TotalPlanned, totalPlanned)
	}
	if cp.Ordinal == 0 || cp.Ordinal > totalPlanned {
		return nil, fmt.Errorf("%w: checkpoint ordinal %d outside 1..%d", ErrInvalidOrdinal, cp.Ordinal, totalPlanned)
	}

	// A checksum detects corruption but cannot establish that the saved state
	// actually belongs to this command prefix. Reconstruct it without dispatch.
	prefix := NewStreamDigestTracker(runID, report.ManifestSHA256, report.OpeningSHA256)
	sequences := make(map[string]uint64)
	var pending []Obligation
	for _, command := range planned[:cp.Ordinal] {
		line, err := MarshalCanonicalCommand(command)
		if err != nil {
			return nil, err
		}
		prefix.Append(line)
		sequences[command.ActorID] = command.ActorSequence
		pending = applyObligations(pending, command)
	}
	opening := planned[0]
	expected, err := buildCheckpoint(&m, runID, report.ManifestSHA256, report.OpeningSHA256,
		cp.Ordinal, totalPlanned, true, opening.IdempotencyKey, opening.EffectID,
		report.FundingPiastres, sequences, rngStates, pending, prefix)
	if err != nil {
		return nil, err
	}
	if cp.CheckpointDigest != expected.CheckpointDigest {
		return nil, fmt.Errorf("%w: checkpoint differs from deterministic prefix", ErrCheckpointMismatch)
	}

	endOrdinal := totalPlanned
	if opts.StopAtOrdinal > 0 {
		if opts.StopAtOrdinal < cp.Ordinal || opts.StopAtOrdinal > totalPlanned {
			return nil, fmt.Errorf(
				"%w: stopAtOrdinal %d must be within [%d, %d]",
				ErrInvalidOrdinal, opts.StopAtOrdinal, cp.Ordinal, totalPlanned,
			)
		}
		endOrdinal = opts.StopAtOrdinal
	}

	// Restore capital allocator state if capital was already allocated before pause.
	resumeAllocator := NewCapitalAllocator()
	capitalAllocated := cp.CapitalAllocated
	capitalKey := cp.CapitalAllocationKey
	capitalEffectID := cp.CapitalEffectID
	capitalPiastres := cp.CapitalPiastres
	if capitalPiastres == "" {
		capitalPiastres = report.FundingPiastres
	}
	if cp.CapitalAllocated {
		if err := resumeAllocator.Restore(CapitalAllocation{
			RunID:          runID,
			OpeningSHA256:  report.OpeningSHA256,
			IdempotencyKey: cp.CapitalAllocationKey,
			EffectID:       cp.CapitalEffectID,
			TotalPiastres:  capitalPiastres,
			EntryCount:     len(entries),
			Entries:        entries,
		}); err != nil {
			return nil, err
		}
	}

	actorSeqs := make(map[string]uint64, len(cp.ActorSequences))
	for k, v := range cp.ActorSequences {
		actorSeqs[k] = v
	}
	obligations := make([]Obligation, len(cp.OpenObligations))
	copy(obligations, cp.OpenObligations)

	segHasher := sha256.New()
	emitted := make([]Command, 0, endOrdinal-cp.Ordinal)
	for i := cp.Ordinal; i < endOrdinal; i++ {
		cmd := planned[i]
		if cmd.Operation == "BOOTSTRAP_OPENING" {
			_, created, err := resumeAllocator.Allocate(runID, report.OpeningSHA256, entries)
			if err != nil {
				return nil, err
			}
			if !created {
				return nil, fmt.Errorf("%w: opening capital already allocated before ordinal %d", ErrCapitalConflict, cmd.Ordinal)
			}
			capitalAllocated = true
			capitalKey = cmd.IdempotencyKey
			capitalEffectID = cmd.EffectID
			capitalPiastres = cmd.AmountPiastres
		}
		line, err := MarshalCanonicalCommand(cmd)
		if err != nil {
			return nil, fmt.Errorf("marshal command ordinal %d: %w", cmd.Ordinal, err)
		}
		tracker.Append(line)
		segHasher.Write(line)
		segHasher.Write([]byte("\n"))
		actorSeqs[cmd.ActorID] = cmd.ActorSequence
		obligations = applyObligations(obligations, cmd)
		emitted = append(emitted, cmd)
	}

	nextCP, err := buildCheckpoint(
		&m, runID, report.ManifestSHA256, report.OpeningSHA256,
		endOrdinal, totalPlanned,
		capitalAllocated, capitalKey, capitalEffectID, capitalPiastres,
		actorSeqs, rngStates, obligations, tracker,
	)
	if err != nil {
		return nil, err
	}

	startOrd := cp.Ordinal
	if len(emitted) > 0 {
		startOrd = cp.Ordinal + 1
	}

	return &RunResult{
		RunID:                  runID,
		ManifestSHA256:         report.ManifestSHA256,
		OpeningSHA256:          report.OpeningSHA256,
		Engine:                 m.Engine,
		Policy:                 m.Policy,
		Chart:                  m.Chart,
		Scenario:               m.Scenario,
		Seed:                   *m.Seed,
		StartOrdinal:           startOrd,
		EndOrdinal:             endOrdinal,
		TotalPlanned:           totalPlanned,
		EmittedCount:           len(emitted),
		Completed:              endOrdinal == totalPlanned,
		StreamDigest:           tracker.StreamDigest(),
		SegmentDigest:          hex.EncodeToString(segHasher.Sum(nil)),
		ChainDigest:            tracker.ChainDigest(),
		CapitalAllocationCount: resumeAllocator.AllocationCount(runID),
		CapitalPiastres:        capitalPiastres,
		CapitalAssessment:      report.CapitalAssessment,
		OpenObligations:        obligations,
		Actors:                 actors,
		Commands:               emitted,
		Checkpoint:             &nextCP,
	}, nil
}

func buildCheckpoint(
	m *Manifest,
	runID, manifestSHA, openingSHA string,
	ordinal, totalPlanned uint64,
	capitalAllocated bool,
	capitalKey, capitalEffectID, capitalPiastres string,
	actorSeqs map[string]uint64,
	rngStates map[string]PRNGState,
	obligations []Obligation,
	tracker *StreamDigestTracker,
) (Checkpoint, error) {
	hashStateHex, err := tracker.MarshalHashStateHex()
	if err != nil {
		return Checkpoint{}, err
	}
	seqCopy := make(map[string]uint64, len(actorSeqs))
	for k, v := range actorSeqs {
		seqCopy[k] = v
	}
	rngCopy := make(map[string]PRNGState, len(rngStates))
	for k, v := range rngStates {
		rngCopy[k] = v
	}
	obCopy := make([]Obligation, len(obligations))
	copy(obCopy, obligations)

	chain := tracker.ChainDigest()
	cp := Checkpoint{
		Format:               SupportedCheckpointFmt,
		Engine:               m.Engine,
		Policy:               m.Policy,
		Chart:                m.Chart,
		Scenario:             m.Scenario,
		RunID:                runID,
		ManifestSHA256:       manifestSHA,
		OpeningSHA256:        openingSHA,
		Seed:                 *m.Seed,
		Ordinal:              ordinal,
		TotalPlanned:         totalPlanned,
		CapitalAllocated:     capitalAllocated,
		CapitalAllocationKey: capitalKey,
		CapitalEffectID:      capitalEffectID,
		CapitalPiastres:      capitalPiastres,
		ActorSequences:       seqCopy,
		RNGStates:            rngCopy,
		OpenObligations:      obCopy,
		BankSnapshotRef:      DeriveBankSnapshotRef(runID, ordinal, chain),
		StreamHashStateHex:   hashStateHex,
		PrefixStreamDigest:   tracker.StreamDigest(),
		ChainDigest:          chain,
	}
	digest, err := ComputeCheckpointDigest(cp)
	if err != nil {
		return Checkpoint{}, err
	}
	cp.CheckpointDigest = digest
	return cp, nil
}

func applyObligations(existing []Obligation, cmd Command) []Obligation {
	out := make([]Obligation, len(existing))
	copy(out, existing)
	switch cmd.Operation {
	case "SUBMIT_PAYROLL":
		out = append(out, Obligation{
			ID:             cmd.ClientInstructionID,
			Kind:           "PENDING_APPROVAL",
			ActorID:        cmd.ActorID,
			AmountPiastres: cmd.AmountPiastres,
			CreatedOrdinal: cmd.Ordinal,
		})
	case "APPROVE_PAYROLL":
		if cmd.ExpectedOutcome == "POSTED" {
			filtered := out[:0]
			for _, ob := range out {
				if ob.ID == cmd.ClientInstructionID && ob.Kind == "PENDING_APPROVAL" {
					continue
				}
				filtered = append(filtered, ob)
			}
			out = filtered
		}
	case "CASH_COUNT_SHORTAGE":
		out = append(out, Obligation{
			ID:             cmd.EventID,
			Kind:           "CASH_SHORTAGE_REVIEW",
			ActorID:        cmd.ActorID,
			AmountPiastres: cmd.AmountPiastres,
			CreatedOrdinal: cmd.Ordinal,
		})
	case "DELAYED_SETTLEMENT":
		out = append(out, Obligation{
			ID:             cmd.EventID,
			Kind:           "PENDING_SETTLEMENT",
			ActorID:        cmd.ActorID,
			AmountPiastres: cmd.AmountPiastres,
			CreatedOrdinal: cmd.Ordinal,
		})
	case "MISSED_SALARY":
		out = append(out, Obligation{
			ID:             cmd.EventID,
			Kind:           "MISSED_SALARY_ARREARS",
			ActorID:        cmd.ActorID,
			AmountPiastres: cmd.AmountPiastres,
			CreatedOrdinal: cmd.Ordinal,
		})
	case "FUNDING_DISRUPTION":
		out = append(out, Obligation{
			ID:             cmd.EventID,
			Kind:           "RECOVERY_ACTION_REQUIRED",
			ActorID:        cmd.ActorID,
			AmountPiastres: cmd.AmountPiastres,
			CreatedOrdinal: cmd.Ordinal,
		})
	}
	return out
}

type scheduledItem struct {
	instant time.Time
	cmd     Command
}

func planCommands(
	m *Manifest,
	openingEntries []OpeningEntry,
	runID, openingSHA string,
	actors []Actor,
	allocator *CapitalAllocator,
) ([]Command, map[string]PRNGState, error) {
	loc, err := time.LoadLocation(m.Calendar)
	if err != nil {
		return nil, nil, err
	}
	startDate, err := time.Parse("2006-01-02", m.StartDate)
	if err != nil {
		return nil, nil, err
	}

	// Deterministic per-scenario and per-actor PRNGs.
	scenarioRNG := NewPRNG(*m.Seed, m.Format, m.Engine, m.Policy, m.Scenario, "scenario")
	actorRNGs := make(map[string]*PRNG, len(actors))
	for _, a := range actors {
		actorRNGs[a.ActorID] = NewPRNG(*m.Seed, m.Format, m.Engine, m.Policy, m.Scenario, "actor", a.ActorID)
	}

	bootstrapActor, _ := findActorByRoleAndBranch(actors, "BOOTSTRAP", "")
	financeActor, _ := findActorByRoleAndBranch(actors, "FINANCE_CONTROLLER", "")
	preparer, _ := findActorByRoleAndBranch(actors, "PREPARER", "")
	signatory, _ := findActorByRoleAndBranch(actors, "SIGNATORY", "")
	employee, _ := findActorByRoleAndBranch(actors, "EMPLOYEE", "")
	tellerA, okA := findActorByRoleAndBranch(actors, "TELLER", "A")
	if !okA {
		tellerA, _ = findActorByRoleAndBranch(actors, "TELLER", "")
	}
	tellerB, okB := findActorByRoleAndBranch(actors, "TELLER", "B")
	if !okB {
		tellerB = tellerA
	}

	primaryBook := m.Books[0]
	seq := make(map[string]uint64)
	nextSeq := func(actorID string) uint64 {
		seq[actorID]++
		return seq[actorID]
	}

	var items []scheduledItem
	for day := 1; day <= *m.StopAfterDays; day++ {
		bizDate := startDate.AddDate(0, 0, day-1)
		bizDateStr := bizDate.Format("2006-01-02")
		atCairo := func(hour, minute, second int) time.Time {
			return time.Date(bizDate.Year(), bizDate.Month(), bizDate.Day(), hour, minute, second, 0, loc).UTC()
		}

		// Track per-day causal references.
		var submitEventID, approveEventID, payrollInstID, payrollEffectID, approveIdemKey string

		for _, step := range m.Timeline {
			switch step {
			case "opening":
				// Allocate opening capital strictly ONCE on Day 1, never repeated across days or branches.
				if day > 1 {
					continue
				}
				alloc, created, err := allocator.Allocate(runID, openingSHA, openingEntries)
				if err != nil {
					return nil, nil, err
				}
				if !created {
					continue
				}
				aSeq := nextSeq(bootstrapActor.ActorID)
				evID := DeriveEventID(runID, "opening", day, bootstrapActor.ActorID, aSeq)
				inst := atCairo(8, 0, 0)
				legs := openingEntriesToLegs(openingEntries)
				openBranch := openingEntries[0].Branch
				openBook := openingEntries[0].Book
				payloadBytes, err := json.Marshal(map[string]any{
					"openingSha256":   openingSHA,
					"allocationCount": alloc.AllocationCount,
					"totalPiastres":   alloc.TotalPiastres,
					"entries":         openingEntries,
					"synthetic":       true,
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:              runID,
						EventID:            evID,
						BusinessDate:       bizDateStr,
						BusinessInstant:    inst.Format(time.RFC3339),
						Priority:           0,
						ActorID:            bootstrapActor.ActorID,
						PrincipalID:        bootstrapActor.PrincipalID,
						ActorRole:          bootstrapActor.Role,
						ActorSequence:      aSeq,
						Step:               "opening",
						Operation:          "BOOTSTRAP_OPENING",
						Endpoint:           "INTERNAL /bootstrap/opening",
						Branch:             openBranch,
						Book:               openBook,
						IdempotencyKey:     alloc.IdempotencyKey,
						EffectID:           alloc.EffectID,
						ExpectedOutcome:    "POSTED",
						ExpectedHTTPStatus: 201,
						PostsLedger:        true,
						AmountPiastres:     alloc.TotalPiastres,
						Currency:           SupportedCurrency,
						LedgerLegs:         legs,
						Payload:            payloadBytes,
					},
				})

			case "deposit":
				aSeq := nextSeq(tellerA.ActorID)
				evID := DeriveEventID(runID, "deposit", day, tellerA.ActorID, aSeq)
				intent := fmt.Sprintf("day-%d-company-deposit", day)
				clientInstID := DeriveClientInstructionID(runID, tellerA.ActorID, "CASH_DEPOSIT", intent)
				amount := "1000000" // 10,000 EGP in piastres (PLAN.md Milestone 2 scenario)
				inst := atCairo(9, 0, 0)
				payloadBytes, err := json.Marshal(v1.TransferRequest{
					ClientInstructionId: clientInstID,
					DebitAccountId:      fmt.Sprintf("branch-cash-%s", tellerA.Branch),
					CreditAccountId:     "company-a",
					Amount:              v1.Money{Currency: SupportedCurrency, Piastres: amount},
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:               runID,
						EventID:             evID,
						BusinessDate:        bizDateStr,
						BusinessInstant:     inst.Format(time.RFC3339),
						Priority:            10,
						ActorID:             tellerA.ActorID,
						PrincipalID:         tellerA.PrincipalID,
						ActorRole:           tellerA.Role,
						ActorSequence:       aSeq,
						Step:                "deposit",
						Operation:           "CASH_DEPOSIT",
						Endpoint:            v1.TransferEndpoint,
						Branch:              tellerA.Branch,
						Book:                primaryBook,
						IdempotencyKey:      DeriveIdempotencyKey(runID, tellerA.ActorID, "CASH_DEPOSIT", evID),
						ClientInstructionID: clientInstID,
						EffectID:            DeriveEffectID(runID, "CASH_DEPOSIT", intent),
						ExpectedOutcome:     "POSTED",
						ExpectedHTTPStatus:  201,
						PostsLedger:         true,
						AmountPiastres:      amount,
						Currency:            SupportedCurrency,
						LedgerLegs: []LedgerLeg{
							{
								Book:          primaryBook,
								Currency:      SupportedCurrency,
								Branch:        tellerA.Branch,
								DebitGL:       CashGLAccount,
								DebitAccount:  fmt.Sprintf("branch-cash-%s", tellerA.Branch),
								CreditGL:      DepositGLAccount,
								CreditAccount: "company-a",
								Piastres:      amount,
							},
						},
						Payload: payloadBytes,
					},
				})

			case "submit":
				aSeq := nextSeq(preparer.ActorID)
				evID := DeriveEventID(runID, "submit", day, preparer.ActorID, aSeq)
				intent := fmt.Sprintf("day-%d-payroll", day)
				payrollInstID = DeriveClientInstructionID(runID, preparer.ActorID, "SUBMIT_PAYROLL", intent)
				payrollEffectID = DeriveEffectID(runID, "APPROVE_PAYROLL", intent)
				submitEventID = evID
				amount := "300000" // 3,000 EGP in piastres (API.md payroll example & PLAN.md)
				empAcct := employee.AccountID
				if empAcct == "" {
					empAcct = "employee-b"
				}
				inst := atCairo(10, 0, 0)
				req := v1.PayrollRequest{
					ClientInstructionId: payrollInstID,
					DebitAccountId:      "company-a",
					Items: []v1.PayrollItem{
						{
							ItemId:          fmt.Sprintf("salary-%02d", day),
							CreditAccountId: empAcct,
							Amount:          v1.Money{Currency: SupportedCurrency, Piastres: amount},
						},
					},
				}
				payloadBytes, err := json.Marshal(req)
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:               runID,
						EventID:             evID,
						BusinessDate:        bizDateStr,
						BusinessInstant:     inst.Format(time.RFC3339),
						Priority:            20,
						ActorID:             preparer.ActorID,
						PrincipalID:         preparer.PrincipalID,
						ActorRole:           preparer.Role,
						ActorSequence:       aSeq,
						Step:                "submit",
						Operation:           "SUBMIT_PAYROLL",
						Endpoint:            v1.SubmitPayrollEndpoint,
						Branch:              preparer.Branch,
						Book:                primaryBook,
						IdempotencyKey:      DeriveIdempotencyKey(runID, preparer.ActorID, "SUBMIT_PAYROLL", evID),
						ClientInstructionID: payrollInstID,
						ExpectedOutcome:     "PENDING_APPROVAL",
						ExpectedHTTPStatus:  201,
						PostsLedger:         false,
						AmountPiastres:      amount,
						Currency:            SupportedCurrency,
						Payload:             payloadBytes,
					},
				})

			case "denySelf":
				aSeq := nextSeq(preparer.ActorID)
				evID := DeriveEventID(runID, "denySelf", day, preparer.ActorID, aSeq)
				inst := atCairo(10, 5, 0)
				payloadBytes, err := json.Marshal(v1.ApprovalRequest{
					Revision: 1,
					Decision: "APPROVE",
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:               runID,
						EventID:             evID,
						BusinessDate:        bizDateStr,
						BusinessInstant:     inst.Format(time.RFC3339),
						Priority:            25,
						ActorID:             preparer.ActorID,
						PrincipalID:         preparer.PrincipalID,
						ActorRole:           preparer.Role,
						ActorSequence:       aSeq,
						Step:                "denySelf",
						Operation:           "APPROVE_PAYROLL",
						Endpoint:            v1.ApprovePayrollEndpoint,
						Branch:              preparer.Branch,
						Book:                primaryBook,
						IdempotencyKey:      DeriveIdempotencyKey(runID, preparer.ActorID, "APPROVE_PAYROLL", evID),
						ClientInstructionID: payrollInstID,
						CausalEventID:       submitEventID,
						ExpectedOutcome:     "REJECTED_SELF_APPROVAL",
						ExpectedHTTPStatus:  403,
						PostsLedger:         false,
						Payload:             payloadBytes,
					},
				})

			case "approve":
				aSeq := nextSeq(signatory.ActorID)
				evID := DeriveEventID(runID, "approve", day, signatory.ActorID, aSeq)
				approveEventID = evID
				approveIdemKey = DeriveIdempotencyKey(runID, signatory.ActorID, "APPROVE_PAYROLL", evID)
				amount := "300000"
				empAcct := employee.AccountID
				if empAcct == "" {
					empAcct = "employee-b"
				}
				inst := atCairo(10, 10, 0)
				payloadBytes, err := json.Marshal(v1.ApprovalRequest{
					Revision: 1,
					Decision: "APPROVE",
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:               runID,
						EventID:             evID,
						BusinessDate:        bizDateStr,
						BusinessInstant:     inst.Format(time.RFC3339),
						Priority:            30,
						ActorID:             signatory.ActorID,
						PrincipalID:         signatory.PrincipalID,
						ActorRole:           signatory.Role,
						ActorSequence:       aSeq,
						Step:                "approve",
						Operation:           "APPROVE_PAYROLL",
						Endpoint:            v1.ApprovePayrollEndpoint,
						Branch:              signatory.Branch,
						Book:                primaryBook,
						IdempotencyKey:      approveIdemKey,
						ClientInstructionID: payrollInstID,
						EffectID:            payrollEffectID,
						CausalEventID:       submitEventID,
						ExpectedOutcome:     "POSTED",
						ExpectedHTTPStatus:  200,
						PostsLedger:         true,
						AmountPiastres:      amount,
						Currency:            SupportedCurrency,
						LedgerLegs: []LedgerLeg{
							{
								Book:          primaryBook,
								Currency:      SupportedCurrency,
								Branch:        signatory.Branch,
								DebitGL:       DepositGLAccount,
								DebitAccount:  "company-a",
								CreditGL:      DepositGLAccount,
								CreditAccount: empAcct,
								Piastres:      amount,
							},
						},
						Payload: payloadBytes,
					},
				})

			case "duplicateApproval":
				// Duplicate delivery reuses the original approve IdempotencyKey & EffectID
				// (keys are NOT derived from retry count) and must post nothing new.
				aSeq := nextSeq(signatory.ActorID)
				evID := DeriveEventID(runID, "duplicateApproval", day, signatory.ActorID, aSeq)
				inst := atCairo(10, 12, 0)
				key := approveIdemKey
				if key == "" {
					key = DeriveIdempotencyKey(runID, signatory.ActorID, "APPROVE_PAYROLL", evID)
				}
				payloadBytes, err := json.Marshal(v1.ApprovalRequest{
					Revision: 1,
					Decision: "APPROVE",
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:               runID,
						EventID:             evID,
						BusinessDate:        bizDateStr,
						BusinessInstant:     inst.Format(time.RFC3339),
						Priority:            32,
						ActorID:             signatory.ActorID,
						PrincipalID:         signatory.PrincipalID,
						ActorRole:           signatory.Role,
						ActorSequence:       aSeq,
						Step:                "duplicateApproval",
						Operation:           "APPROVE_PAYROLL_RETRY",
						Endpoint:            v1.ApprovePayrollEndpoint,
						Branch:              signatory.Branch,
						Book:                primaryBook,
						IdempotencyKey:      key,
						ClientInstructionID: payrollInstID,
						EffectID:            payrollEffectID,
						CausalEventID:       approveEventID,
						ExpectedOutcome:     "IDEMPOTENT_REPLAY",
						ExpectedHTTPStatus:  200,
						PostsLedger:         false,
						Payload:             payloadBytes,
					},
				})

			case "withdraw":
				aSeq := nextSeq(tellerB.ActorID)
				evID := DeriveEventID(runID, "withdraw", day, tellerB.ActorID, aSeq)
				intent := fmt.Sprintf("day-%d-employee-withdrawal", day)
				clientInstID := DeriveClientInstructionID(runID, tellerB.ActorID, "CASH_WITHDRAWAL", intent)
				amount := "50000" // 500 EGP in piastres (PLAN.md Milestone 2 scenario)
				empAcct := employee.AccountID
				if empAcct == "" {
					empAcct = "employee-b"
				}
				inst := atCairo(11, 0, 0)
				payloadBytes, err := json.Marshal(v1.TransferRequest{
					ClientInstructionId: clientInstID,
					DebitAccountId:      empAcct,
					CreditAccountId:     fmt.Sprintf("branch-cash-%s", tellerB.Branch),
					Amount:              v1.Money{Currency: SupportedCurrency, Piastres: amount},
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:               runID,
						EventID:             evID,
						BusinessDate:        bizDateStr,
						BusinessInstant:     inst.Format(time.RFC3339),
						Priority:            40,
						ActorID:             tellerB.ActorID,
						PrincipalID:         tellerB.PrincipalID,
						ActorRole:           tellerB.Role,
						ActorSequence:       aSeq,
						Step:                "withdraw",
						Operation:           "CASH_WITHDRAWAL",
						Endpoint:            v1.TransferEndpoint,
						Branch:              tellerB.Branch,
						Book:                primaryBook,
						IdempotencyKey:      DeriveIdempotencyKey(runID, tellerB.ActorID, "CASH_WITHDRAWAL", evID),
						ClientInstructionID: clientInstID,
						EffectID:            DeriveEffectID(runID, "CASH_WITHDRAWAL", intent),
						CausalEventID:       approveEventID,
						ExpectedOutcome:     "POSTED",
						ExpectedHTTPStatus:  201,
						PostsLedger:         true,
						AmountPiastres:      amount,
						Currency:            SupportedCurrency,
						LedgerLegs: []LedgerLeg{
							{
								Book:          primaryBook,
								Currency:      SupportedCurrency,
								Branch:        tellerB.Branch,
								DebitGL:       DepositGLAccount,
								DebitAccount:  empAcct,
								CreditGL:      CashGLAccount,
								CreditAccount: fmt.Sprintf("branch-cash-%s", tellerB.Branch),
								Piastres:      amount,
							},
						},
						Payload: payloadBytes,
					},
				})

			case "missedSalary":
				aSeq := nextSeq(preparer.ActorID)
				evID := DeriveEventID(runID, "missedSalary", day, preparer.ActorID, aSeq)
				inst := atCairo(10, 30, 0)
				amount := "300000"
				payloadBytes, err := json.Marshal(map[string]any{
					"reason":         "EMPLOYER_ARREARS",
					"amountPiastres": amount,
					"currency":       SupportedCurrency,
					"synthetic":      true,
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:              runID,
						EventID:            evID,
						BusinessDate:       bizDateStr,
						BusinessInstant:    inst.Format(time.RFC3339),
						Priority:           22,
						ActorID:            preparer.ActorID,
						PrincipalID:        preparer.PrincipalID,
						ActorRole:          preparer.Role,
						ActorSequence:      aSeq,
						Step:               "missedSalary",
						Operation:          "MISSED_SALARY",
						Endpoint:           "INTERNAL /simulation/obligations",
						Branch:             preparer.Branch,
						Book:               primaryBook,
						IdempotencyKey:     DeriveIdempotencyKey(runID, preparer.ActorID, "MISSED_SALARY", evID),
						ExpectedOutcome:    "ARREARS_RECORDED",
						ExpectedHTTPStatus: 202,
						PostsLedger:        false,
						AmountPiastres:     amount,
						Currency:           SupportedCurrency,
						Payload:            payloadBytes,
					},
				})

			case "delayedSettlement":
				aSeq := nextSeq(financeActor.ActorID)
				evID := DeriveEventID(runID, "delayedSettlement", day, financeActor.ActorID, aSeq)
				inst := atCairo(12, 0, 0)
				amount := "100000"
				payloadBytes, err := json.Marshal(map[string]any{
					"peerBank":       "SIM-PEER-01",
					"amountPiastres": amount,
					"currency":       SupportedCurrency,
					"state":          "RECONCILIATION_PENDING",
					"synthetic":      true,
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:              runID,
						EventID:            evID,
						BusinessDate:       bizDateStr,
						BusinessInstant:    inst.Format(time.RFC3339),
						Priority:           50,
						ActorID:            financeActor.ActorID,
						PrincipalID:        financeActor.PrincipalID,
						ActorRole:          financeActor.Role,
						ActorSequence:      aSeq,
						Step:               "delayedSettlement",
						Operation:          "DELAYED_SETTLEMENT",
						Endpoint:           "INTERNAL /peers/settlement",
						Branch:             financeActor.Branch,
						Book:               primaryBook,
						IdempotencyKey:     DeriveIdempotencyKey(runID, financeActor.ActorID, "DELAYED_SETTLEMENT", evID),
						ExpectedOutcome:    "PENDING_SETTLEMENT",
						ExpectedHTTPStatus: 202,
						PostsLedger:        false,
						AmountPiastres:     amount,
						Currency:           SupportedCurrency,
						Payload:            payloadBytes,
					},
				})

			case "cashShortage":
				// PLAN.md: Count Branch B at 4,450 EGP (445,000 piastres) vs 4,500 EGP (450,000) book -> 5,000 shortage case.
				aSeq := nextSeq(tellerB.ActorID)
				evID := DeriveEventID(runID, "cashShortage", day, tellerB.ActorID, aSeq)
				inst := atCairo(16, 30, 0)
				payloadBytes, err := json.Marshal(map[string]any{
					"branch":                 tellerB.Branch,
					"bookCashPiastres":       "450000",
					"countedCashPiastres":    "445000",
					"shortagePiastres":       "5000",
					"preserveOriginalLedger": true,
					"synthetic":              true,
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:              runID,
						EventID:            evID,
						BusinessDate:       bizDateStr,
						BusinessInstant:    inst.Format(time.RFC3339),
						Priority:           80,
						ActorID:            tellerB.ActorID,
						PrincipalID:        tellerB.PrincipalID,
						ActorRole:          tellerB.Role,
						ActorSequence:      aSeq,
						Step:               "cashShortage",
						Operation:          "CASH_COUNT_SHORTAGE",
						Endpoint:           "INTERNAL /branch/cash-count",
						Branch:             tellerB.Branch,
						Book:               primaryBook,
						IdempotencyKey:     DeriveIdempotencyKey(runID, tellerB.ActorID, "CASH_COUNT_SHORTAGE", evID),
						ExpectedOutcome:    "DISCREPANCY_REVIEW_REQUIRED",
						ExpectedHTTPStatus: 409,
						PostsLedger:        false,
						AmountPiastres:     "5000",
						Currency:           SupportedCurrency,
						Payload:            payloadBytes,
					},
				})

			case "depositFlight", "creditLoss", "fundingDisruption", "supervisoryReview":
				// EG08 adverse scenario events (Law 194/2020 Art. 94 proposed simulation model).
				aSeq := nextSeq(financeActor.ActorID)
				evID := DeriveEventID(runID, step, day, financeActor.ActorID, aSeq)
				shockBps := 500 + scenarioRNG.Intn(2000) // deterministic seeded stress intensity (5%-25%)
				var hour, minute, prio int
				var op, outcome string
				var amt string
				switch step {
				case "depositFlight":
					hour, minute, prio = 13, 0, 60
					op, outcome, amt = "DEPOSIT_FLIGHT_SHOCK", "STRESS_TRIGGERED", strconv.Itoa(shockBps*100)
				case "creditLoss":
					hour, minute, prio = 13, 30, 65
					op, outcome, amt = "CREDIT_LOSS_SHOCK", "ALLOWANCE_TRIGGERED", strconv.Itoa(shockBps*100)
				case "fundingDisruption":
					hour, minute, prio = 14, 0, 70
					op, outcome, amt = "FUNDING_DISRUPTION", "RECOVERY_TRIGGERED", strconv.Itoa(shockBps*100)
				default:
					hour, minute, prio = 14, 30, 75
					op, outcome, amt = "SUPERVISORY_REVIEW", "REVIEW_RECORDED", ""
				}
				inst := atCairo(hour, minute, 0)
				payloadBytes, err := json.Marshal(map[string]any{
					"controlId":      "EG08",
					"assumption":     "Law 194/2020 Art. 94 fictional stress scenario; no regulatory clearance asserted",
					"step":           step,
					"shockBps":       shockBps,
					"amountPiastres": amt,
					"synthetic":      true,
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:              runID,
						EventID:            evID,
						BusinessDate:       bizDateStr,
						BusinessInstant:    inst.Format(time.RFC3339),
						Priority:           prio,
						ActorID:            financeActor.ActorID,
						PrincipalID:        financeActor.PrincipalID,
						ActorRole:          financeActor.Role,
						ActorSequence:      aSeq,
						Step:               step,
						Operation:          op,
						Endpoint:           "INTERNAL /simulation/stress",
						Branch:             financeActor.Branch,
						Book:               primaryBook,
						IdempotencyKey:     DeriveIdempotencyKey(runID, financeActor.ActorID, op, evID),
						ExpectedOutcome:    outcome,
						ExpectedHTTPStatus: 202,
						PostsLedger:        false,
						AmountPiastres:     amt,
						Currency:           SupportedCurrency,
						Payload:            payloadBytes,
					},
				})

			case "close":
				aSeq := nextSeq(financeActor.ActorID)
				evID := DeriveEventID(runID, "close", day, financeActor.ActorID, aSeq)
				inst := atCairo(17, 0, 0)
				payloadBytes, err := json.Marshal(map[string]any{
					"businessDate": bizDateStr,
					"books":        m.Books,
					"branches":     m.Branches,
					"synthetic":    true,
				})
				if err != nil {
					return nil, nil, err
				}
				items = append(items, scheduledItem{
					instant: inst,
					cmd: Command{
						RunID:              runID,
						EventID:            evID,
						BusinessDate:       bizDateStr,
						BusinessInstant:    inst.Format(time.RFC3339),
						Priority:           90,
						ActorID:            financeActor.ActorID,
						PrincipalID:        financeActor.PrincipalID,
						ActorRole:          financeActor.Role,
						ActorSequence:      aSeq,
						Step:               "close",
						Operation:          "CLOSE_DAY",
						Endpoint:           "INTERNAL /close/day",
						Branch:             financeActor.Branch,
						Book:               primaryBook,
						IdempotencyKey:     DeriveIdempotencyKey(runID, financeActor.ActorID, "CLOSE_DAY", evID),
						ExpectedOutcome:    "CLOSED",
						ExpectedHTTPStatus: 200,
						PostsLedger:        false,
						Payload:            payloadBytes,
					},
				})
			}
		}
	}

	// For scale-workload-v1, fill remaining capacity up to maxCommands with deterministic
	// PRNG-scheduled commands following SCALE.md workload mix (40/20/15/5/10/10).
	if m.Scenario == ScenarioScaleWorkload && len(items) < *m.MaxCommands {
		extra := generateScaleWorkload(m, runID, startDate, loc, actors, actorRNGs, scenarioRNG, seq, *m.MaxCommands-len(items))
		items = append(items, extra...)
	}

	// Canonical ordering per SIMULATION.md: (businessInstant, priority, actorId, actorSequence, eventId).
	sort.Slice(items, func(i, j int) bool {
		if !items[i].instant.Equal(items[j].instant) {
			return items[i].instant.Before(items[j].instant)
		}
		if items[i].cmd.Priority != items[j].cmd.Priority {
			return items[i].cmd.Priority < items[j].cmd.Priority
		}
		if items[i].cmd.ActorID != items[j].cmd.ActorID {
			return items[i].cmd.ActorID < items[j].cmd.ActorID
		}
		if items[i].cmd.ActorSequence != items[j].cmd.ActorSequence {
			return items[i].cmd.ActorSequence < items[j].cmd.ActorSequence
		}
		return items[i].cmd.EventID < items[j].cmd.EventID
	})

	planned := make([]Command, len(items))
	for i := range items {
		cmd := items[i].cmd
		cmd.Ordinal = uint64(i + 1)
		if !IsValidIdentifier(cmd.RunID) || !IsValidIdentifier(cmd.EventID) ||
			!IsValidIdentifier(cmd.ActorID) || !IsValidIdentifier(cmd.PrincipalID) ||
			!IsValidIdentifier(cmd.IdempotencyKey) {
			return nil, nil, fmt.Errorf("generated command ordinal %d has non-compliant API v1 identifier", cmd.Ordinal)
		}
		if cmd.ClientInstructionID != "" && !IsValidIdentifier(cmd.ClientInstructionID) {
			return nil, nil, fmt.Errorf("generated command ordinal %d has non-compliant clientInstructionId", cmd.Ordinal)
		}
		planned[i] = cmd
	}

	rngStates := make(map[string]PRNGState, len(actorRNGs)+1)
	rngStates["scenario"] = scenarioRNG.State()
	for id, r := range actorRNGs {
		rngStates[id] = r.State()
	}

	return planned, rngStates, nil
}

func generateScaleWorkload(
	m *Manifest,
	runID string,
	startDate time.Time,
	loc *time.Location,
	actors []Actor,
	actorRNGs map[string]*PRNG,
	scenarioRNG *PRNG,
	seq map[string]uint64,
	count int,
) []scheduledItem {
	// Eligible operational actors (tellers, preparers, customers, employees).
	var pool []Actor
	for _, a := range actors {
		if a.Role != "BOOTSTRAP" && a.Role != "FINANCE_CONTROLLER" && a.Role != "EXTERNAL_AUDITOR" {
			pool = append(pool, a)
		}
	}
	if len(pool) == 0 {
		return nil
	}

	// Hot-spot branches: top 10% rounded up receive 50% of traffic per SCALE.md.
	hotCount := (len(m.Branches) + 9) / 10
	if hotCount < 1 {
		hotCount = 1
	}

	out := make([]scheduledItem, 0, count)
	for i := 0; i < count; i++ {
		day := (i % (*m.StopAfterDays)) + 1
		bizDate := startDate.AddDate(0, 0, day-1)
		bizDateStr := bizDate.Format("2006-01-02")

		actor := pool[scenarioRNG.Intn(len(pool))]
		r := actorRNGs[actor.ActorID]
		seq[actor.ActorID]++
		aSeq := seq[actor.ActorID]

		branch := actor.Branch
		if r.Intn(2) == 0 {
			branch = m.Branches[r.Intn(hotCount)]
		} else {
			if len(m.Branches) > hotCount {
				branch = m.Branches[hotCount+r.Intn(len(m.Branches)-hotCount)]
			}
		}
		book := m.Books[r.Intn(len(m.Books))]

		// SCALE.md starting mix: 40% transfer, 20% card auth, 15% capture, 5% release, 10% cash, 10% external.
		bucket := r.Intn(100)
		var op, endpoint string
		var prio int
		switch {
		case bucket < 40:
			op, endpoint, prio = "INTERNAL_TRANSFER", v1.TransferEndpoint, 35
		case bucket < 60:
			op, endpoint, prio = "CARD_AUTHORIZE", "POST /v1/cards/authorizations", 36
		case bucket < 75:
			op, endpoint, prio = "CARD_CAPTURE", "POST /v1/cards/captures", 37
		case bucket < 80:
			op, endpoint, prio = "CARD_RELEASE", "POST /v1/cards/releases", 38
		case bucket < 90:
			op, endpoint, prio = "BRANCH_CASH", v1.TransferEndpoint, 39
		default:
			op, endpoint, prio = "EXTERNAL_PAYMENT", "POST /v1/payments/external", 41
		}

		// Spread timestamps deterministically between 09:01 and 16:59 Cairo time.
		secOffset := 60 + r.Intn(7*3600+58*60)
		inst := time.Date(bizDate.Year(), bizDate.Month(), bizDate.Day(), 9, 0, 0, 0, loc).Add(time.Duration(secOffset) * time.Second).UTC()
		amountPiastres := strconv.Itoa((1 + r.Intn(5000)) * 100)
		evID := DeriveEventID(runID, op, day, actor.ActorID, aSeq)
		intent := fmt.Sprintf("scale-%d-%s-%d", day, actor.ActorID, aSeq)
		clientInstID := DeriveClientInstructionID(runID, actor.ActorID, op, intent)

		payloadBytes, _ := json.Marshal(v1.TransferRequest{
			ClientInstructionId: clientInstID,
			DebitAccountId:      actor.AccountID,
			CreditAccountId:     fmt.Sprintf("counterparty-%s", branch),
			Amount:              v1.Money{Currency: SupportedCurrency, Piastres: amountPiastres},
		})
		out = append(out, scheduledItem{
			instant: inst,
			cmd: Command{
				RunID:               runID,
				EventID:             evID,
				BusinessDate:        bizDateStr,
				BusinessInstant:     inst.Format(time.RFC3339),
				Priority:            prio,
				ActorID:             actor.ActorID,
				PrincipalID:         actor.PrincipalID,
				ActorRole:           actor.Role,
				ActorSequence:       aSeq,
				Step:                "workload",
				Operation:           op,
				Endpoint:            endpoint,
				Branch:              branch,
				Book:                book,
				IdempotencyKey:      DeriveIdempotencyKey(runID, actor.ActorID, op, evID),
				ClientInstructionID: clientInstID,
				EffectID:            DeriveEffectID(runID, op, intent),
				ExpectedOutcome:     "SCHEDULED",
				ExpectedHTTPStatus:  201,
				PostsLedger:         false,
				AmountPiastres:      amountPiastres,
				Currency:            SupportedCurrency,
				Payload:             payloadBytes,
			},
		})
	}
	return out
}

func openingEntriesToLegs(entries []OpeningEntry) []LedgerLeg {
	var legs []LedgerLeg
	for _, e := range entries {
		if e.Side != "" {
			// Line-mode opening entries are represented as paired balanced legs per book when possible,
			// or individual normalized metadata legs.
			amt := e.Piastres
			if e.Side == "DEBIT" {
				legs = append(legs, LedgerLeg{
					Book:         e.Book,
					Currency:     e.Currency,
					Branch:       e.Branch,
					DebitGL:      e.Account,
					DebitAccount: fmt.Sprintf("gl-%s-%s", e.Account, e.Branch),
					Piastres:     amt,
				})
			} else {
				legs = append(legs, LedgerLeg{
					Book:          e.Book,
					Currency:      e.Currency,
					Branch:        e.Branch,
					CreditGL:      e.Account,
					CreditAccount: fmt.Sprintf("gl-%s-%s", e.Account, e.Branch),
					Piastres:      amt,
				})
			}
			continue
		}
		amt := e.Piastres
		if amt == "" {
			amt = e.DebitPiastres
		}
		debitAcct := fmt.Sprintf("gl-%s-%s", e.Debit, e.Branch)
		if e.Debit == CashGLAccount {
			debitAcct = fmt.Sprintf("branch-cash-%s", e.Branch)
		}
		creditAcct := fmt.Sprintf("gl-%s-%s", e.Credit, e.Branch)
		if e.Credit == CapitalGLAccount {
			creditAcct = "capital-3010"
		}
		legs = append(legs, LedgerLeg{
			Book:          e.Book,
			Currency:      e.Currency,
			Branch:        e.Branch,
			DebitGL:       e.Debit,
			DebitAccount:  debitAcct,
			CreditGL:      e.Credit,
			CreditAccount: creditAcct,
			Piastres:      amt,
		})
	}
	return legs
}
