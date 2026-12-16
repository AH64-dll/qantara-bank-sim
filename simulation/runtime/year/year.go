// Package year orchestrates multi-quarter accelerated institutional simulations (Milestone I2)
// over loopback Keycloak and InstitutionalServer APIs with optional durable gRPC pause/restart recovery.
package year

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	v1 "bank/contracts/generated/go"
)

type Mode string

const (
	ModeBaselineUninterrupted Mode = "baseline-uninterrupted"
	ModeBaselineResumed       Mode = "baseline-resumed"
	ModeStressDepositFlight   Mode = "stress-deposit-flight"
	ModeStressCreditLoss      Mode = "stress-credit-loss"
)

type Seed struct {
	RunID               string            `json:"runId"`
	Policy              string            `json:"policy"`
	BusinessDate        string            `json:"businessDate"`
	PeriodID            string            `json:"periodId"`
	BankCompanyID       string            `json:"bankCompanyId"`
	AuditCommitteeID    string            `json:"auditCommitteeId"`
	BoardMeetingID      string            `json:"boardMeetingId"`
	BranchAId           string            `json:"branchAId"`
	BranchBId           string            `json:"branchBId"`
	BranchCId           string            `json:"branchCId"`
	VaultAConvId        string            `json:"vaultAConvId"`
	VaultBConvId        string            `json:"vaultBConvId"`
	VaultAIslId         string            `json:"vaultAIslId"`
	TillAId             string            `json:"tillAId"`
	TillBId             string            `json:"tillBId"`
	AtmBId              string            `json:"atmBId"`
	ConvCollateralId    string            `json:"convCollateralId"`
	IslCollateralId     string            `json:"islCollateralId"`
	Hh01CardId          string            `json:"hh01CardId"`
	AmlCaseId           string            `json:"amlCaseId"`
	OpeningSha256       string            `json:"openingSha256"`
	Sh1PersonID         string            `json:"sh1PersonId"`
	ConvCapitalPiastres string            `json:"convCapitalPiastres"`
	IslCapitalPiastres  string            `json:"islCapitalPiastres"`
	Accounts            map[string]string `json:"accounts"`
	Parties             map[string]string `json:"parties"`
	Templates           map[string]string `json:"templates"`
	Actors              map[string]string `json:"actors"`
}

type UserCred struct {
	Username string `json:"username"`
	Subject  string `json:"subject"`
	Password string `json:"password"`
}

type RunReport struct {
	Mode                      Mode              `json:"mode"`
	RunID                     string            `json:"runId"`
	Policy                    string            `json:"policy"`
	FinalBusinessDate         string            `json:"finalBusinessDate"`
	LoanID                    string            `json:"loanId,omitempty"`
	LoanRateAfterShock        string            `json:"loanRateAfterShock,omitempty"`
	MurabahaID                string            `json:"murabahaId,omitempty"`
	MurabahaSalePrice         int64             `json:"murabahaSalePricePiastres,omitempty"`
	OverdraftID               string            `json:"overdraftId,omitempty"`
	PeerID                    string            `json:"peerId,omitempty"`
	ScheduleID                string            `json:"scheduleId,omitempty"`
	ComplaintID               string            `json:"complaintId,omitempty"`
	PreRestartTransferID      string            `json:"preRestartTransferId,omitempty"`
	PreRestartTransferKey     string            `json:"preRestartTransferKey,omitempty"`
	LastSnapshotID            string            `json:"lastSnapshotId,omitempty"`
	LastInquiryID             string            `json:"lastInquiryId,omitempty"`
	EscalationID              string            `json:"escalationId,omitempty"`
	SelfApprovalDenied        bool              `json:"selfApprovalDenied"`
	CR01RateRepriced          bool              `json:"cr01RateRepriced"`
	IS01RateShockRejected     bool              `json:"is01RateShockRejected"`
	ExecSuppressionDenied     bool              `json:"execSuppressionDenied"`
	AMLAccessDenied           bool              `json:"amlAccessDenied"`
	ExpiredPrivacyRejected    bool              `json:"expiredPrivacyRejected"`
	ConflictedAuditorRejected bool              `json:"conflictedAuditorRejected"`
	ExternalAuditFindingID    string            `json:"externalAuditFindingId,omitempty"`
	ForeignControllerDenied   bool              `json:"foreignControllerDenied"`
	IdempotentRetryMatched    bool              `json:"idempotentRetryMatched"`
	IlliquidityObserved       bool              `json:"illiquidityObserved"`
	ShockLcrBps               int64             `json:"shockLcrBps,omitempty"`
	ShockEquityPiastres       string            `json:"shockEquityPiastres,omitempty"`
	LiquidityRecovered        bool              `json:"liquidityRecovered"`
	RecoveredLcrBps           int64             `json:"recoveredLcrBps,omitempty"`
	InsolvencyObserved        bool              `json:"insolvencyObserved"`
	InsolventEquityPiastres   string            `json:"insolventEquityPiastres,omitempty"`
	InsolventLiquidPiastres   string            `json:"insolventLiquidPiastres,omitempty"`
	SolvencyRecovered         bool              `json:"solvencyRecovered"`
	RecoveredEquityPiastres   string            `json:"recoveredEquityPiastres,omitempty"`
	PauseCheckpointRef        string            `json:"pauseCheckpointRef,omitempty"`
	WorkerVersionAfterPause   uint64            `json:"workerVersionAfterPause,omitempty"`
	GovernanceVerified        bool              `json:"governanceVerified"`
	ExecutiveOverview         map[string]any    `json:"executiveOverview,omitempty"`
	QuarterEnds               map[string]string `json:"quarterEnds,omitempty"`
	CommandsExecuted          int               `json:"commandsExecuted"`
	CommandDigest             string            `json:"commandDigest"`
}

type JournalRow struct {
	Run          string `json:"run"`
	ID           string `json:"id"`
	Effect       string `json:"effect"`
	Kind         string `json:"kind"`
	Rule         string `json:"rule"`
	Period       string `json:"period"`
	BusinessDate string `json:"businessDate"`
	Description  string `json:"description"`
	Reciprocal   string `json:"reciprocal,omitempty"`
}

type LineRow struct {
	Run      string `json:"run"`
	Journal  string `json:"journal"`
	Seq      int    `json:"seq"`
	Book     string `json:"book"`
	GL       string `json:"gl"`
	Branch   string `json:"branch"`
	Side     string `json:"side"`
	Amount   int64  `json:"amount"`
	Account  string `json:"account,omitempty"`
	CashUnit string `json:"cashUnit,omitempty"`
	Contract string `json:"contract,omitempty"`
}

type ComparisonSummary struct {
	BaselineUninterruptedDigest string            `json:"baselineUninterruptedDigest"`
	BaselineResumedDigest       string            `json:"baselineResumedDigest"`
	BaselineTrialBalancesMatch  bool              `json:"baselineTrialBalancesMatch"`
	BaselineRetainedMatch       bool              `json:"baselineRetainedMatch"`
	Runs                        map[string]string `json:"runs"`
}

type Client struct {
	origin   string
	issuer   string
	seed     Seed
	users    map[string]UserCred
	tokens   map[string]string
	http     *http.Client
	cmdLog   []string
	cmdCount int
}

func isLoopbackURL(raw string) bool {
	u, err := url.Parse(raw)
	if err != nil {
		return false
	}
	return u.Scheme == "http" && (u.Hostname() == "127.0.0.1" || u.Hostname() == "localhost") && u.Port() != ""
}

