package generator

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"regexp"
	"sort"
	"strconv"
	"time"
	_ "time/tzdata"
)

var (
	sha256HexPattern = regexp.MustCompile(`^[0-9a-f]{64}$`)
	glCodePattern    = regexp.MustCompile(`^[0-9]{4}$`)
)

var supportedScenarios = map[string]bool{
	ScenarioTwoBranchPayroll: true,
	ScenarioInstitutionalCap: true,
	ScenarioAdverseStress:    true,
	ScenarioScaleWorkload:    true,
}

var supportedModes = map[string]bool{
	"manual":     true,
	"autonomous": true,
	"hybrid":     true,
}

var supportedBooks = map[string]bool{
	"CONV": true,
	"ISL":  true,
}

var supportedTimelineSteps = map[string]bool{
	"opening":           true,
	"deposit":           true,
	"submit":            true,
	"denySelf":          true,
	"approve":           true,
	"withdraw":          true,
	"close":             true,
	"missedSalary":      true,
	"duplicateApproval": true,
	"delayedSettlement": true,
	"cashShortage":      true,
	"depositFlight":     true,
	"creditLoss":        true,
	"fundingDisruption": true,
	"supervisoryReview": true,
}

// ParseManifest strictly decodes a manifest JSON document and returns its raw SHA-256 digest.
func ParseManifest(raw []byte) (Manifest, string, error) {
	var m Manifest
	if err := decodeStrictJSON(raw, &m); err != nil {
		return Manifest{}, "", fmt.Errorf("%w: decode manifest: %v", ErrInvalidManifest, err)
	}
	sum := sha256.Sum256(raw)
	return m, hex.EncodeToString(sum[:]), nil
}

// ParseOpening strictly decodes an opening fixture JSON array and returns its raw SHA-256 digest.
func ParseOpening(raw []byte) ([]OpeningEntry, string, error) {
	var entries []OpeningEntry
	if err := decodeStrictJSON(raw, &entries); err != nil {
		return nil, "", fmt.Errorf("%w: decode opening: %v", ErrUnbalancedOpening, err)
	}
	sum := sha256.Sum256(raw)
	return entries, hex.EncodeToString(sum[:]), nil
}

func decodeStrictJSON(raw []byte, dst any) error {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		return err
	}
	var trailing any
	if err := dec.Decode(&trailing); err != io.EOF {
		return fmt.Errorf("unexpected trailing JSON token")
	}
	return nil
}

// A caller may tighten any single ceiling without disabling the other guards.
func bounded[T int | int64](requested, ceiling T) T {
	if requested == 0 {
		return ceiling
	}
	return min(requested, ceiling)
}

