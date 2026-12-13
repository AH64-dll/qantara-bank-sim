package generator

import (
	"encoding/json"
	"errors"
)

const (
	// Pinned F4 simulation contract versions aligned to TICKETS.md and contracts/examples/manifest.json.
	SupportedFormat         = "bank.run.v1"
	SupportedCheckpointFmt  = "bank.checkpoint.v1"
	SupportedEngineVersion  = "1.0.0"
	SupportedPolicyVersion  = "ORG-1"
	SupportedChartVersion   = "EGP-1"
	SupportedCurrency       = "EGP"
	SupportedCalendar       = "Africa/Cairo"
	CapitalGLAccount        = "3010"
	CashGLAccount           = "1020"
	DepositGLAccount        = "2010"
	InstitutionalMinCapital = int64(500_000_000_000) // EG02 Art. 64 reference: 5,000,000,000 EGP in piastres.
)

// Supported scenario identifiers.
const (
	ScenarioTwoBranchPayroll = "two-branch-payroll-v1"
	ScenarioInstitutionalCap = "institutional-capital-v1"
	ScenarioAdverseStress    = "adverse-stress-v1"
	ScenarioScaleWorkload    = "scale-workload-v1"
)

// Sentinel errors for deterministic classification in tests and CLI.
var (
	ErrInvalidManifest     = errors.New("invalid manifest")
	ErrUnsupportedVersion  = errors.New("unsupported version or policy")
	ErrInvalidRoles        = errors.New("impossible role counts")
	ErrUnbalancedOpening   = errors.New("unbalanced opening data")
	ErrOpeningDigest       = errors.New("opening sha256 mismatch")
	ErrFundingMismatch     = errors.New("opening funding mismatch")
	ErrLimitExceeded       = errors.New("strict limit exceeded")
	ErrCapitalBelowMin     = errors.New("capital below institutional minimum")
	ErrCapitalConflict     = errors.New("conflicting capital allocation")
	ErrCheckpointMismatch  = errors.New("checkpoint does not match run")
	ErrCheckpointCorrupted = errors.New("checkpoint integrity check failed")
	ErrInvalidOrdinal      = errors.New("invalid checkpoint or stop ordinal")
)

// Limits defines strict upper bounds enforced before and during generation.
type Limits struct {
	MaxCommandsCeiling int
	MaxStopAfterDays   int
	MaxTimeMultiplier  int
	MaxBranches        int
	MaxActors          int
	MaxEstimatedBytes  int64
}

// DefaultLimits returns conservative F4 operational limits.
func DefaultLimits() Limits {
	return Limits{
		MaxCommandsCeiling: 1_000_000,
		MaxStopAfterDays:   3660,
		MaxTimeMultiplier:  86400,
		MaxBranches:        1000,
		MaxActors:          10_020_000,
		MaxEstimatedBytes:  8 * 1024 * 1024 * 1024, // 8 GiB estimated stream budget
	}
}

// ActorCounts defines the synthetic participant counts in a run manifest.
type ActorCounts struct {
	Preparers        int `json:"preparers"`
	Signatories      int `json:"signatories"`
	Employees        int `json:"employees"`
	Tellers          int `json:"tellers"`
	Customers        int `json:"customers,omitempty"`
	Companies        int `json:"companies,omitempty"`
	ExternalAuditors int `json:"externalAuditors,omitempty"`
}

// Total returns the sum of all configured actor counts.
func (a ActorCounts) Total() int {
	return a.Preparers + a.Signatories + a.Employees + a.Tellers +
		a.Customers + a.Companies + a.ExternalAuditors
}

// Manifest mirrors contracts/examples/manifest.json (format bank.run.v1).
type Manifest struct {
	Format          string       `json:"format"`
	Engine          string       `json:"engine"`
	Policy          string       `json:"policy"`
	Chart           string       `json:"chart"`
	Scenario        string       `json:"scenario"`
	Seed            *int64       `json:"seed"`
	Calendar        string       `json:"calendar"`
	StartDate       string       `json:"startDate"`
	TimeMultiplier  *int         `json:"timeMultiplier"`
	Mode            string       `json:"mode"`
	Actors          *ActorCounts `json:"actors"`
	Branches        []string     `json:"branches"`
	Books           []string     `json:"books"`
	OpeningSHA256   string       `json:"openingSha256"`
	FundingPiastres string       `json:"fundingPiastres"`
	Timeline        []string     `json:"timeline"`
	StopAfterDays   *int         `json:"stopAfterDays"`
	MaxCommands     *int         `json:"maxCommands"`

	// Optional extensions (absent in contracts/examples/manifest.json).
	Profile string `json:"profile,omitempty"`
	RunID   string `json:"runId,omitempty"`
}