// Connect authenticates required synthetic personas against loopback Keycloak.
func Connect(ctx context.Context, origin, issuer string, seed Seed, users map[string]UserCred) (*Client, error) {
	if !isLoopbackURL(origin) || !isLoopbackURL(issuer) {
		return nil, errors.New("loopback endpoints required")
	}
	c := &Client{
		origin: strings.TrimRight(origin, "/"),
		issuer: strings.TrimRight(issuer, "/"),
		seed:   seed,
		users:  users,
		tokens: make(map[string]string),
		http: &http.Client{
			Transport:     &http.Transport{Proxy: nil},
			Timeout:       30 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
	}
	for _, role := range []string{
		"tellerA", "tellerB", "branchMgrB", "staffOps", "corpPrep", "corpSign",
		"hh01", "hh02", "merch01", "treasuryDealer", "treasuryReviewer",
		"riskAnalyst", "headOfRisk", "complianceOfficer", "amlOfficer", "privacyOfficer",
		"financeMaker", "financeController", "internalAuditor", "extAud1", "extAud2",
		"shareholder1", "ceoExec", "supervisor", "simController", "nedChair",
	} {
		cred, ok := users[role]
		if !ok || cred.Username == "" || cred.Password == "" {
			return nil, fmt.Errorf("missing credentials for persona %s", role)
		}
		tok, err := c.fetchToken(ctx, cred)
		if err != nil {
			return nil, fmt.Errorf("authenticate %s: %w", role, err)
		}
		c.tokens[role] = tok
	}
	return c, nil
}

func (c *Client) fetchToken(ctx context.Context, cred UserCred) (string, error) {
	form := url.Values{
		"grant_type": {"password"},
		"client_id":  {"bank-web"},
		"username":   {cred.Username},
		"password":   {cred.Password},
	}
	req, err := http.NewRequestWithContext(ctx, "POST", c.issuer+"/protocol/openid-connect/token", strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	res, err := c.http.Do(req)
	if err != nil {
		return "", err
	}
	defer res.Body.Close()
	body, err := io.ReadAll(io.LimitReader(res.Body, 1<<20))
	if err != nil {
		return "", err
	}
	if res.StatusCode != 200 {
		return "", fmt.Errorf("keycloak token HTTP %d: %s", res.StatusCode, strings.TrimSpace(string(body)))
	}
	var out struct {
		Access string `json:"access_token"`
	}
	if err := json.Unmarshal(body, &out); err != nil || out.Access == "" {
		return "", errors.New("missing access_token in keycloak response")
	}
	return out.Access, nil
}

func (c *Client) do(ctx context.Context, role, method, path, key string, body any, allowedStatuses ...int) (int, []byte, error) {
	tok, ok := c.tokens[role]
	if !ok {
		return 0, nil, fmt.Errorf("unauthenticated role %s", role)
	}
	var r io.Reader
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			return 0, nil, err
		}
		r = bytes.NewReader(raw)
	} else if method == "POST" {
		r = strings.NewReader("{}")
	}
	req, err := http.NewRequestWithContext(ctx, method, c.origin+path, r)
	if err != nil {
		return 0, nil, err
	}
	req.Header.Set("Authorization", "Bearer "+tok)
	if method == "POST" {
		req.Header.Set("Content-Type", "application/json")
		if key == "" {
			return 0, nil, fmt.Errorf("idempotency key required for %s %s", method, path)
		}
		req.Header.Set("Idempotency-Key", key)
	}
	res, err := c.http.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer res.Body.Close()
	respBytes, err := io.ReadAll(io.LimitReader(res.Body, 4<<20))
	if err != nil {
		return res.StatusCode, nil, err
	}
	c.cmdCount++
	c.cmdLog = append(c.cmdLog, fmt.Sprintf("%s:%s:%s:%s:%d", role, method, path, key, res.StatusCode))
	for _, st := range allowedStatuses {
		if res.StatusCode == st {
			return res.StatusCode, respBytes, nil
		}
	}
	return res.StatusCode, respBytes, fmt.Errorf("%s %s (role=%s, key=%s) returned HTTP %d: %s",
		method, path, role, key, res.StatusCode, strings.TrimSpace(string(respBytes)))
}

func (c *Client) postJSON(ctx context.Context, role, path, key string, body any, out any) error {
	_, raw, err := c.do(ctx, role, "POST", path, key, body, 200, 201, 202)
	if err != nil {
		return err
	}
	if out != nil {
		if err := json.Unmarshal(raw, out); err != nil {
			return fmt.Errorf("decode %s: %w (%s)", path, err, string(raw))
		}
	}
	return nil
}

func (c *Client) getJSON(ctx context.Context, role, path string, out any) error {
	_, raw, err := c.do(ctx, role, "GET", path, "", nil, 200)
	if err != nil {
		return err
	}
	if out != nil {
		if err := json.Unmarshal(raw, out); err != nil {
			return fmt.Errorf("decode %s: %w", path, err)
		}
	}
	return nil
}

func (c *Client) openPeriodAndAdvanceClock(ctx context.Context, businessDate, instantUTC, key string) (string, error) {
	var opened struct {
		ID           string `json:"id"`
		BusinessDate string `json:"businessDate"`
		State        string `json:"state"`
	}
	if err := c.postJSON(ctx, "simController", "/v1/institutional/periods/open", key+"-open", map[string]any{
		"businessDate": businessDate,
		"instant":      instantUTC,
	}, &opened); err != nil {
		return "", err
	}
	if err := c.postJSON(ctx, "simController", "/v1/simulation/clock", key+"-clk", map[string]any{
		"businessDate": businessDate,
		"instant":      instantUTC,
	}, nil); err != nil {
		return "", err
	}
	return opened.ID, nil
}

func (c *Client) closeQuarterAndAdvance(ctx context.Context, periodID, cycleKind, cutoffUTC, nextDate, nextInstantUTC, key string) (string, error) {
	var job struct {
		ID    string `json:"id"`
		State string `json:"state"`
	}
	if err := c.postJSON(ctx, "financeController", "/v1/institutional/close/cycle", key, map[string]any{
		"periodId":         periodID,
		"branchId":         c.seed.BranchAId,
		"cycleKind":        cycleKind,
		"cutoff":           cutoffUTC,
		"openNextPeriod":   true,
		"nextBusinessDate": nextDate,
	}, &job); err != nil {
		return "", err
	}
	if job.State != "COMPLETED" {
		return "", fmt.Errorf("close cycle %s expected COMPLETED, got %s", cycleKind, job.State)
	}
	if err := c.postJSON(ctx, "simController", "/v1/simulation/clock", key+"-clk", map[string]any{
		"businessDate": nextDate,
		"instant":      nextInstantUTC,
	}, nil); err != nil {
		return "", err
	}
	var simState struct {
		OpenPeriodID string `json:"openPeriodId"`
	}
	if err := c.getJSON(ctx, "simController", "/v1/simulation/state", &simState); err != nil {
		return "", err
	}
	return simState.OpenPeriodID, nil
}