// Validate checks manifest policy/versions, role counts, strict limits, opening digest,
// opening double-entry balance per (book, currency), funding alignment, and EG02 capital status.
func Validate(manifestRaw, openingRaw []byte, limits Limits) (Manifest, []OpeningEntry, ValidationReport, error) {
	if limits.MaxCommandsCeiling < 0 || limits.MaxStopAfterDays < 0 || limits.MaxTimeMultiplier < 0 ||
		limits.MaxBranches < 0 || limits.MaxActors < 0 || limits.MaxEstimatedBytes < 0 {
		return Manifest{}, nil, ValidationReport{}, fmt.Errorf("%w: negative resource limit", ErrLimitExceeded)
	}
	ceilings := DefaultLimits()
	limits = Limits{
		MaxCommandsCeiling: bounded(limits.MaxCommandsCeiling, ceilings.MaxCommandsCeiling),
		MaxStopAfterDays:   bounded(limits.MaxStopAfterDays, ceilings.MaxStopAfterDays),
		MaxTimeMultiplier:  bounded(limits.MaxTimeMultiplier, ceilings.MaxTimeMultiplier),
		MaxBranches:        bounded(limits.MaxBranches, ceilings.MaxBranches),
		MaxActors:          bounded(limits.MaxActors, ceilings.MaxActors),
		MaxEstimatedBytes:  bounded(limits.MaxEstimatedBytes, ceilings.MaxEstimatedBytes),
	}

	m, manifestSHA, err := ParseManifest(manifestRaw)
	if err != nil {
		return Manifest{}, nil, ValidationReport{}, err
	}

	if err := validateVersionsAndPolicy(&m); err != nil {
		return Manifest{}, nil, ValidationReport{}, err
	}

	if err := validateLimitsAndTopology(&m, limits); err != nil {
		return Manifest{}, nil, ValidationReport{}, err
	}

	if err := validateTimelineAndRoles(&m); err != nil {
		return Manifest{}, nil, ValidationReport{}, err
	}

	fundingVal, err := ParsePositivePiastres(m.FundingPiastres)
	if err != nil {
		return Manifest{}, nil, ValidationReport{}, fmt.Errorf("%w: fundingPiastres: %v", ErrFundingMismatch, err)
	}

	if !sha256HexPattern.MatchString(m.OpeningSHA256) {
		return Manifest{}, nil, ValidationReport{}, fmt.Errorf("%w: openingSha256 must be 64 lowercase hex chars", ErrOpeningDigest)
	}

	entries, openingSHA, err := ParseOpening(openingRaw)
	if err != nil {
		return Manifest{}, nil, ValidationReport{}, err
	}
	if openingSHA != m.OpeningSHA256 {
		return Manifest{}, nil, ValidationReport{}, fmt.Errorf("%w: manifest expects %s, actual opening is %s", ErrOpeningDigest, m.OpeningSHA256, openingSHA)
	}

	capitalTotal, err := validateOpeningEntries(&m, entries, fundingVal)
	if err != nil {
		return Manifest{}, nil, ValidationReport{}, err
	}

	assessment := assessEG02Capital(m.Scenario, capitalTotal)
	if m.Scenario == ScenarioInstitutionalCap && assessment.BelowInstitutionalMinimum {
		return Manifest{}, nil, ValidationReport{}, fmt.Errorf(
			"%w: scenario %s requires at least %d piastres (5,000,000,000 EGP), got %d",
			ErrCapitalBelowMin, m.Scenario, InstitutionalMinCapital, capitalTotal,
		)
	}

	est := estimateResources(&m)
	if limits.MaxEstimatedBytes > 0 && est.EstimatedCommandBytes > limits.MaxEstimatedBytes {
		return Manifest{}, nil, ValidationReport{}, fmt.Errorf(
			"%w: estimated command stream %d bytes exceeds budget %d bytes",
			ErrLimitExceeded, est.EstimatedCommandBytes, limits.MaxEstimatedBytes,
		)
	}

	// Enforce mandatory command count against strict maxCommands limit.
	minPlanned := minRequiredCommands(&m)
	if minPlanned > *m.MaxCommands {
		return Manifest{}, nil, ValidationReport{}, fmt.Errorf(
			"%w: scenario %s requires at least %d commands but maxCommands is %d",
			ErrLimitExceeded, m.Scenario, minPlanned, *m.MaxCommands,
		)
	}

	runID := DeriveRunID(manifestSHA, m.RunID)
	report := ValidationReport{
		Valid:             true,
		RunID:             runID,
		ManifestSHA256:    manifestSHA,
		OpeningSHA256:     openingSHA,
		Format:            m.Format,
		Engine:            m.Engine,
		Policy:            m.Policy,
		Chart:             m.Chart,
		Scenario:          m.Scenario,
		FundingPiastres:   strconv.FormatInt(fundingVal, 10),
		CapitalAssessment: assessment,
		ResourceEstimate:  est,
	}
	return m, entries, report, nil
}

