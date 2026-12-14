package day

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"reflect"
	"time"

	v1 "bank/contracts/generated/go"
	"bank/simulation/generator"
	worker "bank/simulation/runtime"
)

// Dispatch issues one generated intent. On uncertain outcomes the caller keeps
// the worker pending and retries the identical command, including its key.
func (c *Client) Dispatch(ctx context.Context, cmd generator.Command, previous worker.Receipt) (worker.Receipt, error) {
	var r worker.Receipt
	if cmd.Ordinal < 1 || cmd.Ordinal > uint64(len(c.plan)) || !reflect.DeepEqual(cmd, c.plan[cmd.Ordinal-1]) {
		return r, errors.New("command differs from bound plan")
	}
	if cmd.Ordinal > 1 && (previous.RunID != cmd.RunID || previous.EventID != c.plan[cmd.Ordinal-2].EventID) {
		return r, errors.New("missing predecessor")
	}
	r.RunID = cmd.RunID
	r.EventID = cmd.EventID
	r.IdempotencyKey = cmd.IdempotencyKey
	switch cmd.Step {
	case "opening", "deposit", "withdraw":
		var body any
		role, till, route := "tellerB", c.seed.TillBID, "funding"
		if cmd.Step == "opening" {
			body = v1.TillFunding{ClientInstructionId: cmd.EventID, AllocationKey: "opening-capital-v1", Amount: v1.Money{Currency: "EGP", Piastres: cmd.AmountPiastres}}
		} else {
			var transfer v1.TransferRequest
			if err := json.Unmarshal(cmd.Payload, &transfer); err != nil {
				return r, err
			}
			account := transfer.DebitAccountId
			route = "withdrawals"
			if cmd.Step == "deposit" {
				role, till, route, account = "tellerA", c.seed.TillAID, "deposits", transfer.CreditAccountId
			}
			body = v1.TillMovement{ClientInstructionId: transfer.ClientInstructionId, AccountReference: account, Amount: transfer.Amount}
		}
		var res v1.TillReceipt
		if err := c.call(ctx, role, "/v1/tills/"+till+"/"+route, cmd.IdempotencyKey, body, 201, &res); err != nil {
			return r, err
		}
		if res.CashUnitId != till || !uuid.MatchString(res.JournalId) {
			return r, errors.New("invalid till receipt")
		}
		r.Outcome, r.BankSnapshotRef = "POSTED", res.JournalId
	case "submit":
		var res v1.PayrollResponse
		if err := c.call(ctx, "preparer1", "/v1/payroll", cmd.IdempotencyKey, cmd.Payload, 201, &res); err != nil {
			return r, err
		}
		if !uuid.MatchString(res.InstructionId) || res.Revision != 1 || res.Posted {
			return r, errors.New("invalid submission")
		}
		r.Outcome, r.BankSnapshotRef = res.State, res.InstructionId
		r.OpenObligations = []string{res.InstructionId}
	case "denySelf", "approve":
		if len(previous.OpenObligations) != 1 || !uuid.MatchString(previous.OpenObligations[0]) {
			return r, errors.New("missing payroll obligation")
		}
		id := previous.OpenObligations[0]
		path := "/v1/payroll/" + id + "/approvals"
		if cmd.Step == "denySelf" {
			var res v1.ApiError
			if err := c.call(ctx, "preparer1", path, cmd.IdempotencyKey, cmd.Payload, 403, &res); err != nil {
				return r, err
			}
			if res.Code != "SELF_APPROVAL" {
				return r, fmt.Errorf("unexpected denial %s", res.Code)
			}
			r.Outcome, r.BankSnapshotRef = "REJECTED_SELF_APPROVAL", id
			r.OpenObligations = []string{id}
		} else {
			var res v1.ApprovalResponse
			if err := c.call(ctx, "signatory", path, cmd.IdempotencyKey, cmd.Payload, 200, &res); err != nil {
				return r, err
			}
			if res.InstructionId != id || res.Revision != 1 || !res.Posted || len(res.PostingIds) != 1 || !uuid.MatchString(res.PostingIds[0]) {
				return r, errors.New("invalid approval receipt")
			}
			r.Outcome, r.BankSnapshotRef = res.State, res.PostingIds[0]
		}
	case "close":
		snap, err := c.closeDay(ctx, cmd)
		if err != nil {
			return r, err
		}
		r.Outcome, r.BankSnapshotRef = "CLOSED", snap.SourceDigest
	default:
		return r, errors.New("unsupported day operation")
	}
	if r.Outcome != cmd.ExpectedOutcome {
		return r, fmt.Errorf("%s returned %s", cmd.Step, r.Outcome)
	}
	return r, nil
}

func (c *Client) closeDay(ctx context.Context, cmd generator.Command) (v1.CloseSnapshot, error) {
	var snapshot v1.CloseSnapshot
	path := "/v1/periods/" + c.seed.PeriodID
	var period v1.CloseStatus
	read := func() error {
		if err := c.call(ctx, "reviewer", path, "", nil, 200, &period); err != nil {
			return err
		}
		if period.PeriodId != c.seed.PeriodID || period.BusinessDate != cmd.BusinessDate {
			return errors.New("wrong close period")
		}
		return nil
	}
	if err := read(); err != nil {
		return snapshot, err
	}
	if period.State == "OPEN" {
		for _, unit := range []struct{ branch, till string }{{"A", c.seed.TillAID}, {"B", c.seed.TillBID}} {
			cash := new(big.Int)
			for _, event := range c.plan {
				for _, leg := range event.LedgerLegs {
					if leg.Branch != unit.branch {
						continue
					}
					amount, ok := new(big.Int).SetString(leg.Piastres, 10)
					if !ok {
						return snapshot, errors.New("invalid cash count")
					}
					if leg.DebitGL == "1020" {
						cash.Add(cash, amount)
					}
					if leg.CreditGL == "1020" {
						cash.Sub(cash, amount)
					}
				}
			}
			var result v1.TillReconciliation
			count := v1.TillCount{BusinessDate: cmd.BusinessDate, Attempt: 1, CountedPiastres: cash.String()}
			if err := c.call(ctx, "teller"+unit.branch, "/v1/tills/"+unit.till+"/counts", cmd.IdempotencyKey+"-"+unit.branch, count, 201, &result); err != nil {
				return snapshot, err
			}
			if result.Status != "MATCHED" || result.CashUnitId != unit.till || result.VariancePiastres != "0" {
				return snapshot, errors.New("till mismatch")
			}
		}
		body := v1.CloseRequest{ClientInstructionId: cmd.EventID, BusinessDate: cmd.BusinessDate}
		if err := c.call(ctx, "reviewer", path+"/close", cmd.IdempotencyKey, body, 202, &period); err != nil {
			return snapshot, err
		}
	}
	for period.State != "SEALED" {
		select {
		case <-ctx.Done():
			return snapshot, ctx.Err()
		case <-time.After(200 * time.Millisecond):
		}
		if err := read(); err != nil {
			return snapshot, err
		}
	}
	return c.VerifiedSnapshot(ctx)
}

// VerifiedSnapshot fetches the signed statement independently of close delivery.
func (c *Client) VerifiedSnapshot(ctx context.Context) (v1.CloseSnapshot, error) {
	var snapshot v1.CloseSnapshot
	path := "/v1/periods/" + c.seed.PeriodID
	if err := c.call(ctx, "reviewer", path+"/snapshot", "", nil, 200, &snapshot); err != nil {
		return snapshot, err
	}
	return snapshot, c.verify(snapshot)
}
