# Relational specification v1

Planning dictionary for [DATABASE.md](DATABASE.md). Each row defines a relation. The implicit primary key is (run UUID, id UUID) unless K replaces id with the listed fields. Prefix all keys, indexes and foreign keys with run. U is unique, I is a lookup index. References use @target and carry the same run. All tables have a required run referencing the deployment's run registry. Each registry row pins one bank entity, calendar, policy set and fixture digest. No cross-store foreign keys.

Bare fields are nonempty text codes or labels. Suffixes are :t timestamptz, :d date, :n integer, :m bigint piastres, :r numeric(24,12), :j validated jsonb and :u UUID. A trailing ? permits null. All mutable aggregates include a positive bigint version and updated_at:t. All facts retain created_at:t, actor reference and correlation:u. Use a scoped system actor for bootstrap. Money is positive unless explicitly a balance, delta or zero-capable limit. Book is CONV or ISL. EGP is the only currency. Freeze source versions for all decisions.

## Organization and controls

| Relation | Fields | Keys and checks |
| --- | --- | --- |
| organization.person | alias, status, synthetic_ref | U synthetic_ref |
| organization.actor | subject, person@person?, kind, status | U subject. Human requires person |
| organization.branch | code, region, parent@branch?, status | U code. No cycles |
| organization.company | registry_ref, name, status | U registry_ref |
| organization.ownership | company@company, owner@person?, parent@company?, share:r, effective:d, until:d? | Exactly one owner type. Validate cycles and total share under lock |
| organization.role_grant | person@person, role, action, purpose, policy, scope_kind, branch@branch?, book?, ceiling:m?, delegated_from@role_grant?, effective:t, until:t?, revoked:t?, issuer@person, reviewer@person | I person,role,effective. Resolve logins to person. Check parent validity and restrict delegation to narrower or equal scope. Distinct reviewers. Missing scope never implies global |
| organization.mandate | company@company, person@person, account@account, action, ceiling:m, quorum:n, effective:t, until:t? | I company,account,action. Quorum positive |
| organization.approval | revision@instruction_revision, person@person, mandate@mandate?, decision, policy, decided:t | U revision,person. Check maker, active grant and quorum |
| organization.committee | code, mandate_version | U code,mandate_version |
| organization.membership | committee@committee, person@person, role, starts:d, ends:d | I committee,starts. Check eligibility at meeting date |
| organization.meeting | committee@committee, convened:t, minutes_digest, resolution | I committee,convened |
| organization.vote | meeting@meeting, person@person, capacity, conflict, decision | U meeting,person. Attendees without votes recorded separately by capacity |
| controls.case_record | category, subject_ref:u, owner@actor, purpose, status, opened:t, due:t? | I owner,status,due. Typed subject and restricted purpose |
| controls.case_event | case_id@case_record, seq:n, action, evidence_digest, due:t? | U case_id,seq. Append only |
| controls.audit_event | action, resource_type, resource:u, purpose, policy, outcome, at:t | I resource_type,resource,at. Append only including denials |
| controls.exposure_reservation | group_ref:u, contract@contract, amount:m, status, expiry:t | I group_ref,status. Serialize on group limit |
| controls.limit_bucket | scope, rule, window_start:t, cap:m, consumed:m | U scope,rule,window_start. Nonnegative values |
| controls.collateral_pledge | asset@asset, contract@contract, amount:m, status, released:t? | I asset,status. Lock asset before reserving capacity |

## Products, accounts and payments

| Relation | Fields | Keys and checks |
| --- | --- | --- |
| products.template_version | code, revision:n, book, terms:j, rule, valid_from:d, valid_to:d?, status | U code,book,revision. Immutable approved terms |
| products.review | template@template_version, function_code, reviewer@person, decision, expires:t? | I template,function_code. Separate approvals under EG12 |
| products.contract | template@template_version, account@account, principal:m, rate:r?, basis?, starts:d, ends:d?, state, terms_digest | I account,state. Match template and account books. Principal may start at zero |
| products.asset | tag, book, cost:m, eligible_value:m, status | U tag. Eligible value may be zero |
| products.ownership_event | asset@asset, cycle:n, kind, evidence_digest, effective:t, contract@contract? | U asset,cycle,kind for acquisition, possession and sale |
| products.installment | contract@contract, seq:n, due:d, principal:m, income:m, status | U contract,seq. Nonnegative components. I status,due |
| products.allocation | installment@installment, journal@journal, component, delta:m | U installment,journal,component. Signed correction links |
| accounts.account | reference, branch@branch, book, currency, template@template_version, status, opened:d, closed:d? | U reference. Immutable book. Verify product eligibility |
| accounts.party_link | account@account, person@person?, company@company?, capacity, effective:t, until:t? | Exactly one party. Index both party lookups |
| accounts.position | account@account, booked:m, reserved:m, overdraft_limit:m, facility@contract?, last_seq:n | K account. Signed booked, other amounts nonnegative. Require a linked facility for a positive ceiling. Lock and reconcile utilization to GL 1220 |
| accounts.hold | account@account, instruction@instruction, original:m, captured:m, released:m, expires:t, state | U account,instruction. Nonnegative consumed amounts sum at most original. I state,expires |
| payments.instruction | kind, initiating_party:u, client_instruction_id, creation_hash, maker@actor, state, current_revision:n, parent@instruction?, scheduled:t? | U initiating_party,kind,client_instruction_id. Verify party against scoped person or company. I state,scheduled. Parent for reversal or return |
| payments.instruction_revision | instruction@instruction, revision:n, source@account?, target@account?, total:m, currency, digest, policy | U instruction,revision. Immutable after submission |
| payments.payroll_item | revision@instruction_revision, item_key, destination@account, amount:m, state, effect? | U revision,item_key. Match manifest total before approval |
| payments.transition | instruction@instruction, seq:n, previous?, next, reason, at:t | U instruction,seq. Reject illegal transitions |
| payments.settlement_attempt | instruction@instruction, adapter, external_ref, state, value_date:d, settlement_date:d?, peer_ref?, confirmed:t? | U adapter,external_ref. Retry same economic reference. Final settlement requires peer reference and settlement date |
| payments.peer_item | adapter, statement_ref, seq:n, external_ref, amount:m, direction, matched@settlement_attempt? | U adapter,statement_ref,seq. Preserve unmatched lines |
| payments.instrument | synthetic_token, account@account, kind, status, expiry:d, limit:m | U synthetic_token. Non-routable |
| payments.cash_unit | branch@branch, kind, code, book, custodian@actor?, state | U branch,code,book. Vault, till or ATM |
| payments.cash_count | unit@cash_unit, business_date:d, attempt:n, counted:m, counter@person, reviewer@person? | U unit,business_date,attempt. Zero allowed. No self-review |

