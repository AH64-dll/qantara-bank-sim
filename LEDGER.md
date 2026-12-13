# Ledger and posting contract

The accounting module is the sole journal writer. Each posted operation references its simulation, entity, book or books, source instruction and revision, rule version, actor, business date, UTC posting instant and economic effect ID. Each line has a GL account, branch or central cost center, book, currency, side, positive integer piastres and applicable subledger reference.

## Invariants

- At least two lines. Sum debits and credits independently for each entity, book and currency. Reject the whole operation if any group fails. Branch reports retain originating and servicing locations.
- Debit increases assets and expenses. Credit increases liabilities, equity and income. Show ordinary customer deposit balances as credits less debits. Available funds equal booked deposits less active outgoing holds plus approved unused overdraft capacity. Do not count pending incoming funds. Under [J07](CHART.md), lock the facility and derive unused capacity from the approved ceiling less outstanding 1220 principal. Subtract active account holds once, including the portion backed by this headroom. Capture replaces the relevant hold with its actual draw and payment atomically.
- A hold reduces availability once. Capture consumes the reserved amount and posts exactly once in one transaction. Release or expiry frees only the unused remainder. Lock the hold before deciding competing transitions.
- Never overwrite journal history. Link compensating entries to an original, cap cumulative reversals at the eligible amount and require approval. A settled external return has its own settlement lifecycle.
- Assign unique effect IDs for each draw, payment, installment, accrual date and close step. Different request keys cannot duplicate an economic effect.

## Golden payroll fixture

Values below are EGP for readability. Use the [master scenario](PLAN.md#milestone-2-acceptance-scenario) in one book with zero fees.

| Event | Debit | Credit | EGP |
| --- | --- | --- | ---: |
| Opening | Branch B cash | Capital | 5,000 |
| Deposit | Branch A cash | Company deposit | 10,000 |
| Approved payroll | Company deposit | Employee deposit | 3,000 |
| Withdrawal | Employee deposit | Branch B cash | 500 |

Submission and rejected self-approval post nothing. Gross debits and credits are 18,500 each. Closing assets are 10,000 + 4,500 and liabilities plus capital are 7,000 + 2,500 + 5,000. A count of 4,450 at B creates a 50 shortage case. Preserve the original ledger pending an approved resolution.

## Additional posting templates

| Event | Debit | Credit |
| --- | --- | --- |
| Conventional loan credited to account | Loan principal receivable | Borrower deposit |
| Conventional interest earned | Interest receivable | Interest income |
| Loan collection from deposit | Customer deposit | Interest receivable and principal per allocation |
| Islamic asset acquisition | Asset inventory | Settlement cash |
| Murabaha sale, illustrative gross method | Gross receivable 11,000 | Inventory 10,000 and deferred profit 1,000 |
| Installment collected from deposit | Customer deposit 1,100 | Gross receivable 1,100 |
| Profit earned under reviewed schedule | Deferred profit | Sale profit income |
| Cross-book transfer, source | Sender deposit | Internal payable |
| Cross-book transfer, destination | Internal receivable | Recipient deposit |

The two transfer legs commit together with equal amounts. Eliminate matched reciprocal balances on consolidation. Reconcile outstanding items before close. The illustrative deferred profit account offsets gross receivables. Recognition timing, impairment, early settlement and tax treatment require versioned scenario policies and EG12 review before activating the product. The examples are simulation assumptions.

## Period controls

Calculate accruals with exact decimals. Proposed rounding uses half-even to piastres on cumulative entitlement less amounts already posted. Pin rate, day count, effective dates and rounding per contract. Verify the [73-day interest and Murabaha fixtures](INSTITUTION.md#dual-banking-contract). Reconcile customer subledgers, independent cash counts, settlement statements and inter-book balances. Require independent sign-off for material exceptions. Seal a dated trial balance and preserve the source set. Restart after each step in tests and require identical totals.

See [Posting dictionary](CHART.md) for the detailed specification.