func validateVersionsAndPolicy(m *Manifest) error {
	if m.Format != SupportedFormat {
		return fmt.Errorf("%w: format %q (expected %q)", ErrUnsupportedVersion, m.Format, SupportedFormat)
	}
	if m.Engine != SupportedEngineVersion {
		return fmt.Errorf("%w: engine %q (expected %q)", ErrUnsupportedVersion, m.Engine, SupportedEngineVersion)
	}
	if m.Policy != SupportedPolicyVersion {
		return fmt.Errorf("%w: policy %q (expected %q)", ErrUnsupportedVersion, m.Policy, SupportedPolicyVersion)
	}
	if m.Chart != SupportedChartVersion {
		return fmt.Errorf("%w: chart %q (expected %q)", ErrUnsupportedVersion, m.Chart, SupportedChartVersion)
	}
	if !supportedScenarios[m.Scenario] {
		return fmt.Errorf("%w: scenario %q is not supported", ErrUnsupportedVersion, m.Scenario)
	}
	if !supportedModes[m.Mode] {
		return fmt.Errorf("%w: mode %q must be manual, autonomous, or hybrid", ErrInvalidManifest, m.Mode)
	}
	if m.Calendar != SupportedCalendar {
		return fmt.Errorf("%w: calendar %q (expected %q)", ErrUnsupportedVersion, m.Calendar, SupportedCalendar)
	}
	if _, err := time.LoadLocation(m.Calendar); err != nil {
		return fmt.Errorf("%w: load calendar %q: %v", ErrInvalidManifest, m.Calendar, err)
	}
	if err := validateBusinessDate(m.StartDate); err != nil {
		return fmt.Errorf("%w: startDate: %v", ErrInvalidManifest, err)
	}
	if m.Seed == nil {
		return fmt.Errorf("%w: seed is required", ErrInvalidManifest)
	}
	if *m.Seed < 0 {
		return fmt.Errorf("%w: seed %d must be non-negative", ErrInvalidManifest, *m.Seed)
	}
	if m.RunID != "" && !IsValidIdentifier(m.RunID) {
		return fmt.Errorf("%w: runId %q does not match API v1 identifier pattern", ErrInvalidManifest, m.RunID)
	}
	return nil
}

func validateBusinessDate(s string) error {
	if len(s) != 10 {
		return fmt.Errorf("expected YYYY-MM-DD, got %q", s)
	}
	t, err := time.Parse("2006-01-02", s)
	if err != nil || t.Year() < 1 || t.Format("2006-01-02") != s {
		return fmt.Errorf("invalid calendar date %q", s)
	}
	return nil
}