## Accounting, integration and reporting

| Relation | Fields | Keys and checks |
| --- | --- | --- |
| ledger.gl_account | code, book, normal_side, class, line_mapping, active_from:d, retired:d? | U code,book,active_from. No overlapping validity |
| ledger.period | business_date:d, state, cutoff:t?, sealed:t? | U business_date. At most one OPEN per run |
| ledger.journal | effect, kind, rule, period@period, revision@instruction_revision?, original@journal?, value_date:d, posted:t, source_ref, currency | U effect. Distinct effect per installment, partial reversal or accrual date |
| ledger.line | journal@journal, seq:n, gl@gl_account, book, branch@branch, account@account?, cash_unit@cash_unit?, side, amount:m, account_seq:n? | K journal,seq. D or C. U account,account_seq when account present. Match dimensions |
| ledger.reciprocal_pair | instruction@instruction, source_book, destination_book, amount:m, state, original@reciprocal_pair? | Distinct books. Match open and settlement legs by amount and opposite side |
| ledger.line_detail | journal@journal, seq:n, role, pair@reciprocal_pair?, contract@contract?, asset@asset?, case_id@case_record?, instruction@instruction?, evidence@evidence_item? | K journal,seq,role. Composite FK to line. Exactly one typed reference per role |
| ledger.evidence_item | kind, external_key, version_no:n, digest, source_scope | U kind,external_key,version_no. Immutable evidence for counts, shifts, lots, model runs and other subsidiary records |
| ledger.close_step | period@period, step, book, state, checkpoint, digest? | U period,book,step. Restart from committed checkpoint |
| integration.request_result | principal@actor, operation, request_key, input_hash, status:n, result:j, completed:t | U principal,operation,request_key. Claim via transaction lock before final insert |
| integration.outbox | aggregate:u, kind, aggregate_version:n, payload:j, occurred:t, published:t? | U aggregate,aggregate_version,kind. I occurred where unpublished |
| integration.consumer_inbox | consumer, event:u, processed:t | K consumer,event. Commit with local effect |
| reporting.snapshot | period@period, revision:n, source_digest, created:t, signer@person | U period,revision. Immutable |
| reporting.statement_version | snapshot@snapshot, kind, scope, version_no:n, predecessor@statement_version?, digest | U snapshot,kind,scope,version_no |
| reporting.report_source | statement@statement_version, cell, journal@journal, seq:n, signed_value:m, rule | K statement,cell,journal,seq,rule. Composite FK to line. Signed values |

Require all subsidiary roles listed in [the chart](CHART.md) before commit. Use direct account and cash unit references where present. For 1120 and 2120 require the same reciprocal pair ID and verify both sides together. For 1220 require the linked facility. For 1300 require the asset. Validate evidence type and run for other references. Late independent statements attach through reconciliation links without rewriting the journal.

## Isolation and acceptance

The simulator stores manifest(run, seed, versions, calendar, digest), command(run, ordinal, due_instant, actor_ref, command_key, payload_digest, result_ref) and checkpoint(run, ordinal, clock, stream_state, snapshot_ref). Unique run and command key. The peer store keeps independent journal lines keyed by run, peer, settlement reference and line number. Share external references only. Store full replay payloads as immutable content-addressed synthetic artifacts.

F1 generates migrations in dependency order, adding cyclic references after table creation. F2 tests deferred per-book balancing, account sequence uniqueness, immutable postings and failed rollback with no partial effects. F3 tests mismatched runs across each foreign key, duplicate person approvals and revoked scopes. D1 checks simultaneous holds, lost responses and edits after approval. I1 reconstructs each statement from source lines and exposes any orphan, stale or duplicate reference. Keep the single-writer protocol in [DATABASE.md](DATABASE.md) for multi-row invariants that row checks cannot prove.
