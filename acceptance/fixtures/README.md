# Bulk acceptance fixtures

Hand-transcribed, independent expected outcomes for F4 and downstream
checks. No production code was used to derive these values. All data is
subject to lead review.

## Format

- One JSON file per scenario group: `payroll.json`, `dual-book.json`,
  `crisis.json`.
- Currency is EGP throughout. Source documents state EGP; every monetary
  value here is integer piastres (1 EGP = 100 piastres) stored as a JSON
  string, with no floats anywhere in the files.
- Money field names are suffixed `Piastres` (for example
  `accruedInterestPiastres`), except the payroll `closing` object whose
  keys are fixed by the task: exactly `company`, `employee`, `cashA`,
  `cashB`, `capital`, `totalCash`, `grossDebits`, `grossCredits`, each a
  piastres string.
- Signed values keep their sign: the insolvency equity is `"-2000"`
  piastres (-20 EGP). Zero changes are `"0"`.
- Non-money parameters (day counts, installment counts, sequence) are
  plain integers; the annual rate is the string `"10"` (percent).
- Each file lists `sourceReferences`, and each scenario carries its own
  `sourceReference`, pointing at the section it was transcribed from.
- Independent scenarios are kept in separate named subsections and are
  never combined into one balance. Where the source states no opening
  balance (cross-book transfer), only transfer/elimination amounts and
  delta changes are recorded — no absolute balances were invented. Where
  the source states no earned Murabaha profit amount, none is recorded.

## Contents and source map

### `payroll.json`

From [LEDGER.md#golden-payroll-fixture](../../LEDGER.md#golden-payroll-fixture),
cross-checked against [CHART.md#independent-checks](../../CHART.md#independent-checks)
(1020 debit 1,450,000; 2010 credit 950,000; 3010 credit 500,000 piastres):

- Four events in order: opening 500,000 (Branch B cash / Capital),
  deposit 1,000,000 (Branch A cash / Company deposit), approved payroll
  300,000 (Company / Employee deposit), withdrawal 50,000
  (Employee deposit / Branch B cash).
- Submission and rejected self-approval post nothing (`"0"`).
- Branch B count shortage: book 450,000 vs counted 445,000 piastres,
  shortage 5,000 piastres (50 EGP).
- `closing`: company `"700000"`, employee `"250000"`, cashA `"1000000"`,
  cashB `"450000"`, capital `"500000"`, totalCash `"1450000"`,
  grossDebits/grossCredits `"1850000"` each (18,500 EGP per side, per
  TICKETS.md F2 row). Liabilities plus capital (700,000 + 250,000 +
  500,000) equal total cash (1,450,000).

### `dual-book.json`

From [INSTITUTION.md#dual-banking-contract](../../INSTITUTION.md#dual-banking-contract)
acceptance fixtures 1-3, with posting rules from
[CHART.md](../../CHART.md) J03/J07/J08 and TICKETS.md P2:

- `conventionalLoanAccrual`: principal 1,000,000 piastres at 10% simple,
  actual/365, 73 days, no repayment. Accrued interest 20,000 piastres
  (200 EGP), unchanged on repeating close.
- `islamicMurabahaSale`: acquisition 1,000,000, gross sale 1,100,000
  (inventory 1,000,000 + deferred profit 100,000) in 10 installments of
  110,000; after one collection, gross outstanding 990,000 piastres
  (9,900 EGP).
- `crossBookTransfer`: 30,000 piastres (300 EGP) conventional to Islamic
  deposit via 2120/1120 legs; matched elimination 30,000, unmatched
  `"0"`, net total customer deposits change after elimination `"0"`.

### `crisis.json`

From [CHART.md#independent-checks](../../CHART.md#independent-checks)
and the I1 row in [TICKETS.md](../../TICKETS.md). Four separate named
scenarios, none merged:

- `lossFixture`: 100 EGP cash capital, lend 100 via deposit, settle 90
  to a peer, leaving settlement cash 1,000, loan 10,000, deposits 1,000,
  equity 10,000 piastres. A 40 EGP (4,000) allowance brings equity to
  6,000 (60 EGP); writing off the covered 4,000 leaves loan 6,000,
  allowance `"0"`, net assets 7,000, equity still 6,000.
- `securedBorrowingSeparateDelta`: 2,000 piastres (20 EGP) borrowing
  raises cash and secured liability by 2,000 with `"0"` earnings/equity
  change. Recorded as deltas only, per the source's "separately"; not
  applied to `lossFixture` balances.
- `insolvencyRun`: independent run — capital/cash 10,000, lend 15,000,
  allowance 12,000, leaving net assets 13,000, deposits 15,000, equity
  `"-2000"` piastres. Conditional eligible funding of 2,000 raises cash
  to 12,000 and total liabilities to 17,000; equity stays `"-2000"`
  (insolvency despite positive cash).
- `overdraftHeadroomSeparateCase`: from
  [CHART.md#failure-boundaries](../../CHART.md#failure-boundaries) —
  10,000 limit, 8,000 spent/utilized (GL 1220), 2,000 headroom left;
  2,100 rejected, 2,000 allowed.

## Arithmetic check

Verified with independent local Python integer arithmetic (no production
code) before and after writing: payroll gross 18,500 EGP per side and
closing trial balance 14,500 EGP; accrued interest
10,000 x 10% x 73/365 = 200 EGP; 11,000/10 = 1,100 per installment and
11,000 - 1,100 = 9,900 EGP outstanding; loss-fixture and insolvency
balance-sheet identities (net assets = deposits + equity) at every step;
overdraft headroom 100 - 80 = 20 EGP. All assertions passed.

## Scope

Transcription only. No implementation code, no other files changed.
