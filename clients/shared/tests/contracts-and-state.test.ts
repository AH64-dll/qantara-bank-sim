import assert from "node:assert/strict";
import test from "node:test";
import fixtures from "../../../design/fixtures/f5-fixtures.json" with { type: "json" };
import {
  isValidContractMoney,
  isValidPayrollRequest,
  isValidPosition,
  isValidStatement
} from "../src/contracts.js";
import {
  clearKioskSession,
  createActiveKioskSession,
  createInitialPayrollReviewState,
  decidePayrollApproval,
  executeKioskWithdrawal,
  retrieveUncertainStatus,
  submitPayrollDraft
} from "../src/journeyState.js";

test("F5 payroll, position, and statement fixtures conform to F0 contract schemas", () => {
  const f = fixtures.payrollContractFixture;
  assert.equal(isValidContractMoney(f.amount), true);
  assert.equal(
    isValidPayrollRequest({
      clientInstructionId: f.clientInstructionId,
      debitAccountId: f.debitAccountId,
      items: [
        {
          itemId: f.itemId,
          creditAccountId: f.creditAccountId,
          amount: { currency: "EGP", piastres: f.amount.piastres }
        }
      ]
    }),
    true
  );

  assert.equal(
    isValidPosition({
      booked: fixtures.stressCases.negativeEquityPiastres,
      available: fixtures.stressCases.negativeEquityPiastres,
      reserved: "0",
      currency: "EGP",
      version: 4,
      asOf: fixtures.asOfUtc
    }),
    true
  );

  assert.equal(
    isValidStatement({
      upperBound: fixtures.statementFixture.upperBound,
      nextCursor: fixtures.statementFixture.nextCursor,
      entries: fixtures.statementFixture.entries.map((e) => ({
        entryId: e.entryId,
        postingId: e.postingId,
        amount: { currency: "EGP", piastres: e.amount.piastres },
        side: e.side as "D" | "C",
        businessDate: e.businessDate
      }))
    }),
    true
  );
});

test("dual-control approval denies self-approval and uncertain status retrieval does not resend", () => {
  const initial = createInitialPayrollReviewState();
  assert.equal(initial.submissionsSent, 1);

  // Preparer cannot self-approve
  const selfDenied = decidePayrollApproval(initial, "APPROVE");
  assert.equal(selfDenied.state, "PENDING_APPROVAL");
  assert.equal(selfDenied.lastError?.code, "SELF_APPROVAL");

  // Uncertain status check increments statusChecksSent without incrementing submissionsSent
  const uncertain = { ...selfDenied, disconnectedUncertain: true };
  const recovered = retrieveUncertainStatus(uncertain);
  assert.equal(recovered.disconnectedUncertain, false);
  assert.equal(recovered.submissionsSent, 1);
  assert.equal(recovered.statusChecksSent, 1);

  // Stale revision rejected
  const stale = decidePayrollApproval(
    { ...recovered, activeActorId: "sig-nile-02", revision: 2 },
    "APPROVE"
  );
  assert.equal(stale.lastError?.code, "STALE_REVISION");

  // Eligible second signatory at current revision succeeds
  const approved = decidePayrollApproval(
    { ...recovered, activeActorId: "sig-nile-02" },
    "APPROVE"
  );
  assert.equal(approved.state, "POSTED");
  assert.equal(approved.postingId, "post-19");

  // Ambiguous draft cannot be submitted
  const badSubmit = submitPayrollDraft({ ...initial, amountInput: "1,234,50" });
  assert.equal(badSubmit.lastError?.code, "INVALID_AMOUNT");
  assert.equal(badSubmit.submissionsSent, initial.submissionsSent);
});

test("kiosk withdrawal updates balances and timeout wipes all private fields", () => {
  const active = createActiveKioskSession();
  const afterWithdraw = executeKioskWithdrawal(active);
  assert.equal(afterWithdraw.availablePiastres, "250000");
  assert.equal(afterWithdraw.atmCashPiastres, "450000");
  assert.ok(afterWithdraw.lastReceiptRef);

  const cleared = clearKioskSession(afterWithdraw);
  assert.equal(cleared.active, false);
  assert.equal(cleared.customerNameEn, null);
  assert.equal(cleared.customerNameAr, null);
  assert.equal(cleared.maskedAccount, null);
  assert.equal(cleared.availablePiastres, null);
  assert.equal(cleared.lastReceiptRef, null);
  // Physical ATM cassette cash remains accurately tracked across sessions
  assert.equal(cleared.atmCashPiastres, "450000");
});

test("draft edits cannot change a submitted payroll, even when the next input is malformed", () => {
  const original = createInitialPayrollReviewState();
  for (const amountInput of ["1,234,50", "٠٬١٢٣٫٠٠", "1,234.50"]) {
    const draft = { ...original, amountInput, activeActorId: "sig-nile-02" as const };
    assert.equal(decidePayrollApproval(draft, "APPROVE"), draft);
    assert.equal(draft.normalizedPiastres, "300000");
  }
  const edited = submitPayrollDraft({ ...original, amountInput: "١٬٢٣٤٫٥٠" });
  assert.equal(edited.lastSubmittedPayload?.items[0].amount.piastres, "123450");
  assert.equal(edited.revision, 2);
  assert.notEqual(edited.idempotencyKey, original.idempotencyKey);
  assert.equal(submitPayrollDraft(edited), edited);
  const posted = decidePayrollApproval({ ...edited, activeActorId: "sig-nile-02" }, "APPROVE");
  assert.equal(posted.state, "POSTED");
  assert.equal(decidePayrollApproval(posted, "REJECT"), posted);
  assert.equal(submitPayrollDraft({ ...original, amountInput: "10,000.01" }).lastError?.code, "INSUFFICIENT_FUNDS");
});