// OpeningEntry matches contracts/examples/opening.json and also supports explicit
// debit/credit amount or single-side line representation so unbalanced data is detected.
type OpeningEntry struct {
	Book           string `json:"book"`
	Currency       string `json:"currency"`
	Branch         string `json:"branch"`
	Debit          string `json:"debit,omitempty"`
	Credit         string `json:"credit,omitempty"`
	Piastres       string `json:"piastres,omitempty"`
	DebitPiastres  string `json:"debitPiastres,omitempty"`
	CreditPiastres string `json:"creditPiastres,omitempty"`
	Side           string `json:"side,omitempty"`
	Account        string `json:"account,omitempty"`
}

// Actor represents a deterministic synthetic participant in a simulation run.
type Actor struct {
	ActorID     string `json:"actorId"`
	PrincipalID string `json:"principalId"`
	Role        string `json:"role"`
	Branch      string `json:"branch"`
	Book        string `json:"book"`
	AccountID   string `json:"accountId,omitempty"`
	StreamName  string `json:"streamName"`
	Synthetic   bool   `json:"synthetic"`
}

// LedgerLeg records the double-entry posting intent for commands that post to the ledger.
type LedgerLeg struct {
	Book          string `json:"book"`
	Currency      string `json:"currency"`
	Branch        string `json:"branch"`
	DebitGL       string `json:"debitGl"`
	DebitAccount  string `json:"debitAccount"`
	CreditGL      string `json:"creditGl"`
	CreditAccount string `json:"creditAccount"`
	Piastres      string `json:"piastres"`
}

// Command is one deterministic ordered synthetic command emitted by the generator.
type Command struct {
	Ordinal             uint64          `json:"ordinal"`
	RunID               string          `json:"runId"`
	EventID             string          `json:"eventId"`
	BusinessDate        string          `json:"businessDate"`
	BusinessInstant     string          `json:"businessInstant"`
	Priority            int             `json:"priority"`
	ActorID             string          `json:"actorId"`
	PrincipalID         string          `json:"principalId"`
	ActorRole           string          `json:"actorRole"`
	ActorSequence       uint64          `json:"actorSequence"`
	Step                string          `json:"step"`
	Operation           string          `json:"operation"`
	Endpoint            string          `json:"endpoint"`
	Branch              string          `json:"branch"`
	Book                string          `json:"book"`
	IdempotencyKey      string          `json:"idempotencyKey"`
	ClientInstructionID string          `json:"clientInstructionId,omitempty"`
	EffectID            string          `json:"effectId,omitempty"`
	CausalEventID       string          `json:"causalEventId,omitempty"`
	ExpectedOutcome     string          `json:"expectedOutcome"`
	ExpectedHTTPStatus  int             `json:"expectedHttpStatus"`
	PostsLedger         bool            `json:"postsLedger"`
	AmountPiastres      string          `json:"amountPiastres,omitempty"`
	Currency            string          `json:"currency,omitempty"`
	LedgerLegs          []LedgerLeg     `json:"ledgerLegs,omitempty"`
	Payload             json.RawMessage `json:"payload"`
}

// Obligation tracks an open workflow or pending settlement obligation at checkpoint time.
type Obligation struct {
	ID             string `json:"id"`
	Kind           string `json:"kind"`
	ActorID        string `json:"actorId"`
	AmountPiastres string `json:"amountPiastres"`
	CreatedOrdinal uint64 `json:"createdOrdinal"`
}

// CapitalAllocation records the single idempotent opening capital allocation for a run.
type CapitalAllocation struct {
	RunID           string         `json:"runId"`
	OpeningSHA256   string         `json:"openingSha256"`
	IdempotencyKey  string         `json:"idempotencyKey"`
	EffectID        string         `json:"effectId"`
	TotalPiastres   string         `json:"totalPiastres"`
	EntryCount      int            `json:"entryCount"`
	Entries         []OpeningEntry `json:"entries"`
	AllocationCount int            `json:"allocationCount"`
}

