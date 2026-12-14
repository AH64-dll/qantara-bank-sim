package generator

import (
	"testing"

	v1 "bank/contracts/generated/go"
)

func TestPayrollDayProjectsCompleteTwoBranchRun(t *testing.T) {
	raw, opening := loadF0Fixtures(t)
	res, err := Generate(raw, opening, Options{})
	if err != nil {
		t.Fatalf("Generate: %v", err)
	}
	plan, err := PayrollDay(res)
	if err != nil {
		t.Fatalf("PayrollDay: %v", err)
	}
	if plan.Version != "1.1.0" || plan.RunID != res.RunID || plan.OpeningSHA256 != res.OpeningSHA256 || plan.StreamDigest != res.StreamDigest {
		t.Fatalf("unexpected plan header: %+v", plan)
	}
	if len(plan.Requests) != 7 {
		t.Fatalf("expected 7 requests, got %d", len(plan.Requests))
	}
	if plan.Requests[0].Endpoint != v1.FundTillEndpoint || plan.Requests[0].TargetRef != "branch-cash-B" {
		t.Fatalf("unexpected opening request: %+v", plan.Requests[0])
	}
	if plan.Requests[0].ActorID != res.Commands[5].ActorID {
		t.Fatalf("expected opening custodian %s, got %s", res.Commands[5].ActorID, plan.Requests[0].ActorID)
	}
	if plan.Requests[6].Endpoint != v1.ClosePeriodEndpoint || plan.Requests[6].Status != 202 || plan.Requests[6].TargetRef != "2026-03-01" {
		t.Fatalf("unexpected close request: %+v", plan.Requests[6])
	}
}

func TestPayrollDayRejectsIncompleteOrTamperedResults(t *testing.T) {
	raw, opening := loadF0Fixtures(t)
	if _, err := PayrollDay(nil); err == nil {
		t.Fatal("accepted nil result")
	}
	partial, err := Generate(raw, opening, Options{StopAtOrdinal: 3})
	if err != nil {
		t.Fatalf("partial Generate: %v", err)
	}
	if _, err := PayrollDay(partial); err == nil {
		t.Fatal("accepted partial run")
	}

	full, err := Generate(raw, opening, Options{})
	if err != nil {
		t.Fatalf("full Generate: %v", err)
	}
	badScenario := *full
	badScenario.Scenario = "other"
	if _, err := PayrollDay(&badScenario); err == nil {
		t.Fatal("accepted wrong scenario")
	}

	badCap := *full
	badCap.CapitalAllocationCount = 2
	if _, err := PayrollDay(&badCap); err == nil {
		t.Fatal("accepted multiple capital allocations")
	}

	badApprove := *full
	badApprove.Commands = append([]Command(nil), full.Commands...)
	badApprove.Commands[4].ActorID = badApprove.Commands[2].ActorID
	if _, err := PayrollDay(&badApprove); err == nil {
		t.Fatal("accepted self-approval in approve step")
	}
}
