# EGP simulation chart of accounts v1

This fictional chart covers the enabled [product catalog](PRODUCTS.md) and institutional test scenarios. Codes, presentation and recognition choices are internal simulation policy. They carry no Egyptian regulatory or Sharia certification. Apply [ledger invariants](LEDGER.md) and [controls EG02, EG05, EG06, EG11 and EG12](EGYPT.md).

## Posting dictionary

Only the four-digit leaves below accept postings. Each code exists by simulation, entity, book and currency. C means conventional only, I means Islamic only and B means independently instantiated in both. D and Cr give the normal balance. The last column specifies the minimum subsidiary reference. Attach the branch or central cost center and rule version on all lines. No customer or branch numbers belong in the code.

| GL | Name | Normal | Book | Required detail |
| --- | --- | --- | --- | --- |
| 1010 | Vault cash | D | B | Vault and count |
| 1020 | Teller cash | D | B | Till shift |
| 1030 | ATM cash | D | B | Terminal and cassette |
| 1040 | Cash in transit | D | B | Custody transfer |
| 1100 | Simulated central settlement balance | D | B | Settlement statement |
| 1110 | Incoming clearing receivable | D | B | Peer instruction |
| 1120 | Due from other book | D | B | Reciprocal pair |
| 1130 | Peer placement principal | D | C | Deal |
| 1140 | Securities at simulated cost | D | C | Lot |
| 1150 | Treasury income accrued | D | C | Lot or deal |
| 1200 | Consumer loan principal | D | C | Loan |
| 1210 | Business loan principal | D | C | Loan |
| 1220 | Overdraft utilized | D | C | Facility |
| 1230 | Revolving card principal | D | C | Facility |
| 1240 | Interest receivable | D | C | Credit contract |
| 1290 | Credit loss allowance | Cr | B | Exposure and model version |
| 1300 | Goods held for Murabaha | D | I | Asset |
| 1310 | Gross sale receivable | D | I | Sale |
| 1320 | Deferred sale profit | Cr | I | Sale |
| 1400 | Equipment cost | D | B | Asset |
| 1410 | Accumulated depreciation | Cr | B | Asset |
| 1500 | Confirmed recoverable difference | D | B | Reviewed case |
| 2010 | Current account deposits | Cr | B | Customer account |
| 2020 | Savings deposits | Cr | C | Customer account |
| 2030 | Term deposits | Cr | C | Contract |
| 2040 | Deposit interest payable | Cr | C | Contract |
| 2100 | Outgoing clearing payable | Cr | B | Peer instruction |
| 2110 | Card clearing payable | Cr | B | Capture |
| 2120 | Due to other book | Cr | B | Reciprocal pair |
| 2130 | Pending or unallocated incoming funds | Cr | B | Peer instruction or cash exception case |
| 2200 | Secured interbank borrowing | Cr | C | Deal and pledge |
| 2210 | Funding cost payable | Cr | C | Deal |
| 2300 | Operating payables | Cr | B | Invoice or payroll |
| 2310 | Simulated tax payable | Cr | B | Assessment |
| 3010 | Paid-in capital | Cr | B | Opening allocation |
| 3020 | Retained earnings or deficit | Cr | B | Closed year |
| 3030 | Appropriated reserves | Cr | B | Resolution |
| 4010 | Credit interest income | Cr | C | Contract |
| 4020 | Treasury yield | Cr | C | Deal or lot |
| 4030 | Earned sale profit | Cr | I | Sale |
| 4040 | Service fee income | Cr | B | Priced event |
| 4050 | Recovery income | Cr | B | Prior write-off |
| 5010 | Deposit interest expense | D | C | Deposit contract |
| 5020 | Wholesale funding expense | D | C | Deal |
| 5030 | Credit loss expense | D | B | Model run |
| 5040 | Staff cost | D | B | Payroll |
| 5050 | Operating cost | D | B | Invoice |
| 5060 | Depreciation | D | B | Asset |
| 5070 | Simulated tax expense | D | B | Assessment |
| 5080 | Approved cash loss | D | B | Case |

The 1xxx group presents assets net of contra balances 1290, 1320 and 1410. The 2xxx group presents liabilities and 3xxx presents equity. Current earnings equal net 4xxx credits less net 5xxx debits. Present current earnings once until closed. Track holds, unused commitments, pledged quantities, custody evidence and pending instructions as separate operational registers with daily reconciliation. A pledge does not remove the underlying asset from the ledger.

## Posting rules

Each arrow means debit the left side and credit the right side for equal totals. A slash lists alternative leaves, selected from the contract. Preserve source and destination references even on identical GL codes. Reject unlisted mappings. All movements are in piastres. Numeric examples below show EGP.