// RunBaselinePart1 executes opening roll, full Q1 multi-rail + P2 + CR01/IS01 flows, Q1 close,
// and pre-pause Q2 operations. Both baseline-uninterrupted and baseline-resumed use identical
// business keys so their ledger postings match identically.
func RunBaselinePart1(
	ctx context.Context,
	c *Client,
	peerBin, peerDir string,
	state *RunReport,
) error {
	state.Mode = Mode(state.Mode)
	state.RunID = c.seed.RunID
	state.Policy = c.seed.Policy
	if state.QuarterEnds == nil {
		state.QuarterEnds = map[string]string{}
	}

	// 1. Seal opening day 2026-01-01 -> open Q1 2026-03-31
	q1PeriodID, err := c.openPeriodAndAdvanceClock(ctx, "2026-03-31", "2026-03-31T08:00:00Z", "base-open-q1")
	if err != nil {
		return fmt.Errorf("open Q1: %w", err)
	}
	state.QuarterEnds["Q1"] = q1PeriodID

	// 2. Corporate Payroll + Self-Approval Denial
	var payResp v1.PayrollResponse
	if err := c.postJSON(ctx, "corpPrep", "/v1/payroll", "base-q1-payroll", v1.PayrollRequest{
		ClientInstructionId: "base-q1-payroll",
		DebitAccountId:      c.seed.Accounts["corp01"],
		Items: []v1.PayrollItem{
			{ItemId: "emp-1", CreditAccountId: c.seed.Accounts["hh01Conv"], Amount: v1.Money{Currency: "EGP", Piastres: "250000"}},
			{ItemId: "emp-2", CreditAccountId: c.seed.Accounts["hh02Conv"], Amount: v1.Money{Currency: "EGP", Piastres: "150000"}},
		},
	}, &payResp); err != nil {
		return fmt.Errorf("payroll submit: %w", err)
	}
	st, _, err := c.do(ctx, "corpPrep", "POST", "/v1/payroll/"+payResp.InstructionId+"/approvals", "base-q1-payroll-self",
		v1.ApprovalRequest{Revision: payResp.Revision, Decision: "APPROVE"}, 403, 409)
	if err != nil {
		return fmt.Errorf("self-approval negative test: %w", err)
	}
	state.SelfApprovalDenied = st == 403 || st == 409
	if err := c.postJSON(ctx, "corpSign", "/v1/payroll/"+payResp.InstructionId+"/approvals", "base-q1-payroll-app",
		v1.ApprovalRequest{Revision: payResp.Revision, Decision: "APPROVE"}, nil); err != nil {
		return fmt.Errorf("payroll approve: %w", err)
	}

	// 3. Retail Transfer + Full Reversal
	var xferInst v1.Instruction
	if err := c.postJSON(ctx, "hh01", "/v1/transfers", "base-q1-xfer", v1.TransferRequest{
		ClientInstructionId: "base-q1-xfer",
		DebitAccountId:      c.seed.Accounts["hh01Conv"],
		CreditAccountId:     c.seed.Accounts["hh02Conv"],
		Amount:              v1.Money{Currency: "EGP", Piastres: "100000"},
	}, &xferInst); err != nil {
		return fmt.Errorf("retail transfer: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/instructions/"+xferInst.InstructionId+"/reversals", "base-q1-xfer-rev", v1.ReversalRequest{
		ClientInstructionId: "base-q1-xfer-rev",
		Amount:              v1.Money{Currency: "EGP", Piastres: "100000"},
		Reason:              "Customer-requested reversal",
	}, nil); err != nil {
		return fmt.Errorf("reversal: %w", err)
	}

	// 4. Teller Cash Deposit / Withdrawal + Count Review
	if err := c.postJSON(ctx, "tellerA", "/v1/tills/"+c.seed.TillAId+"/deposits", "base-q1-tdep", v1.TillMovement{
		ClientInstructionId: "base-q1-tdep",
		AccountReference:    c.seed.Accounts["hh01Conv"],
		Amount:              v1.Money{Currency: "EGP", Piastres: "50000"},
	}, nil); err != nil {
		return fmt.Errorf("tillA deposit: %w", err)
	}
	if err := c.postJSON(ctx, "tellerB", "/v1/tills/"+c.seed.TillBId+"/withdrawals", "base-q1-twd", v1.TillMovement{
		ClientInstructionId: "base-q1-twd",
		AccountReference:    c.seed.Accounts["hh02Conv"],
		Amount:              v1.Money{Currency: "EGP", Piastres: "20000"},
	}, nil); err != nil {
		return fmt.Errorf("tillB withdrawal: %w", err)
	}
	var tillStatus v1.TillStatus
	if err := c.getJSON(ctx, "tellerA", "/v1/tills/"+c.seed.TillAId, &tillStatus); err != nil {
		return fmt.Errorf("read tillA: %w", err)
	}
	var countView v1.TillReconciliation
	if err := c.postJSON(ctx, "tellerA", "/v1/tills/"+c.seed.TillAId+"/counts", "base-q1-tcnt", v1.TillCount{
		BusinessDate:    "2026-03-31",
		Attempt:         1,
		CountedPiastres: tillStatus.BalancePiastres,
	}, &countView); err != nil {
		return fmt.Errorf("record tillA count: %w", err)
	}
	if err := c.postJSON(ctx, "financeController", "/v1/cash-counts/"+countView.CashCountId+"/reviews", "base-q1-trev",
		v1.TillReview{Note: "Q1 till reconciliation reviewed"}, nil); err != nil {
		return fmt.Errorf("review tillA count: %w", err)
	}

	// 5. Card Authorize -> Capture -> Settle -> Partial Refund
	var cardAuth struct {
		ID            string `json:"id"`
		InstructionId string `json:"instructionId"`
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/cards/authorizations", "base-q1-card-auth", map[string]any{
		"cardId":         c.seed.Hh01CardId,
		"authCode":       "AUTH-Q1-01",
		"merchantRef":    "MERCH-SIM-01",
		"amountPiastres": 150000,
	}, &cardAuth); err != nil {
		return fmt.Errorf("card auth: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/cards/authorizations/"+cardAuth.ID+"/captures", "base-q1-card-cap", map[string]any{
		"operationRef":     "CAP-Q1-01",
		"amountPiastres":   150000,
		"releaseRemainder": true,
	}, nil); err != nil {
		return fmt.Errorf("card capture: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/cards/authorizations/"+cardAuth.ID+"/settle", "base-q1-card-set", map[string]any{
		"operationRef":   "SET-Q1-01",
		"amountPiastres": 150000,
	}, nil); err != nil {
		return fmt.Errorf("card settle: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/cards/authorizations/"+cardAuth.ID+"/refunds", "base-q1-card-ref", map[string]any{
		"operationRef":   "REF-Q1-01",
		"amountPiastres": 50000,
	}, nil); err != nil {
		return fmt.Errorf("card refund: %w", err)
	}

	// 6. ATM Reserve/Confirm + Ambiguous/Resolve
	var atm1, atm2 struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "tellerB", "/v1/atm/reserve", "base-q1-atm1", map[string]any{
		"cashUnitId":     c.seed.AtmBId,
		"accountId":      c.seed.Accounts["hh02Conv"],
		"terminalRef":    "ATM-B-01",
		"amountPiastres": 50000,
	}, &atm1); err != nil {
		return fmt.Errorf("atm1 reserve: %w", err)
	}
	if err := c.postJSON(ctx, "tellerB", "/v1/atm/"+atm1.ID+"/confirm", "base-q1-atm1-c", map[string]any{}, nil); err != nil {
		return fmt.Errorf("atm1 confirm: %w", err)
	}
	if err := c.postJSON(ctx, "tellerB", "/v1/atm/reserve", "base-q1-atm2", map[string]any{
		"cashUnitId":     c.seed.AtmBId,
		"accountId":      c.seed.Accounts["hh02Conv"],
		"terminalRef":    "ATM-B-02",
		"amountPiastres": 30000,
	}, &atm2); err != nil {
		return fmt.Errorf("atm2 reserve: %w", err)
	}
	if err := c.postJSON(ctx, "tellerB", "/v1/atm/"+atm2.ID+"/ambiguous", "base-q1-atm2-a", map[string]any{
		"caseOwnerActorId": c.seed.Actors["branchMgrB"],
	}, nil); err != nil {
		return fmt.Errorf("atm2 ambiguous: %w", err)
	}
	if err := c.postJSON(ctx, "branchMgrB", "/v1/atm/"+atm2.ID+"/resolve", "base-q1-atm2-r", map[string]any{
		"terminalJournalRef": "ATM-JRN-Q1-02",
		"confirmedDispensed": true,
	}, nil); err != nil {
		return fmt.Errorf("atm2 resolve: %w", err)
	}

	// 7. Recurring Bill Schedule Execute + Cancel (using distinct SIM-PEER-BILL)
	var sched struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "hh01", "/v1/bills/schedules", "base-q1-bill", map[string]any{
		"clientScheduleId": "base-q1-bill",
		"sourceAccountId":  c.seed.Accounts["hh01Conv"],
		"billerCode":       "EG-ELEC",
		"billerRef":        "METER-HH01",
		"peerCode":         "SIM-PEER-BILL",
		"rail":             "INSTANT",
		"amountPiastres":   30000,
		"cadence":          "MONTHLY",
		"startDate":        "2026-03-31",
	}, &sched); err != nil {
		return fmt.Errorf("bill schedule create: %w", err)
	}
	state.ScheduleID = sched.ID
	if err := c.postJSON(ctx, "staffOps", "/v1/bills/schedules/"+sched.ID+"/execute", "base-q1-bill-ex", map[string]any{
		"scheduledDate": "2026-03-31",
		"adapter":       "SIM-IPN-01",
	}, nil); err != nil {
		return fmt.Errorf("bill execute: %w", err)
	}
	if err := c.postJSON(ctx, "hh01", "/v1/bills/schedules/"+sched.ID+"/cancel", "base-q1-bill-cx", map[string]any{}, nil); err != nil {
		return fmt.Errorf("bill cancel: %w", err)
	}

	// 8. Outgoing Peer Settlement + Independent peerledger CLI Reconcile
	var peerPay struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/peers/outgoing", "base-q1-peer", map[string]any{
		"sourceAccountId": c.seed.Accounts["corp01"],
		"rail":            "INSTANT",
		"adapter":         "SIM-IPN-01",
		"peerCode":        "SIM-PEER-01",
		"externalRef":     "BASE-Q1-EXT-01",
		"amountPiastres":  120000,
	}, &peerPay); err != nil {
		return fmt.Errorf("peer outgoing: %w", err)
	}
	state.PeerID = peerPay.ID
	if err := c.postJSON(ctx, "staffOps", "/v1/peers/outgoing/"+peerPay.ID+"/settle", "base-q1-peer-set", map[string]any{
		"peerRef":        "PEER-Q1-01",
		"settlementDate": "2026-03-31",
	}, nil); err != nil {
		return fmt.Errorf("peer settle: %w", err)
	}
	if err := reconcileViaPeerCLI(ctx, c, peerBin, peerDir, "BASE-Q1-EXT-01", "PEER-Q1-01", 120000); err != nil {
		return fmt.Errorf("peerledger reconcile: %w", err)
	}

	// 9. Customer Complaint + Linked J05 Dispute Refund (EG10 separation of duties)
	var comp struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "hh01", "/v1/complaints", "base-q1-cmp", map[string]any{
		"clientComplaintId":      "base-q1-cmp",
		"customerPersonId":       c.seed.Parties["hh01"],
		"accountId":              c.seed.Accounts["hh01Conv"],
		"originalInstructionId":  cardAuth.InstructionId,
		"disputedAmountPiastres": 10000,
		"caseOwnerActorId":       c.seed.Actors["staffOps"],
	}, &comp); err != nil {
		return fmt.Errorf("complaint open: %w", err)
	}
	state.ComplaintID = comp.ID
	if err := c.postJSON(ctx, "staffOps", "/v1/complaints/"+comp.ID+"/respond", "base-q1-cmp-rsp", map[string]any{"decision": "PARTIAL"}, nil); err != nil {
		return fmt.Errorf("complaint respond: %w", err)
	}
	if err := c.postJSON(ctx, "hh01", "/v1/complaints/"+comp.ID+"/object", "base-q1-cmp-obj", map[string]any{}, nil); err != nil {
		return fmt.Errorf("complaint object: %w", err)
	}
	if err := c.postJSON(ctx, "branchMgrB", "/v1/complaints/"+comp.ID+"/second-review", "base-q1-cmp-2nd", map[string]any{"decision": "UPHELD"}, nil); err != nil {
		return fmt.Errorf("complaint second-review: %w", err)
	}
	if err := c.postJSON(ctx, "financeController", "/v1/complaints/"+comp.ID+"/refund", "base-q1-cmp-ref", map[string]any{"refundPiastres": 10000, "postingRule": "J05"}, nil); err != nil {
		return fmt.Errorf("complaint refund: %w", err)
	}

	// 10. Conventional CR01 Loan -> Accrue -> Collect -> Rate-Shock Reprice
	var cr01 struct {
		ID   string          `json:"id"`
		Rate json.RawMessage `json:"rate"`
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/conv-loans", "base-q1-cr01", map[string]any{
		"productCode":       "CR01",
		"contractRef":       "CR01-CORP-Q1",
		"templateId":        c.seed.Templates["cr01Conv"],
		"accountId":         c.seed.Accounts["corp01"],
		"obligorCompanyId":  c.seed.Parties["employerCo"],
		"principalPiastres": 500000000,
		"annualRate":        "0.10",
		"startDate":         "2026-01-01",
		"installmentCount":  4,
	}, &cr01); err != nil {
		return fmt.Errorf("CR01 originate: %w", err)
	}
	state.LoanID = cr01.ID
	if err := c.postJSON(ctx, "staffOps", "/v1/products/conv-loans/"+cr01.ID+"/accrue", "base-q1-cr01-acc", map[string]any{
		"accrualDate": "2026-03-31",
		"daysElapsed": 30,
	}, nil); err != nil {
		return fmt.Errorf("CR01 Q1 accrue: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/conv-loans/"+cr01.ID+"/collect", "base-q1-cr01-col", map[string]any{
		"paymentRef":      "PAY-Q1-1",
		"paymentPiastres": 50000000,
	}, nil); err != nil {
		return fmt.Errorf("CR01 Q1 collect: %w", err)
	}
	var cr01Repriced struct {
		Rate any `json:"rate"`
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/conv-loans/"+cr01.ID+"/rate", "base-q1-cr01-rate", map[string]any{
		"newAnnualRate": "0.14",
		"causalEventId": "BASE-RATE-Q1",
	}, &cr01Repriced); err != nil {
		return fmt.Errorf("CR01 reprice: %w", err)
	}
	state.LoanRateAfterShock = fmt.Sprint(cr01Repriced.Rate)
	state.CR01RateRepriced = strings.HasPrefix(state.LoanRateAfterShock, "0.14")

	// 11. Islamic Murabaha IS01 -> Acquire -> Possess -> Sale -> Profit -> Collect + Rate Shock REJECTION
	var murAsset struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/murabaha/acquire", "base-q1-is-acq", map[string]any{
		"branchId":     c.seed.BranchAId,
		"assetTag":     "MUR-ASSET-Q1",
		"supplierRef":  "SIM-SUPPLIER-01",
		"costPiastres": 200000000,
	}, &murAsset); err != nil {
		return fmt.Errorf("IS01 acquire: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/murabaha/assets/"+murAsset.ID+"/possess", "base-q1-is-pos", map[string]any{
		"branchId": c.seed.BranchAId,
	}, nil); err != nil {
		return fmt.Errorf("IS01 possess: %w", err)
	}
	var is01 struct {
		ID               string `json:"id"`
		PrincipalPiastres int64  `json:"principalPiastres"`
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/murabaha/sale", "base-q1-is-sale", map[string]any{
		"contractRef":       "IS01-HH01-Q1",
		"templateId":        c.seed.Templates["is01Isl"],
		"accountId":         c.seed.Accounts["hh01Isl"],
		"obligorPersonId":   c.seed.Parties["hh01"],
		"assetId":           murAsset.ID,
		"salePricePiastres": 220000000,
		"startDate":         "2026-01-01",
		"installmentCount":  10,
	}, &is01); err != nil {
		return fmt.Errorf("IS01 sale: %w", err)
	}
	state.MurabahaID = is01.ID
	state.MurabahaSalePrice = 220000000
	if err := c.postJSON(ctx, "staffOps", "/v1/products/murabaha/"+is01.ID+"/profit", "base-q1-is-prof", map[string]any{
		"cutoffDate":            "2026-03-31",
		"profitReleasePiastres": 4000000,
	}, nil); err != nil {
		return fmt.Errorf("IS01 Q1 profit: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/murabaha/"+is01.ID+"/collect", "base-q1-is-col", map[string]any{
		"paymentRef":      "MUR-Q1-1",
		"paymentPiastres": 22000000,
	}, nil); err != nil {
		return fmt.Errorf("IS01 Q1 collect: %w", err)
	}
	stIS, _, err := c.do(ctx, "staffOps", "POST", "/v1/products/murabaha/"+is01.ID+"/rate-shock", "base-q1-is-shock", map[string]any{
		"attemptedRate": "0.18",
	}, 409, 422)
	if err != nil {
		return fmt.Errorf("IS01 rate shock rejection probe: %w", err)
	}
	state.IS01RateShockRejected = stIS == 409 || stIS == 422

	// 12. Conventional CR03 Overdraft -> Spend into GL 1220 overdraft -> Deposit -> Sweep
	var cr03 struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/overdrafts", "base-q1-cr03", map[string]any{
		"contractRef":            "CR03-HH01-Q1",
		"templateId":             c.seed.Templates["cr03Conv"],
		"accountId":              c.seed.Accounts["hh01Conv"],
		"obligorPersonId":        c.seed.Parties["hh01"],
		"overdraftLimitPiastres": 50000000,
		"annualRate":             "0.12",
		"startDate":              "2026-01-01",
		"endDate":                "2027-01-01",
	}, &cr03); err != nil {
		return fmt.Errorf("CR03 open: %w", err)
	}
	state.OverdraftID = cr03.ID
	if err := c.postJSON(ctx, "staffOps", "/v1/products/overdrafts/"+cr03.ID+"/spend", "base-q1-cr03-sp", map[string]any{
		"recipientAccountId": c.seed.Accounts["merch01"],
		"spendRef":           "OD-SP-Q1",
		"amountPiastres":     15000000,
	}, nil); err != nil {
		return fmt.Errorf("CR03 spend: %w", err)
	}
	if err := c.postJSON(ctx, "tellerA", "/v1/tills/"+c.seed.TillAId+"/deposits", "base-q1-cr03-dep", v1.TillMovement{
		ClientInstructionId: "base-q1-cr03-dep",
		AccountReference:    c.seed.Accounts["hh01Conv"],
		Amount:              v1.Money{Currency: "EGP", Piastres: "10000000"},
	}, nil); err != nil {
		return fmt.Errorf("CR03 pre-sweep deposit: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/overdrafts/"+cr03.ID+"/sweep", "base-q1-cr03-sw", map[string]any{
		"sweepRef":         "OD-SW-Q1",
		"maxSweepPiastres": 10000000,
	}, nil); err != nil {
		return fmt.Errorf("CR03 sweep: %w", err)
	}

	// 13. Q1 Close -> Open Q2 (2026-06-30)
	q2PeriodID, err := c.closeQuarterAndAdvance(ctx, q1PeriodID, "QUARTER_CLOSE",
		"2026-03-31T18:00:00Z", "2026-06-30", "2026-06-30T08:00:00Z", "base-q1-close")
	if err != nil {
		return fmt.Errorf("Q1 close: %w", err)
	}
	state.QuarterEnds["Q2"] = q2PeriodID

	// 14. Q2 Pre-Pause Operations + In-Flight Transfer
	if err := c.postJSON(ctx, "staffOps", "/v1/products/conv-loans/"+state.LoanID+"/accrue", "base-q2-cr01-acc", map[string]any{
		"accrualDate": "2026-06-30",
		"daysElapsed": 30,
	}, nil); err != nil {
		return fmt.Errorf("CR01 Q2 accrue: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/murabaha/"+state.MurabahaID+"/profit", "base-q2-is-prof", map[string]any{
		"cutoffDate":            "2026-06-30",
		"profitReleasePiastres": 4000000,
	}, nil); err != nil {
		return fmt.Errorf("IS01 Q2 profit: %w", err)
	}
	if err := c.postJSON(ctx, "treasuryDealer", "/v1/institutional/treasury/placements", "base-q2-plc", map[string]any{
		"placementRef":      "PLC-BASE-Q2",
		"book":              "CONV",
		"branchId":          c.seed.BranchAId,
		"kind":              "INTERBANK_PLACEMENT",
		"counterpartyRef":   "SIM-PEER-01",
		"principalPiastres": 1000000000,
		"faceValuePiastres": 1000000000,
		"annualRate":        "0.09",
		"maturityDate":      "2026-09-28",
	}, nil); err != nil {
		return fmt.Errorf("Q2 treasury placement: %w", err)
	}
	var inFlight v1.Instruction
	if err := c.postJSON(ctx, "hh01", "/v1/transfers", "base-q2-inflight-xfer", v1.TransferRequest{
		ClientInstructionId: "base-q2-inflight-xfer",
		DebitAccountId:      c.seed.Accounts["hh01Conv"],
		CreditAccountId:     c.seed.Accounts["hh02Conv"],
		Amount:              v1.Money{Currency: "EGP", Piastres: "25000"},
	}, &inFlight); err != nil {
		return fmt.Errorf("Q2 in-flight transfer: %w", err)
	}
	state.PreRestartTransferID = inFlight.InstructionId
	state.PreRestartTransferKey = "base-q2-inflight-xfer"
	state.CommandsExecuted += c.cmdCount
	return nil
}

// RunBaselinePart2 completes idempotency verification (for baseline-resumed), Q2 close, Q3 operations
// + governance/EG controls, Q3 close, Q4 accrual/profit, external audit, and Year-End close (2026-12-31 -> 2027-01-01).
func RunBaselinePart2(ctx context.Context, c *Client, state *RunReport, verifyIdempotentRetry bool) error {
	if verifyIdempotentRetry {
		var retryInst v1.Instruction
		if err := c.postJSON(ctx, "hh01", "/v1/transfers", state.PreRestartTransferKey, v1.TransferRequest{
			ClientInstructionId: state.PreRestartTransferKey,
			DebitAccountId:      c.seed.Accounts["hh01Conv"],
			CreditAccountId:     c.seed.Accounts["hh02Conv"],
			Amount:              v1.Money{Currency: "EGP", Piastres: "25000"},
		}, &retryInst); err != nil {
			return fmt.Errorf("idempotent retry after restart: %w", err)
		}
		if retryInst.InstructionId != state.PreRestartTransferID {
			return fmt.Errorf("idempotent retry returned %s instead of %s", retryInst.InstructionId, state.PreRestartTransferID)
		}
		state.IdempotentRetryMatched = true
	}

	// Q2 Close -> Open Q3 (2026-09-30)
	q3PeriodID, err := c.closeQuarterAndAdvance(ctx, state.QuarterEnds["Q2"], "QUARTER_CLOSE",
		"2026-06-30T18:00:00Z", "2026-09-30", "2026-09-30T08:00:00Z", "base-q2-close")
	if err != nil {
		return fmt.Errorf("Q2 close: %w", err)
	}
	state.QuarterEnds["Q3"] = q3PeriodID

	// Q3 Operations
	if err := c.postJSON(ctx, "staffOps", "/v1/products/conv-loans/"+state.LoanID+"/accrue", "base-q3-cr01-acc", map[string]any{
		"accrualDate": "2026-09-30",
		"daysElapsed": 30,
	}, nil); err != nil {
		return fmt.Errorf("CR01 Q3 accrue: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/conv-loans/"+state.LoanID+"/collect", "base-q3-cr01-col", map[string]any{
		"paymentRef":      "PAY-Q3-1",
		"paymentPiastres": 50000000,
	}, nil); err != nil {
		return fmt.Errorf("CR01 Q3 collect: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/murabaha/"+state.MurabahaID+"/profit", "base-q3-is-prof", map[string]any{
		"cutoffDate":            "2026-09-30",
		"profitReleasePiastres": 4000000,
	}, nil); err != nil {
		return fmt.Errorf("IS01 Q3 profit: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/murabaha/"+state.MurabahaID+"/collect", "base-q3-is-col", map[string]any{
		"paymentRef":      "MUR-Q3-1",
		"paymentPiastres": 22000000,
	}, nil); err != nil {
		return fmt.Errorf("IS01 Q3 collect: %w", err)
	}

	// Institutional Governance & Egyptian Control Proves (EG03, EG05, EG07, EG08, EG09)
	stSup, _, err := c.do(ctx, "ceoExec", "POST", "/v1/institutional/risk/suppress", "base-q3-sup", map[string]any{
		"reason": "Simulated executive suppression probe",
	}, 403)
	if err != nil {
		return fmt.Errorf("EG03/EG08 suppression probe: %w", err)
	}
	state.ExecSuppressionDenied = stSup == 403

	stAml, _, err := c.do(ctx, "tellerA", "GET", "/v1/institutional/aml/cases", "", nil, 403)
	if err != nil {
		return fmt.Errorf("EG09 non-AML denial probe: %w", err)
	}
	state.AMLAccessDenied = stAml == 403
	if err := c.postJSON(ctx, "amlOfficer", "/v1/institutional/aml/cases", "base-q3-aml", map[string]any{
		"caseRef":         "SIM-AML-Q3-01",
		"subjectPartyId":  c.seed.Parties["merch01"],
		"findingsSummary": "Simulated Q3 FIU report (synthetic)",
	}, nil); err != nil {
		return fmt.Errorf("AML officer report: %w", err)
	}

	stPriv, _, err := c.do(ctx, "privacyOfficer", "POST", "/v1/institutional/privacy/disclosures", "base-q3-priv-exp", map[string]any{
		"accountId":   c.seed.Accounts["closed01"],
		"legalGround": "COURT_ORDER_SIM",
		"expiresAt":   "2026-09-29T00:00:00Z",
	}, 422)
	if err != nil {
		return fmt.Errorf("EG07 expired disclosure probe: %w", err)
	}
	state.ExpiredPrivacyRejected = stPriv == 422
	if err := c.postJSON(ctx, "privacyOfficer", "/v1/institutional/privacy/disclosures", "base-q3-priv-ok", map[string]any{
		"accountId":   c.seed.Accounts["closed01"],
		"legalGround": "COURT_ORDER_SIM",
		"expiresAt":   "2026-10-05T00:00:00Z",
	}, nil); err != nil {
		return fmt.Errorf("EG07 valid disclosure: %w", err)
	}

	// Q3 Close -> Open Q4 (2026-12-31)
	q4PeriodID, err := c.closeQuarterAndAdvance(ctx, state.QuarterEnds["Q3"], "QUARTER_CLOSE",
		"2026-09-30T18:00:00Z", "2026-12-31", "2026-12-31T08:00:00Z", "base-q3-close")
	if err != nil {
		return fmt.Errorf("Q3 close: %w", err)
	}
	state.QuarterEnds["Q4"] = q4PeriodID

	// Q4 Accrual & Profit + Risk + Snapshot + External Audit + Direct Serious Finding (EG05)
	if err := c.postJSON(ctx, "staffOps", "/v1/products/conv-loans/"+state.LoanID+"/accrue", "base-q4-cr01-acc", map[string]any{
		"accrualDate": "2026-12-31",
		"daysElapsed": 30,
	}, nil); err != nil {
		return fmt.Errorf("CR01 Q4 accrue: %w", err)
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/murabaha/"+state.MurabahaID+"/profit", "base-q4-is-prof", map[string]any{
		"cutoffDate":            "2026-12-31",
		"profitReleasePiastres": 4000000,
	}, nil); err != nil {
		return fmt.Errorf("IS01 Q4 profit: %w", err)
	}
	if err := c.postJSON(ctx, "headOfRisk", "/v1/institutional/risk/evaluate", "base-q4-risk", map[string]any{
		"book":     "CONSOLIDATED",
		"asOfDate": "2026-12-31",
	}, nil); err != nil {
		return fmt.Errorf("Q4 risk eval: %w", err)
	}

	var snapBundle struct {
		Snapshot struct {
			ID string `json:"id"`
		} `json:"snapshot"`
	}
	if err := c.postJSON(ctx, "financeController", "/v1/institutional/snapshots", "base-q4-snap", map[string]any{
		"periodId": q4PeriodID,
		"cutoff":   "2026-12-31T16:00:00Z",
		"phase":    "INTERIM_PUBLISHED",
	}, &snapBundle); err != nil {
		return fmt.Errorf("Q4 snapshot generate: %w", err)
	}
	state.LastSnapshotID = snapBundle.Snapshot.ID
	if err := c.postJSON(ctx, "financeController", "/v1/institutional/snapshots/"+state.LastSnapshotID+"/publish", "base-q4-pub", map[string]any{}, nil); err != nil {
		return fmt.Errorf("Q4 snapshot publish: %w", err)
	}

	stAudConflict, _, err := c.do(ctx, "shareholder1", "POST", "/v1/institutional/snapshots/"+state.LastSnapshotID+"/inspect", "base-q4-sh-aud", map[string]any{
		"inspectorRole": "EXTERNAL_AUDITOR",
	}, 403)
	if err != nil {
		return fmt.Errorf("EG05 unauthorized shareholder inspect rejection: %w", err)
	}
	stShAppoint, shAppointBody, err := c.do(ctx, "nedChair", "POST", "/v1/institutional/governance/auditors/appoint", "base-q4-sh-appoint", map[string]any{
		"auditorPersonId": c.seed.Sh1PersonID,
		"bankCompanyId":   c.seed.BankCompanyID,
		"auditCommitteeId": c.seed.AuditCommitteeID,
		"auditMeetingId":  c.seed.BoardMeetingID,
		"firmRef":         "CONFLICTED-SH1-FIRM",
		"appointedDate":   "2026-01-01",
		"termUntil":       "2027-01-01",
	}, 403)
	if err != nil {
		return fmt.Errorf("EG05 conflicted auditor appointment rejection: %w", err)
	}
	if !strings.Contains(string(shAppointBody), "AUDITOR_INDEPENDENCE_VIOLATION") {
		return fmt.Errorf("expected AUDITOR_INDEPENDENCE_VIOLATION for conflicted shareholder auditor appointment, got %s", string(shAppointBody))
	}
	state.ConflictedAuditorRejected = stAudConflict == 403 && stShAppoint == 403

	if err := c.postJSON(ctx, "extAud1", "/v1/institutional/snapshots/"+state.LastSnapshotID+"/inspect", "base-q4-ea1-insp", map[string]any{
		"inspectorRole": "EXTERNAL_AUDITOR",
	}, nil); err != nil {
		return fmt.Errorf("extAud1 inspect: %w", err)
	}
	var finding struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "extAud1", "/v1/institutional/supervision/serious-findings", "base-q4-ea1-find", map[string]any{
		"snapshotId":  state.LastSnapshotID,
		"findingText": "EG05 verified serious finding channel test (simulated Q4 audit)",
	}, &finding); err != nil {
		return fmt.Errorf("extAud1 serious finding: %w", err)
	}
	state.ExternalAuditFindingID = finding.ID
	state.LastInquiryID = finding.ID
	if err := c.postJSON(ctx, "financeController", "/v1/institutional/supervision/inquiries/"+finding.ID+"/respond", "base-q4-find-rsp", map[string]any{
		"responseText": "Verified Q4 remediation response against published snapshot.",
	}, nil); err != nil {
		return fmt.Errorf("finding respond: %w", err)
	}
	if err := c.postJSON(ctx, "supervisor", "/v1/institutional/supervision/inquiries/"+finding.ID+"/retest", "base-q4-find-ret", map[string]any{}, nil); err != nil {
		return fmt.Errorf("finding retest: %w", err)
	}

	// Year-End Close (2026-12-31) -> Opens 2027-01-01
	y1NextPeriod, err := c.closeQuarterAndAdvance(ctx, q4PeriodID, "YEAR_CLOSE",
		"2026-12-31T18:00:00Z", "2027-01-01", "2027-01-01T08:00:00Z", "base-yec-close")
	if err != nil {
		return fmt.Errorf("Year-End close: %w", err)
	}
	state.QuarterEnds["Y2027"] = y1NextPeriod
	state.FinalBusinessDate = "2027-01-01"

	var gov map[string]any
	if err := c.getJSON(ctx, "complianceOfficer", "/v1/institutional/governance/verify", &gov); err != nil {
		return fmt.Errorf("governance verify: %w", err)
	}
	state.GovernanceVerified = true

	var execOv map[string]any
	if err := c.getJSON(ctx, "ceoExec", "/v1/institutional/executive/overview", &execOv); err != nil {
		return fmt.Errorf("executive overview: %w", err)
	}
	state.ExecutiveOverview = execOv
	state.CommandsExecuted += c.cmdCount
	state.CommandDigest = hashCommandLog(c.cmdLog)
	return nil
}

// RunStressDepositFlight proves illiquidity (LCR < 100%) while solvent (equity > 0), recovery
// via >30d secured funding facility, independent retest, and year-end close.
func RunStressDepositFlight(ctx context.Context, c *Client, state *RunReport) error {
	state.Mode = ModeStressDepositFlight
	state.RunID = c.seed.RunID
	state.Policy = c.seed.Policy
	state.QuarterEnds = map[string]string{}

	q1PeriodID, err := c.openPeriodAndAdvanceClock(ctx, "2026-03-31", "2026-03-31T08:00:00Z", "sdf-open-q1")
	if err != nil {
		return err
	}
	state.QuarterEnds["Q1"] = q1PeriodID

	var shockRes struct {
		LcrBps              int64  `json:"lcrBps"`
		LiquidityStatus     string `json:"liquidityStatus"`
		SolvencyStatus      string `json:"solvencyStatus"`
		OverallStatus       string `json:"overallStatus"`
		TotalEquityPiastres string `json:"totalEquityPiastres"`
	}
	if err := c.postJSON(ctx, "simController", "/v1/simulation/shocks", "sdf-shock-1", map[string]any{
		"shockKind":     "DEPOSIT_FLIGHT",
		"intensityBps":  2500,
		"causalEventId": "SIM-SHOCK-FLIGHT-01",
		"note":          "Simulated Q1 deposit flight stress test",
	}, &shockRes); err != nil {
		return fmt.Errorf("deposit flight shock: %w", err)
	}
	eqVal, _ := strconv.ParseInt(shockRes.TotalEquityPiastres, 10, 64)
	if shockRes.LcrBps >= 10000 || shockRes.SolvencyStatus != "SOLVENT" || eqVal <= 0 || shockRes.OverallStatus != "LIQUIDITY_STRESS" {
		return fmt.Errorf("expected LIQUIDITY_STRESS while SOLVENT, got lcr=%d solv=%s eq=%d overall=%s",
			shockRes.LcrBps, shockRes.SolvencyStatus, eqVal, shockRes.OverallStatus)
	}
	state.IlliquidityObserved = true
	state.ShockLcrBps = shockRes.LcrBps
	state.ShockEquityPiastres = shockRes.TotalEquityPiastres

	// Locate triggered escalation
	var escList []struct {
		ID string `json:"id"`
	}
	if err := c.getJSON(ctx, "headOfRisk", "/v1/institutional/risk/escalations", &escList); err != nil || len(escList) == 0 {
		return fmt.Errorf("expected triggered escalation for liquidity stress (len=%d): %w", len(escList), err)
	}
	state.EscalationID = escList[0].ID

	// Recovery: register new GOV-SEC collateral + draw 90-day (>30d) 40B secured funding
	var recCollat struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "treasuryDealer", "/v1/institutional/treasury/collateral", "sdf-rec-collat", map[string]any{
		"assetRef":          "GOV-SEC-REC-01",
		"book":              "CONV",
		"branchId":          c.seed.BranchAId,
		"kind":              "GOVERNMENT_SECURITY",
		"faceValuePiastres": 100000000000,
		"haircutBps":        500,
		"maturityDate":      "2027-06-30",
	}, &recCollat); err != nil {
		return fmt.Errorf("register recovery collateral: %w", err)
	}
	var recFund struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "treasuryDealer", "/v1/institutional/treasury/funding", "sdf-rec-fund", map[string]any{
		"checkerActorId":     c.seed.Actors["treasuryReviewer"],
		"fundingRef":         "FUND-REC-90D-01",
		"book":               "CONV",
		"branchId":           c.seed.BranchAId,
		"kind":               "SECURED_BORROWING",
		"counterpartyRef":    "SIM-LIQ-FACILITY",
		"principalPiastres":  40000000000,
		"annualRate":         "0.095",
		"maturityDate":       "2026-06-29",
		"collateralAssetIds": []string{recCollat.ID},
	}, &recFund); err != nil {
		return fmt.Errorf("draw recovery funding: %w", err)
	}
	if err := c.postJSON(ctx, "headOfRisk", "/v1/institutional/risk/escalations/"+state.EscalationID+"/actions", "sdf-esc-act", map[string]any{
		"actionKind":     "LIQUIDITY_BUFFER_RAISE",
		"amountPiastres": 40000000000,
		"notesEn":        "Drew 90-day secured liquidity facility",
		"notesAr":        "سحب تسهيل سيولة مضمون لأجل 90 يوماً",
	}, nil); err != nil {
		return fmt.Errorf("record recovery action: %w", err)
	}
	var recSnap struct {
		ID            string `json:"id"`
		LcrBps        int64  `json:"lcrBps"`
		OverallStatus string `json:"overallStatus"`
	}
	if err := c.postJSON(ctx, "headOfRisk", "/v1/institutional/risk/evaluate", "sdf-risk-rec", map[string]any{
		"book":     "CONSOLIDATED",
		"asOfDate": "2026-03-31",
	}, &recSnap); err != nil {
		return fmt.Errorf("evaluate recovered liquidity: %w", err)
	}
	if recSnap.LcrBps < 10000 || recSnap.OverallStatus != "NORMAL" {
		return fmt.Errorf("expected recovered LCR >= 10000 NORMAL, got lcr=%d status=%s", recSnap.LcrBps, recSnap.OverallStatus)
	}
	state.LiquidityRecovered = true
	state.RecoveredLcrBps = recSnap.LcrBps
	state.LastSnapshotID = recSnap.ID
	if err := c.postJSON(ctx, "supervisor", "/v1/institutional/risk/escalations/"+state.EscalationID+"/retest", "sdf-esc-ret", map[string]any{
		"retestSnapshotId": recSnap.ID,
	}, nil); err != nil {
		return fmt.Errorf("independent retest liquidity: %w", err)
	}

	// Close Q1 -> open 2026-12-31 -> close Year-End -> 2027-01-01
	q4PeriodID, err := c.closeQuarterAndAdvance(ctx, q1PeriodID, "QUARTER_CLOSE",
		"2026-03-31T18:00:00Z", "2026-12-31", "2026-12-31T08:00:00Z", "sdf-q1-close")
	if err != nil {
		return err
	}
	state.QuarterEnds["Q4"] = q4PeriodID
	y27, err := c.closeQuarterAndAdvance(ctx, q4PeriodID, "YEAR_CLOSE",
		"2026-12-31T18:00:00Z", "2027-01-01", "2027-01-01T08:00:00Z", "sdf-yec-close")
	if err != nil {
		return err
	}
	state.QuarterEnds["Y2027"] = y27
	state.FinalBusinessDate = "2027-01-01"
	state.CommandsExecuted = c.cmdCount
	state.CommandDigest = hashCommandLog(c.cmdLog)
	return c.getJSON(ctx, "ceoExec", "/v1/institutional/executive/overview", &state.ExecutiveOverview)
}