func validateLimitsAndTopology(m *Manifest, limits Limits) error {
	if m.TimeMultiplier == nil || *m.TimeMultiplier < 1 {
		return fmt.Errorf("%w: timeMultiplier must be >= 1", ErrLimitExceeded)
	}
	if limits.MaxTimeMultiplier > 0 && *m.TimeMultiplier > limits.MaxTimeMultiplier {
		return fmt.Errorf("%w: timeMultiplier %d exceeds max %d", ErrLimitExceeded, *m.TimeMultiplier, limits.MaxTimeMultiplier)
	}
	if m.StopAfterDays == nil || *m.StopAfterDays < 1 {
		return fmt.Errorf("%w: stopAfterDays must be >= 1", ErrLimitExceeded)
	}
	if limits.MaxStopAfterDays > 0 && *m.StopAfterDays > limits.MaxStopAfterDays {
		return fmt.Errorf("%w: stopAfterDays %d exceeds max %d", ErrLimitExceeded, *m.StopAfterDays, limits.MaxStopAfterDays)
	}
	start, err := time.Parse(time.DateOnly, m.StartDate)
	if err != nil || *m.StopAfterDays > 366*9999 || start.AddDate(0, 0, *m.StopAfterDays-1).Year() > 9999 {
		return fmt.Errorf("%w: business dates must remain in years 0001 through 9999", ErrInvalidManifest)
	}
	if m.MaxCommands == nil || *m.MaxCommands < 1 {
		return fmt.Errorf("%w: maxCommands must be >= 1", ErrLimitExceeded)
	}
	if limits.MaxCommandsCeiling > 0 && *m.MaxCommands > limits.MaxCommandsCeiling {
		return fmt.Errorf("%w: maxCommands %d exceeds ceiling %d", ErrLimitExceeded, *m.MaxCommands, limits.MaxCommandsCeiling)
	}

	if len(m.Branches) == 0 {
		return fmt.Errorf("%w: at least one branch is required", ErrInvalidRoles)
	}
	if limits.MaxBranches > 0 && len(m.Branches) > limits.MaxBranches {
		return fmt.Errorf("%w: branch count %d exceeds max %d", ErrLimitExceeded, len(m.Branches), limits.MaxBranches)
	}
	seenBranches := make(map[string]bool, len(m.Branches))
	for _, br := range m.Branches {
		if !IsValidIdentifier(br) {
			return fmt.Errorf("%w: invalid branch id %q", ErrInvalidManifest, br)
		}
		if seenBranches[br] {
			return fmt.Errorf("%w: duplicate branch %q", ErrInvalidManifest, br)
		}
		seenBranches[br] = true
	}

	if len(m.Books) == 0 {
		return fmt.Errorf("%w: at least one book is required", ErrInvalidManifest)
	}
	seenBooks := make(map[string]bool, len(m.Books))
	for _, bk := range m.Books {
		if !supportedBooks[bk] {
			return fmt.Errorf("%w: unsupported book %q", ErrUnsupportedVersion, bk)
		}
		if seenBooks[bk] {
			return fmt.Errorf("%w: duplicate book %q", ErrInvalidManifest, bk)
		}
		seenBooks[bk] = true
	}

	if m.Actors == nil {
		return fmt.Errorf("%w: actors block is required", ErrInvalidRoles)
	}
	a := m.Actors
	if a.Preparers < 0 || a.Signatories < 0 || a.Employees < 0 || a.Tellers < 0 ||
		a.Customers < 0 || a.Companies < 0 || a.ExternalAuditors < 0 {
		return fmt.Errorf("%w: actor counts cannot be negative", ErrInvalidRoles)
	}
	total := 0
	for _, n := range []int{a.Preparers, a.Signatories, a.Employees, a.Tellers, a.Customers, a.Companies, a.ExternalAuditors} {
		if n > math.MaxInt-2-total {
			return fmt.Errorf("%w: actor count overflow", ErrLimitExceeded)
		}
		total += n
	}
	if total == 0 {
		return fmt.Errorf("%w: total actor count must be positive", ErrInvalidRoles)
	}
	if limits.MaxActors > 0 && a.Total() > limits.MaxActors {
		return fmt.Errorf("%w: total actors %d exceeds max %d", ErrLimitExceeded, a.Total(), limits.MaxActors)
	}
	if a.ExternalAuditors == 1 {
		return fmt.Errorf("%w: EG05 requires at least 2 distinct external auditors when configured (got 1)", ErrInvalidRoles)
	}
	return nil
}