| Rule | Trigger and entries | Check |
| --- | --- | --- |
| J01 | Capital subscription 1100 → 3010. Fund vault 1010 → 1100. Ship 1040 → 1010. Receive 1020/1030 → 1040 | Allocate capital once across books. Reconcile custody transfers to receipts |
| J02 | Deposit 1020 → 2010/2020. Withdraw 2010/2020 → 1020/1030. Internal payment 2010 → 2010 | Funds and physical cash both sufficient. Use separate customer lines |
| J03 | Cross-book payment 2010 → 2120 in source and 1120 → 2010 in destination. On approved actual settlement post 2120 → 1100 and 1100 → 1120 respectively | Commit each pair atomically. Eliminate only matched open pairs in consolidation. After settlement reverse via a linked opposite pair and settle it independently |
| J04 | Outgoing accepted clearing 2010 → 2100. Final settlement 2100 → 1100. Incoming accepted 1110 → 2130. Receipt 1100 → 1110. Only after final funds and beneficiary match move 2130 → 2010. Definitive pre-final rejection reverses 2130 → 1110 | Convert any hold once. Block spending provisional credits until final. A settled return starts a new opposite payment |
| J05 | Debit or revolving card capture 2010/1230 → 2110. Settlement 2110 → 1100. Settled merchant refund 1100 → 2010/1230 | Cap refund by net captured. Credit excess over card debt to the customer's deposit. Release unused hold separately |
| J06 | Term opening 2010 → 2030. Accrue 5010 → 2040. Pay interest 2040 → 2010/2020. Mature principal 2030 → 2010 | Compare with dated schedule before renewal |
| J07 | Loan draw or overdraft advance 1200/1210/1220 → 2010. Accrue 1240 → 4010. Collect 2010 → 1240 plus principal leaf | Draw only overdraft shortfall atomically with payment. Reduce undrawn limit once |
| J08 | Acquire 1300 → 1100 for 10,000. Sell 1310 for 11,000 → 1300 for 10,000 plus 1320 for 1,000. Collect 2010 → 1310. Earn 1320 → 4030 | Require asset custody first. Recognize profit from the approved schedule independently of receipt |
| J09 | Increase allowance 5030 → 1290. Release by inverse. Write off fully covered principal 1290 → principal. Recover 1100 → 4050 | For fully written-off sale also debit remaining 1320 and credit gross 1310 for allowance plus deferred profit. Require approval and case history |
| J10 | Borrow 1100 → 2200. Accrue 5020 → 2210. Repay 2200 plus 2210 → 1100. Place funds or buy security 1130/1140 → 1100. Accrue 1150 → 4020. Redeem at par with yield 1100 → 1130/1140 plus 1150 | Enforce collateral eligibility and unlock only on confirmed payoff |
| J11 | Collect fee 2010 → 4040. Expense 5040/5050 → 2300. Pay 2300 → 1100 or staff 2010. Buy equipment 1400 → 1100. Depreciate 5060 → 1410. Assess 5070 → 2310. Pay 2310 → 1100 | Approved allocation and assessment. Customer payroll is J02, separate from bank wages |
| J12 | Approved shortage 1500/5080 → 1020. Recover 1020 → 1500 or write off 5080 → 1500. Excess cash 1020 → 2130 | Counting alone posts nothing. Route unresolved cases to independent review |
| J13 | Close net revenues to 3020 and close expenses against 3020. Reverse sides for negative balances. Appropriate 3020 → 3030 | Preserve pre-close statements and post each annual effect exactly once |

## Failure boundaries

For an incoming 300 pending across close, leave 1110 and 2130 outstanding and customer availability unchanged. On late confirmation preserve value date, settlement date and actual posting date. Repeated confirmation releases 300 once. In a fresh run reject before finality and verify both clearing balances return to zero.

For a 100 overdraft and no deposit, spend 80. J07 first supplies 80 and payment consumes it in the same transaction. GL 1220 now carries 80. Reject 21, allow 20. An incoming repayment swept from 2010 to 1220 restores only the principal actually paid.

## Independent checks

[Roadmap](ROADMAP.md) F2 verifies all codes, subsidiary keys, balance sides and book eligibility. D2 uses the miniature opening 1020 → 3010 in place of institutional J01. The [payroll fixture](LEDGER.md#golden-payroll-fixture) ends with 1020 debit 14,500, 2010 credit 9,500 and 3010 credit 5,000. P1 compares clearing balances by peer, currency and cutoff against external synthetic statements. P2 reconciles every contract to its control balance.

I1 isolated failure fixture starts with 100 cash capital, lends 100 through a deposit and sends 90 of that deposit to a peer through final settlement. Remaining assets are 10 settlement cash and 100 loan. Deposits are 10 and equity 100. A 40 allowance reduces equity to 60. Writing off the covered 40 leaves equity at 60. Separately, with eligible pledged collateral, a 20 secured borrowing increases cash and debt by 20 without changing earnings. Rebuild statements before and after J13 and compare closing net equity. Reject direct manual journals to customer controls and any balancing plug.

Separate insolvency run with conventional capital 100 and settlement cash 100. Lend 150 by crediting deposits. A 120 allowance leaves net assets 130, deposits 150 and equity −20. If independently eligible funding of 20 is available, cash rises to 120 and total liabilities to 170. Equity remains −20. Escalate insolvency even when immediate cash is positive.
