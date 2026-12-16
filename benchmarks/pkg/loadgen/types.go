package loadgen

import "time"

type ScaleManifest struct {
	RunID           string           `json:"runId"`
	PeriodID        string           `json:"periodId"`
	BusinessDate    string           `json:"businessDate"`
	BranchIDs       []string         `json:"branchIds"`
	Tills           []TillInfo       `json:"tills"`
	ActiveCustomers []CustomerInfo   `json:"activeCustomers"`
	HotspotTarget   HotspotTargetRef `json:"hotspotTarget"`
}

type TillInfo struct {
	TillID           string `json:"tillId"`
	Code             string `json:"code"`
	BranchID         string `json:"branchId"`
	Book             string `json:"book"`
	CustodianActorID string `json:"custodianActorId"`
	Username         string `json:"username"`
	Password         string `json:"password"`
}

type CustomerInfo struct {
	Index     int    `json:"index"`
	Username  string `json:"username"`
	Password  string `json:"password"`
	PersonID  string `json:"personId"`
	ActorID   string `json:"actorId"`
	AccountID string `json:"accountId"`
	AccountRef string `json:"accountRef"`
	Book      string `json:"book"`
	BranchID  string `json:"branchId"`
	CardID    string `json:"cardId"`
}

type HotspotTargetRef struct {
	BranchID         string `json:"branchId"`
	PassiveAccountID string `json:"passiveAccountId"`
}

type Config struct {
	BaseURL          string
	Issuer           string
	ManifestPath     string
	Rate             float64
	Duration         time.Duration
	Concurrency      int
	Hotspots         bool
	SsePairs         int
	SaturationSteps  int
	RecoveryDuration time.Duration
	RunFaultDrill    bool
	OutReport        string
	OutEffects       string
	RunTag           string
}

type EffectRecord struct {
	Kind           string `json:"kind"`
	IdempotencyKey string `json:"idempotencyKey"`
	InstructionID  string `json:"instructionId,omitempty"`
	AuthID         string `json:"authId,omitempty"`
	OperationID    string `json:"operationId,omitempty"`
	JournalID      string `json:"journalId,omitempty"`
	AmountPiastres string `json:"amountPiastres"`
	Book           string `json:"book"`
	Status         int    `json:"status"`
}

type LatencyStats struct {
	Count int     `json:"count"`
	P50Ms float64 `json:"p50Ms"`
	P95Ms float64 `json:"p95Ms"`
	P99Ms float64 `json:"p99Ms"`
	MaxMs float64 `json:"maxMs"`
}

type SseSummary struct {
	PairsSubscribed   int          `json:"pairsSubscribed"`
	TrackedTransfers  int          `json:"trackedTransfers"`
	CompletedPairs    int          `json:"completedPairs"`
	MissingDeliveries int          `json:"missingDeliveries"`
	Within2sCount     int          `json:"within2sCount"`
	Within2sRatio     float64      `json:"within2sRatio"`
	EnCompleted       int          `json:"enCompleted"`
	ArCompleted       int          `json:"arCompleted"`
	EnStats           LatencyStats `json:"enStats"`
	ArStats           LatencyStats `json:"arStats"`
	AllStats          LatencyStats `json:"allStats"`
	ReconnectsTested  int          `json:"reconnectsTested"`
}

type HotspotSummary struct {
	Enabled             bool    `json:"enabled"`
	PrimaryBranchShare  float64 `json:"primaryBranchShare"`
	RaceAttempts        int     `json:"raceAttempts"`
	RaceSucceeded       int     `json:"raceSucceeded"`
	RaceBusinessDecline int     `json:"raceBusinessDeclines"`
	RaceTechnicalErrors int     `json:"raceTechnicalErrors"`
}

type SaturationStepResult struct {
	Step               int     `json:"step"`
	TargetRate         float64 `json:"targetRate"`
	AchievedRate       float64 `json:"achievedRate"`
	Scheduled          int     `json:"scheduled"`
	TechnicalErrors    int     `json:"technicalErrors"`
	TechnicalErrorRate float64 `json:"technicalErrorRate"`
	P99Ms              float64 `json:"p99Ms"`
	Passed             bool    `json:"passed"`
}

type FaultDrillSummary struct {
	Executed               bool   `json:"executed"`
	DropsInjected          int64  `json:"dropsInjected"`
	FirstAttemptDropErrs   int    `json:"firstAttemptDropErrs"`
	RetriedInstructionID   string `json:"retriedInstructionId,omitempty"`
	DuplicateEffectCheckOK bool   `json:"duplicateEffectCheckOk"`
}

type CapacityReport struct {
	TimestampUTC          string                 `json:"timestampUtc"`
	RunID                 string                 `json:"runId"`
	BaseURL               string                 `json:"baseUrl"`
	TargetRate            float64                `json:"targetRate"`
	AchievedCommandRate   float64                `json:"achievedCommandRate"`
	DurationSeconds       float64                `json:"durationSeconds"`
	Concurrency           int                    `json:"concurrency"`
	ScheduledCommands     int                    `json:"scheduledCommands"`
	DispatchedCommands    int                    `json:"dispatchedCommands"`
	LateDispatches        int                    `json:"lateDispatches"`
	SkippedDispatches     int                    `json:"skippedDispatches"`
	ReadsExecuted         int                    `json:"readsExecuted"`
	WriteTechnicalErrors  int                    `json:"writeTechnicalErrors"`
	ReadTechnicalErrors   int                    `json:"readTechnicalErrors"`
	TechnicalFailureRate  float64                `json:"technicalFailureRate"`
	BusinessDeclinesTotal int                    `json:"businessDeclinesTotal"`
	BusinessDeclinesByCode map[string]int        `json:"businessDeclinesByCode"`
	CommandsByKind        map[string]int         `json:"commandsByKind"`
	CommandsByBook        map[string]int         `json:"commandsByBook"`
	CommandsByLanguage    map[string]int         `json:"commandsByLanguage"`
	WriteLatency          LatencyStats           `json:"writeLatency"`
	ReadLatency           LatencyStats           `json:"readLatency"`
	LatencyByBook         map[string]LatencyStats `json:"latencyByBook"`
	LatencyByLanguage     map[string]LatencyStats `json:"latencyByLanguage"`
	SSE                   SseSummary             `json:"sse"`
	Hotspots              HotspotSummary         `json:"hotspots"`
	SaturationSteps       []SaturationStepResult `json:"saturationSteps,omitempty"`
	LastPassingRate       float64                `json:"lastPassingRate,omitempty"`
	FirstFailingRate      float64                `json:"firstFailingRate,omitempty"`
	RecoveryTechnicalErrs int                    `json:"recoveryTechnicalErrors"`
	FaultDrill            FaultDrillSummary      `json:"faultDrill"`
}