// RunStressCreditLoss proves negative-equity insolvency while liquid cash remains positive,
// board-authorized recapitalization (+100B piastres via accounting), recovery retest, and year close.
func RunStressCreditLoss(ctx context.Context, c *Client, state *RunReport) error {
	state.Mode = ModeStressCreditLoss
	state.RunID = c.seed.RunID
	state.Policy = c.seed.Policy
	state.QuarterEnds = map[string]string{}

	q1PeriodID, err := c.openPeriodAndAdvanceClock(ctx, "2026-03-31", "2026-03-31T08:00:00Z", "scl-open-q1")
	if err != nil {
		return err
	}
	state.QuarterEnds["Q1"] = q1PeriodID

	var loan struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "staffOps", "/v1/products/conv-loans", "scl-cr01", map[string]any{
		"productCode":       "CR01",
		"contractRef":       "CR01-STRESS-01",
		"templateId":        c.seed.Templates["cr01Conv"],
		"accountId":         c.seed.Accounts["corp01"],
		"obligorCompanyId":  c.seed.Parties["employerCo"],
		"principalPiastres": 10000000000,
		"annualRate":        "0.12",
		"startDate":         "2026-01-01",
		"installmentCount":  4,
	}, &loan); err != nil {
		return fmt.Errorf("stress loan originate: %w", err)
	}
	state.LoanID = loan.ID

	// Book 510B piastres credit allowance (exceeds 500B capital -> -10B negative equity while cash > 0)
	if err := c.postJSON(ctx, "staffOps", "/v1/products/collections/allowance", "scl-allow-1", map[string]any{
		"contractId":    loan.ID,
		"adjustmentRef": "CRISIS-LOSS-510B",
		"deltaPiastres": 510000000000,
		"modelRunRef":   "SIM-ECL-STRESS",
	}, nil); err != nil {
		return fmt.Errorf("stress allowance booking: %w", err)
	}

	var insSnap struct {
		ID                  string `json:"id"`
		LiquidAssets        int64  `json:"liquidAssetsPiastres"`
		TotalEquity         int64  `json:"totalEquityPiastres"`
		SolvencyStatus      string `json:"solvencyStatus"`
		OverallStatus       string `json:"overallStatus"`
	}
	if err := c.postJSON(ctx, "headOfRisk", "/v1/institutional/risk/evaluate", "scl-risk-ins", map[string]any{
		"book":     "CONSOLIDATED",
		"asOfDate": "2026-03-31",
	}, &insSnap); err != nil {
		return fmt.Errorf("evaluate insolvent snapshot: %w", err)
	}
	if insSnap.SolvencyStatus != "NEGATIVE_EQUITY_INSOLVENT" || insSnap.OverallStatus != "INSOLVENT_ESCALATED" || insSnap.TotalEquity >= 0 || insSnap.LiquidAssets <= 0 {
		return fmt.Errorf("expected NEGATIVE_EQUITY_INSOLVENT with positive cash, got solv=%s eq=%d cash=%d overall=%s",
			insSnap.SolvencyStatus, insSnap.TotalEquity, insSnap.LiquidAssets, insSnap.OverallStatus)
	}
	state.InsolvencyObserved = true
	state.InsolventEquityPiastres = strconv.FormatInt(insSnap.TotalEquity, 10)
	state.InsolventLiquidPiastres = strconv.FormatInt(insSnap.LiquidAssets, 10)

	var esc struct {
		ID string `json:"id"`
	}
	if err := c.postJSON(ctx, "headOfRisk", "/v1/institutional/risk/escalations", "scl-esc-1", map[string]any{
		"escalationRef":      "ESC-INSOLVENCY-01",
		"snapshotId":         insSnap.ID,
		"supervisorActorId":  c.seed.Actors["supervisor"],
		"committeeMeetingId": c.seed.BoardMeetingID,
	}, &esc); err != nil {
		return fmt.Errorf("trigger insolvency escalation: %w", err)
	}
	state.EscalationID = esc.ID

	// Recapitalize +100B piastres through double-entry accounting
	if err := c.postJSON(ctx, "treasuryDealer", "/v1/institutional/treasury/capital", "scl-recap-1", map[string]any{
		"book":            "CONV",
		"contributionRef": "RECAP-BOARD-EG02",
		"amountPiastres":  100000000000,
	}, nil); err != nil {
		return fmt.Errorf("board recapitalization: %w", err)
	}
	if err := c.postJSON(ctx, "headOfRisk", "/v1/institutional/risk/escalations/"+esc.ID+"/actions", "scl-esc-act", map[string]any{
		"actionKind":     "CAPITAL_INJECTION",
		"amountPiastres": 100000000000,
		"notesEn":        "Board-authorized 1B EGP synthetic paid-in capital injection",
		"notesAr":        "ضخ رأس مال مدفوع إضافي بقرار مجلس الإدارة",
	}, nil); err != nil {
		return fmt.Errorf("record recap action: %w", err)
	}

	var recSnap struct {
		ID             string `json:"id"`
		TotalEquity    int64  `json:"totalEquityPiastres"`
		SolvencyStatus string `json:"solvencyStatus"`
		OverallStatus  string `json:"overallStatus"`
	}
	if err := c.postJSON(ctx, "headOfRisk", "/v1/institutional/risk/evaluate", "scl-risk-rec", map[string]any{
		"book":     "CONSOLIDATED",
		"asOfDate": "2026-03-31",
	}, &recSnap); err != nil {
		return fmt.Errorf("evaluate recap snapshot: %w", err)
	}
	if recSnap.TotalEquity <= 0 || recSnap.SolvencyStatus != "SOLVENT" {
		return fmt.Errorf("expected recovered SOLVENT equity > 0, got eq=%d solv=%s overall=%s",
			recSnap.TotalEquity, recSnap.SolvencyStatus, recSnap.OverallStatus)
	}
	state.SolvencyRecovered = true
	state.RecoveredEquityPiastres = strconv.FormatInt(recSnap.TotalEquity, 10)
	state.LastSnapshotID = recSnap.ID
	if err := c.postJSON(ctx, "supervisor", "/v1/institutional/risk/escalations/"+esc.ID+"/retest", "scl-esc-ret", map[string]any{
		"retestSnapshotId": recSnap.ID,
	}, nil); err != nil {
		return fmt.Errorf("independent retest solvency: %w", err)
	}

	q4PeriodID, err := c.closeQuarterAndAdvance(ctx, q1PeriodID, "QUARTER_CLOSE",
		"2026-03-31T18:00:00Z", "2026-12-31", "2026-12-31T08:00:00Z", "scl-q1-close")
	if err != nil {
		return err
	}
	state.QuarterEnds["Q4"] = q4PeriodID
	y27, err := c.closeQuarterAndAdvance(ctx, q4PeriodID, "YEAR_CLOSE",
		"2026-12-31T18:00:00Z", "2027-01-01", "2027-01-01T08:00:00Z", "scl-yec-close")
	if err != nil {
		return err
	}
	state.QuarterEnds["Y2027"] = y27
	state.FinalBusinessDate = "2027-01-01"
	state.CommandsExecuted = c.cmdCount
	state.CommandDigest = hashCommandLog(c.cmdLog)
	return c.getJSON(ctx, "ceoExec", "/v1/institutional/executive/overview", &state.ExecutiveOverview)
}