// CapitalAssessment records EG02 regulatory assumption tracking (fictional model).
type CapitalAssessment struct {
	ControlID                    string `json:"controlId"`
	SourceProvision              string `json:"sourceProvision"`
	InstitutionalMinimumPiastres string `json:"institutionalMinimumPiastres"`
	AllocatedCapitalPiastres     string `json:"allocatedCapitalPiastres"`
	BelowInstitutionalMinimum    bool   `json:"belowInstitutionalMinimum"`
	AssessmentNote               string `json:"assessmentNote"`
}

// ResourceEstimate gives pre-run storage and command estimates per SCALE.md.
type ResourceEstimate struct {
	ActorCount            int   `json:"actorCount"`
	BranchCount           int   `json:"branchCount"`
	MaxCommands           int   `json:"maxCommands"`
	EstimatedCommandBytes int64 `json:"estimatedCommandBytes"`
}

// ValidationReport is returned by Validate.
type ValidationReport struct {
	Valid             bool              `json:"valid"`
	RunID             string            `json:"runId"`
	ManifestSHA256    string            `json:"manifestSha256"`
	OpeningSHA256     string            `json:"openingSha256"`
	Format            string            `json:"format"`
	Engine            string            `json:"engine"`
	Policy            string            `json:"policy"`
	Chart             string            `json:"chart"`
	Scenario          string            `json:"scenario"`
	FundingPiastres   string            `json:"fundingPiastres"`
	CapitalAssessment CapitalAssessment `json:"capitalAssessment"`
	ResourceEstimate  ResourceEstimate  `json:"resourceEstimate"`
}

// PRNGState captures the exact serializable state of a deterministic random stream.
type PRNGState struct {
	S     [4]uint64 `json:"s"`
	Calls uint64    `json:"calls"`
}

// Checkpoint captures all state required for exact deterministic resume and digest continuity.
type Checkpoint struct {
	Format               string               `json:"format"`
	Engine               string               `json:"engine"`
	Policy               string               `json:"policy"`
	Chart                string               `json:"chart"`
	Scenario             string               `json:"scenario"`
	RunID                string               `json:"runId"`
	ManifestSHA256       string               `json:"manifestSha256"`
	OpeningSHA256        string               `json:"openingSha256"`
	Seed                 int64                `json:"seed"`
	Ordinal              uint64               `json:"ordinal"`
	TotalPlanned         uint64               `json:"totalPlanned"`
	CapitalAllocated     bool                 `json:"capitalAllocated"`
	CapitalAllocationKey string               `json:"capitalAllocationKey"`
	CapitalEffectID      string               `json:"capitalEffectId"`
	CapitalPiastres      string               `json:"capitalPiastres"`
	ActorSequences       map[string]uint64    `json:"actorSequences"`
	RNGStates            map[string]PRNGState `json:"rngStates"`
	OpenObligations      []Obligation         `json:"openObligations"`
	BankSnapshotRef      string               `json:"bankSnapshotRef"`
	StreamHashStateHex   string               `json:"streamHashStateHex"`
	PrefixStreamDigest   string               `json:"prefixStreamDigest"`
	ChainDigest          string               `json:"chainDigest"`
	CheckpointDigest     string               `json:"checkpointDigest"`
}

// RunResult summarizes a generation or resume run.
type RunResult struct {
	RunID                  string            `json:"runId"`
	ManifestSHA256         string            `json:"manifestSha256"`
	OpeningSHA256          string            `json:"openingSha256"`
	Engine                 string            `json:"engine"`
	Policy                 string            `json:"policy"`
	Chart                  string            `json:"chart"`
	Scenario               string            `json:"scenario"`
	Seed                   int64             `json:"seed"`
	StartOrdinal           uint64            `json:"startOrdinal"`
	EndOrdinal             uint64            `json:"endOrdinal"`
	TotalPlanned           uint64            `json:"totalPlanned"`
	EmittedCount           int               `json:"emittedCount"`
	Completed              bool              `json:"completed"`
	StreamDigest           string            `json:"streamDigest"`
	SegmentDigest          string            `json:"segmentDigest"`
	ChainDigest            string            `json:"chainDigest"`
	CapitalAllocationCount int               `json:"capitalAllocationCount"`
	CapitalPiastres        string            `json:"capitalPiastres"`
	CapitalAssessment      CapitalAssessment `json:"capitalAssessment"`
	OpenObligations        []Obligation      `json:"openObligations"`
	Actors                 []Actor           `json:"actors"`
	Commands               []Command         `json:"-"`
	Checkpoint             *Checkpoint       `json:"checkpoint,omitempty"`
}