func validateTimelineAndRoles(m *Manifest) error {
	if len(m.Timeline) == 0 {
		return fmt.Errorf("%w: timeline cannot be empty", ErrInvalidManifest)
	}
	hasStep := make(map[string]bool, len(m.Timeline))
	openingCount := 0
	for i, step := range m.Timeline {
		if !supportedTimelineSteps[step] {
			return fmt.Errorf("%w: unsupported timeline step %q", ErrInvalidManifest, step)
		}
		if step == "opening" {
			openingCount++
			if openingCount > 1 {
				return fmt.Errorf("%w: duplicate opening step in timeline (capital must be allocated once)", ErrCapitalConflict)
			}
			if i != 0 {
				return fmt.Errorf("%w: opening step must appear first in timeline", ErrInvalidManifest)
			}
		}
		if hasStep[step] {
			return fmt.Errorf("%w: duplicate timeline step %q", ErrInvalidManifest, step)
		}
		if (step == "denySelf" || step == "approve") && !hasStep["submit"] {
			return fmt.Errorf("%w: timeline step %q requires a preceding \"submit\" step", ErrInvalidManifest, step)
		}
		if step == "duplicateApproval" && !hasStep["approve"] {
			return fmt.Errorf("%w: timeline step \"duplicateApproval\" requires a preceding \"approve\" step", ErrInvalidManifest)
		}
		if step == "close" && i != len(m.Timeline)-1 {
			return fmt.Errorf("%w: timeline step \"close\" must be the final step", ErrInvalidManifest)
		}
		hasStep[step] = true
	}
	if openingCount != 1 {
		return fmt.Errorf("%w: new runs must begin with exactly one opening", ErrInvalidManifest)
	}

	a := m.Actors
	if hasStep["submit"] || hasStep["denySelf"] || hasStep["missedSalary"] {
		if a.Preparers < 1 {
			return fmt.Errorf("%w: timeline requires at least 1 preparer", ErrInvalidRoles)
		}
		if a.Employees < 1 {
			return fmt.Errorf("%w: timeline requires at least 1 employee", ErrInvalidRoles)
		}
	}
	if hasStep["approve"] || hasStep["duplicateApproval"] {
		if a.Signatories < 1 {
			return fmt.Errorf("%w: timeline requires at least 1 signatory distinct from preparer", ErrInvalidRoles)
		}
	}
	if hasStep["deposit"] || hasStep["withdraw"] || hasStep["cashShortage"] {
		if a.Tellers < len(m.Branches) {
			return fmt.Errorf(
				"%w: %d tellers cannot staff %d branches (need at least 1 teller per branch)",
				ErrInvalidRoles, a.Tellers, len(m.Branches),
			)
		}
	}
	if hasStep["withdraw"] && a.Employees < 1 {
		return fmt.Errorf("%w: withdrawal step requires at least 1 employee", ErrInvalidRoles)
	}

	if m.Scenario == ScenarioTwoBranchPayroll {
		hasA, hasB := false, false
		for _, br := range m.Branches {
			if br == "A" {
				hasA = true
			}
			if br == "B" {
				hasB = true
			}
		}
		if len(m.Branches) < 2 || !hasA || !hasB {
			return fmt.Errorf("%w: %s requires branches A and B", ErrInvalidRoles, ScenarioTwoBranchPayroll)
		}
	}

	return nil
}

type bookCurrencyKey struct {
	branch   string
	book     string
	currency string
}

// Institutional subscriptions use central settlement (J01). Miniature
// scenarios can seed teller cash directly under the documented D2 exception.
func eligibleOpeningDebit(scenario, account string) bool {
	if scenario == ScenarioInstitutionalCap {
		return account == "1100"
	}
	return account == CashGLAccount || account == "1100"
}