func reconcileViaPeerCLI(ctx context.Context, c *Client, peerBin, peerDir, extRef, peerRef string, amount int64) error {
	if peerBin == "" {
		return errors.New("peerledger binary path required")
	}
	runCmd := func(args ...string) ([]byte, error) {
		cmd := exec.CommandContext(ctx, peerBin, args...)
		out, err := cmd.CombinedOutput()
		if err != nil {
			return out, fmt.Errorf("peerledger %v failed: %w (%s)", args, err, string(out))
		}
		return out, nil
	}
	if _, err := runCmd("record",
		"-dir", peerDir, "-run", c.seed.RunID, "-peer", "SIM-PEER-01", "-adapter", "SIM-IPN-01",
		"-settlement-ref", "STMT-Q1-01", "-line-no", "1", "-external-ref", extRef, "-peer-ref", peerRef,
		"-book", "CONV", "-amount", strconv.FormatInt(amount, 10), "-direction", "OUTGOING",
		"-cutoff", "2026-03-31", "-settlement-date", "2026-03-31"); err != nil {
		return err
	}
	expBytes, err := runCmd("export",
		"-dir", peerDir, "-run", c.seed.RunID, "-adapter", "SIM-IPN-01", "-peer", "SIM-PEER-01",
		"-statement-ref", "STMT-Q1-01", "-book", "CONV", "-cutoff", "2026-03-31")
	if err != nil {
		return err
	}
	var stmt struct {
		StatementDigest string `json:"statementDigest"`
		Lines           []struct {
			Seq            int    `json:"seq"`
			ExternalRef    string `json:"externalRef"`
			PeerRef        string `json:"peerRef"`
			Book           string `json:"book"`
			AmountPiastres int64  `json:"amountPiastres"`
			Direction      string `json:"direction"`
		} `json:"lines"`
	}
	if err := json.Unmarshal(expBytes, &stmt); err != nil {
		return fmt.Errorf("parse peerledger export: %w", err)
	}
	var recLines []map[string]any
	for _, ln := range stmt.Lines {
		recLines = append(recLines, map[string]any{
			"seq":            ln.Seq,
			"externalRef":    ln.ExternalRef,
			"peerRef":        ln.PeerRef,
			"book":           ln.Book,
			"amountPiastres": ln.AmountPiastres,
			"direction":      ln.Direction,
		})
	}
	return c.postJSON(ctx, "staffOps", "/v1/peers/reconcile", "base-q1-peer-rec", map[string]any{
		"adapter":         "SIM-IPN-01",
		"peerCode":        "SIM-PEER-01",
		"statementRef":    "STMT-Q1-01",
		"book":            "CONV",
		"cutoffDate":      "2026-03-31",
		"statementDigest": stmt.StatementDigest,
		"lines":           recLines,
	}, nil)
}

