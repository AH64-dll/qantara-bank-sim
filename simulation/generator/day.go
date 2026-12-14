package generator

import (
	"encoding/json"
	"fmt"

	v1 "bank/contracts/generated/go"
)

// DayRequest is an offline request template. TargetRef names a resource to
// resolve in the current run. ActorID selects a session, never an HTTP header.
type DayRequest struct {
	Step            string `json:"step"`
	EventID         string `json:"eventId"`
	BusinessInstant string `json:"businessInstant"`
	ActorID         string `json:"actorId"`
	Endpoint        string `json:"endpoint"`
	TargetRef       string `json:"targetRef,omitempty"`
	Key             string `json:"idempotencyKey"`
	Status          int    `json:"expectedHttpStatus"`
	Body            any    `json:"body"`
}

type DayPlan struct {
	Version       string       `json:"apiVersion"`
	RunID         string       `json:"runId"`
	OpeningSHA256 string       `json:"openingSha256"`
	StreamDigest  string       `json:"streamDigest"`
	Requests      []DayRequest `json:"requests"`
}

// PayrollDay projects only the complete conventional two-branch day. Other
// scenarios, split openings and resumed segments need different orchestration.
func PayrollDay(r *RunResult) (DayPlan, error) {
	steps := []string{"opening", "deposit", "submit", "denySelf", "approve", "withdraw", "close"}
	if r == nil || !r.Completed || r.Scenario != ScenarioTwoBranchPayroll || len(r.Commands) != len(steps) || r.CapitalAllocationCount != 1 {
		return DayPlan{}, fmt.Errorf("expected one complete two-branch payroll day")
	}
	day := DayPlan{Version: "1.1.0", RunID: r.RunID, OpeningSHA256: r.OpeningSHA256, StreamDigest: r.StreamDigest}
	date := r.Commands[0].BusinessDate
	var payroll v1.PayrollRequest
	for i, c := range r.Commands {
		if c.Step != steps[i] || c.RunID != r.RunID || c.BusinessDate != date || c.Book != "CONV" {
			return DayPlan{}, fmt.Errorf("unexpected payroll command %d", i+1)
		}
		req := DayRequest{Step: c.Step, EventID: c.EventID, BusinessInstant: c.BusinessInstant,
			ActorID: c.ActorID, Key: c.IdempotencyKey, Status: c.ExpectedHTTPStatus}
		switch c.Step {
		case "opening":
			if len(c.LedgerLegs) != 1 || c.LedgerLegs[0].DebitGL != "1020" || c.LedgerLegs[0].CreditGL != "3010" ||
				c.LedgerLegs[0].Piastres != r.CapitalPiastres || c.Branch != r.Commands[5].Branch {
				return DayPlan{}, fmt.Errorf("opening must fund the withdrawal till exactly once")
			}
			// The bootstrap event is synthetic. Only the assigned human
			// custodian may submit a movement against this till.
			req.ActorID = r.Commands[5].ActorID
			req.Endpoint = v1.FundTillEndpoint
			req.TargetRef = c.LedgerLegs[0].DebitAccount
			req.Body = v1.TillFunding{ClientInstructionId: DeriveClientInstructionID(r.RunID, c.ActorID, c.Operation, r.OpeningSHA256),
				AllocationKey: c.EffectID, Amount: v1.Money{Currency: "EGP", Piastres: r.CapitalPiastres}}
		case "deposit", "withdraw":
			var movement v1.TransferRequest
			if err := json.Unmarshal(c.Payload, &movement); err != nil {
				return DayPlan{}, err
			}
			account := movement.CreditAccountId
			req.Endpoint = v1.DepositCashEndpoint
			req.TargetRef = movement.DebitAccountId
			if c.Step == "withdraw" {
				req.Endpoint = v1.WithdrawCashEndpoint
				req.TargetRef = movement.CreditAccountId
				account = movement.DebitAccountId
				if req.TargetRef != day.Requests[0].TargetRef || account != payroll.Items[0].CreditAccountId {
					return DayPlan{}, fmt.Errorf("withdrawal does not match funded till and salary recipient")
				}
			}
			req.Body = v1.TillMovement{ClientInstructionId: movement.ClientInstructionId, AccountReference: account, Amount: movement.Amount}
		case "submit":
			if err := json.Unmarshal(c.Payload, &payroll); err != nil {
				return DayPlan{}, err
			}
			if len(payroll.Items) != 1 || payroll.DebitAccountId != day.Requests[1].Body.(v1.TillMovement).AccountReference {
				return DayPlan{}, fmt.Errorf("expected one salary from the funded company")
			}
			req.Endpoint = v1.SubmitPayrollEndpoint
			req.Body = payroll
		case "denySelf", "approve":
			var decision v1.ApprovalRequest
			if err := json.Unmarshal(c.Payload, &decision); err != nil {
				return DayPlan{}, err
			}
			if c.ClientInstructionID != payroll.ClientInstructionId || (c.ActorID == r.Commands[2].ActorID) != (c.Step == "denySelf") {
				return DayPlan{}, fmt.Errorf("approval does not match payroll or maker")
			}
			req.Endpoint = v1.ApprovePayrollEndpoint
			req.TargetRef = payroll.ClientInstructionId
			req.Body = decision
		case "close":
			req.Endpoint = v1.ClosePeriodEndpoint
			req.TargetRef = date
			req.Status = 202
			req.Body = v1.CloseRequest{ClientInstructionId: DeriveClientInstructionID(r.RunID, c.ActorID, c.Operation, date), BusinessDate: date}
		}
		day.Requests = append(day.Requests, req)
	}
	return day, nil
}