func validateOpeningEntries(m *Manifest, entries []OpeningEntry, expectedFunding int64) (int64, error) {
	if len(entries) == 0 {
		return 0, fmt.Errorf("%w: opening fixture must contain at least one entry", ErrUnbalancedOpening)
	}

	allowedBooks := make(map[string]bool, len(m.Books))
	for _, bk := range m.Books {
		allowedBooks[bk] = true
	}
	allowedBranches := make(map[string]bool, len(m.Branches))
	for _, br := range m.Branches {
		allowedBranches[br] = true
	}

	debits := make(map[bookCurrencyKey]int64)
	credits := make(map[bookCurrencyKey]int64)
	keysSet := make(map[bookCurrencyKey]bool)
	var capitalTotal int64
	var totalOpeningDebits int64

	for i, e := range entries {
		if e.Currency != SupportedCurrency {
			return 0, fmt.Errorf("%w: entry %d currency %q (expected %q)", ErrUnbalancedOpening, i, e.Currency, SupportedCurrency)
		}
		if !allowedBooks[e.Book] {
			return 0, fmt.Errorf("%w: entry %d book %q not in manifest books", ErrUnbalancedOpening, i, e.Book)
		}
		if !allowedBranches[e.Branch] {
			return 0, fmt.Errorf("%w: entry %d branch %q not in manifest branches", ErrUnbalancedOpening, i, e.Branch)
		}

		k := bookCurrencyKey{book: e.Book, currency: e.Currency, branch: e.Branch}
		keysSet[k] = true

		isLineMode := e.Side != "" || e.Account != ""
		isPairedMode := e.Debit != "" || e.Credit != "" || e.DebitPiastres != "" || e.CreditPiastres != ""

		if isLineMode && isPairedMode {
			return 0, fmt.Errorf("%w: entry %d mixes line-mode and paired-mode fields", ErrUnbalancedOpening, i)
		}

		if isLineMode {
			if e.Side == "DEBIT" && !eligibleOpeningDebit(m.Scenario, e.Account) {
				return 0, fmt.Errorf("%w: ineligible opening debit %q", ErrUnbalancedOpening, e.Account)
			}
			if !glCodePattern.MatchString(e.Account) {
				return 0, fmt.Errorf("%w: entry %d invalid GL account %q", ErrUnbalancedOpening, i, e.Account)
			}
			amt, err := ParsePositivePiastres(e.Piastres)
			if err != nil {
				return 0, fmt.Errorf("%w: entry %d: %v", ErrUnbalancedOpening, i, err)
			}
			switch e.Side {
			case "DEBIT":
				debits[k], err = AddPiastres(debits[k], amt)
				if err != nil {
					return 0, fmt.Errorf("%w: entry %d: %v", ErrUnbalancedOpening, i, err)
				}
				totalOpeningDebits, err = AddPiastres(totalOpeningDebits, amt)
				if err != nil {
					return 0, fmt.Errorf("%w: entry %d: %v", ErrUnbalancedOpening, i, err)
				}
			case "CREDIT":
				credits[k], err = AddPiastres(credits[k], amt)
				if err != nil {
					return 0, fmt.Errorf("%w: entry %d: %v", ErrUnbalancedOpening, i, err)
				}
				if e.Account == CapitalGLAccount {
					capitalTotal, err = AddPiastres(capitalTotal, amt)
					if err != nil {
						return 0, fmt.Errorf("%w: entry %d: %v", ErrUnbalancedOpening, i, err)
					}
				}
			default:
				return 0, fmt.Errorf("%w: entry %d invalid side %q (expected DEBIT or CREDIT)", ErrUnbalancedOpening, i, e.Side)
			}
			continue
		}

		// Paired-mode entry (standard contracts/examples/opening.json format).
		if !glCodePattern.MatchString(e.Debit) || !glCodePattern.MatchString(e.Credit) {
			return 0, fmt.Errorf("%w: entry %d requires valid 4-digit debit and credit GL accounts (got debit=%q credit=%q)", ErrUnbalancedOpening, i, e.Debit, e.Credit)
		}
		if !eligibleOpeningDebit(m.Scenario, e.Debit) {
			return 0, fmt.Errorf("%w: ineligible opening debit %q", ErrUnbalancedOpening, e.Debit)
		}
		if e.Debit == e.Credit {
			return 0, fmt.Errorf("%w: entry %d debit and credit GL cannot be identical (%q)", ErrUnbalancedOpening, i, e.Debit)
		}

		var debitAmt, creditAmt int64
		var err error
		if e.DebitPiastres != "" || e.CreditPiastres != "" {
			debitAmt, err = ParsePositivePiastres(e.DebitPiastres)
			if err != nil {
				return 0, fmt.Errorf("%w: entry %d debitPiastres: %v", ErrUnbalancedOpening, i, err)
			}
			creditAmt, err = ParsePositivePiastres(e.CreditPiastres)
			if err != nil {
				return 0, fmt.Errorf("%w: entry %d creditPiastres: %v", ErrUnbalancedOpening, i, err)
			}
			if e.Piastres != "" {
				pAmt, pErr := ParsePositivePiastres(e.Piastres)
				if pErr != nil || pAmt != debitAmt || pAmt != creditAmt {
					return 0, fmt.Errorf("%w: entry %d piastres mismatch with debitPiastres/creditPiastres", ErrUnbalancedOpening, i)
				}
			}
		} else {
			amt, pErr := ParsePositivePiastres(e.Piastres)
			if pErr != nil {
				return 0, fmt.Errorf("%w: entry %d: %v", ErrUnbalancedOpening, i, pErr)
			}
			debitAmt = amt
			creditAmt = amt
		}

		if debitAmt != creditAmt {
			return 0, fmt.Errorf("%w: entry %d debit %d != credit %d", ErrUnbalancedOpening, i, debitAmt, creditAmt)
		}

		debits[k], err = AddPiastres(debits[k], debitAmt)
		if err != nil {
			return 0, fmt.Errorf("%w: entry %d: %v", ErrUnbalancedOpening, i, err)
		}
		credits[k], err = AddPiastres(credits[k], creditAmt)
		if err != nil {
			return 0, fmt.Errorf("%w: entry %d: %v", ErrUnbalancedOpening, i, err)
		}
		totalOpeningDebits, err = AddPiastres(totalOpeningDebits, debitAmt)
		if err != nil {
			return 0, fmt.Errorf("%w: entry %d: %v", ErrUnbalancedOpening, i, err)
		}
		if e.Credit == CapitalGLAccount {
			capitalTotal, err = AddPiastres(capitalTotal, creditAmt)
			if err != nil {
				return 0, fmt.Errorf("%w: entry %d: %v", ErrUnbalancedOpening, i, err)
			}
		}
	}

	// Verify debits == credits independently for every (book, currency, branch) group (deterministic order).
	keys := make([]bookCurrencyKey, 0, len(keysSet))
	for k := range keysSet {
		keys = append(keys, k)
	}
	sort.Slice(keys, func(i, j int) bool {
		if keys[i].book != keys[j].book {
			return keys[i].book < keys[j].book
		}
		if keys[i].currency == keys[j].currency {
			return keys[i].branch < keys[j].branch
		}
		return keys[i].currency < keys[j].currency
	})
	for _, k := range keys {
		if debits[k] != credits[k] || debits[k] <= 0 {
			return 0, fmt.Errorf(
				"%w: book %s currency %s branch %s debits (%d) != credits (%d)",
				ErrUnbalancedOpening, k.book, k.currency, k.branch, debits[k], credits[k],
			)
		}
	}

	if capitalTotal <= 0 {
		return 0, fmt.Errorf("%w: opening entries must fund capital GL %s", ErrFundingMismatch, CapitalGLAccount)
	}
	if capitalTotal != expectedFunding {
		return 0, fmt.Errorf(
			"%w: manifest fundingPiastres is %d, opening capital GL %s total is %d",
			ErrFundingMismatch, expectedFunding, CapitalGLAccount, capitalTotal,
		)
	}
	if totalOpeningDebits != expectedFunding {
		return 0, fmt.Errorf(
			"%w: total opening debits %d do not equal fundingPiastres %d",
			ErrFundingMismatch, totalOpeningDebits, expectedFunding,
		)
	}
	return capitalTotal, nil
}