func hashCommandLog(entries []string) string {
	h := sha256.Sum256([]byte(strings.Join(entries, "\n")))
	return fmt.Sprintf("%x", h)
}

// ComputeTrialBalanceDigest computes a canonical per-(book, gl) debit/credit SHA-256 digest from raw lines.
func ComputeTrialBalanceDigest(lines []LineRow) (string, map[string]map[string][2]int64) {
	totals := map[string]map[string][2]int64{}
	for _, ln := range lines {
		if totals[ln.Book] == nil {
			totals[ln.Book] = map[string][2]int64{}
		}
		pair := totals[ln.Book][ln.GL]
		if ln.Side == "D" {
			pair[0] += ln.Amount
		} else {
			pair[1] += ln.Amount
		}
		totals[ln.Book][ln.GL] = pair
	}
	var keys []string
	for bk, gls := range totals {
		for gl := range gls {
			keys = append(keys, bk+":"+gl)
		}
	}
	sort.Strings(keys)
	var b strings.Builder
	for _, k := range keys {
		parts := strings.SplitN(k, ":", 2)
		pair := totals[parts[0]][parts[1]]
		fmt.Fprintf(&b, "%s=%d/%d\n", k, pair[0], pair[1])
	}
	sum := sha256.Sum256([]byte(b.String()))
	return fmt.Sprintf("%x", sum), totals
}

func SaveJSONAtomic(path string, v any) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	raw, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, append(raw, '\n'), 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, path)
}