func assessEG02Capital(scenario string, capitalPiastres int64) CapitalAssessment {
	below := capitalPiastres < InstitutionalMinCapital
	note := "Meets EG02 Art. 64 reference institutional minimum (5,000,000,000 EGP); synthetic simulation only, no banking authority."
	if below {
		note = fmt.Sprintf(
			"Flagged below EG02 Art. 64 reference institutional minimum (5,000,000,000 EGP) for scenario %s; miniature/synthetic fixture only.",
			scenario,
		)
	}
	return CapitalAssessment{
		ControlID:                    "EG02",
		SourceProvision:              "Law 194/2020 Art. 64 (proposed simulation assumption; unverified legal requirement)",
		InstitutionalMinimumPiastres: strconv.FormatInt(InstitutionalMinCapital, 10),
		AllocatedCapitalPiastres:     strconv.FormatInt(capitalPiastres, 10),
		BelowInstitutionalMinimum:    below,
		AssessmentNote:               note,
	}
}

func estimateResources(m *Manifest) ResourceEstimate {
	// Conservative per-command serialized JSON size estimate (~768 bytes per command).
	const estimatedBytesPerCommand int64 = 768
	return ResourceEstimate{
		ActorCount:            m.Actors.Total(),
		BranchCount:           len(m.Branches),
		MaxCommands:           *m.MaxCommands,
		EstimatedCommandBytes: int64(*m.MaxCommands) * estimatedBytesPerCommand,
	}
}

func minRequiredCommands(m *Manifest) int {
	hasOpening := len(m.Timeline) > 0 && m.Timeline[0] == "opening"
	perDay := len(m.Timeline)
	if hasOpening {
		perDay--
	}
	total := perDay * (*m.StopAfterDays)
	if hasOpening {
		total++ // opening happens strictly ONCE across all days and branches
	}
	return total
}
