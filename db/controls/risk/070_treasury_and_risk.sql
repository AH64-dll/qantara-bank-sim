-- I1 Institutional Treasury, Collateral, Risk, Capital, Governance, and Recovery Tables
-- Controls covered: EG02, EG03, EG04, EG05, EG08, EG11 (ORG-1 simulation only).

CREATE SCHEMA IF NOT EXISTS controls;

CREATE TABLE controls.capital_contribution (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    company uuid NOT NULL,
    branch uuid NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    equity_gl text NOT NULL CHECK (equity_gl IN ('3010', '3020', '3030')),
    amount bigint NOT NULL CHECK (amount > 0),
    contribution_ref text NOT NULL CHECK (btrim(contribution_ref) <> ''),
    value_date date NOT NULL,
    journal uuid NOT NULL,
    evidence uuid NOT NULL,
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, contribution_ref),
    FOREIGN KEY (run, company) REFERENCES organization.company(run, id),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, evidence) REFERENCES ledger.evidence_item(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX controls_capital_contribution_book_idx
    ON controls.capital_contribution (run, book, value_date);

CREATE TABLE controls.collateral_asset (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    asset_ref text NOT NULL CHECK (btrim(asset_ref) <> ''),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    branch uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN (
        'GOVERNMENT_SECURITY', 'CORPORATE_BOND', 'INTERBANK_PLACEMENT', 'REAL_ESTATE', 'SUKUK', 'CASH_MARGIN'
    )),
    face_value bigint NOT NULL CHECK (face_value > 0),
    eligible_value bigint NOT NULL CHECK (eligible_value > 0 AND eligible_value <= face_value),
    haircut_bps integer NOT NULL CHECK (haircut_bps BETWEEN 0 AND 10000),
    maturity_date date NOT NULL,
    status text NOT NULL CHECK (status IN ('AVAILABLE', 'LOCKED', 'RETIRED')),
    evidence uuid NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, asset_ref),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, evidence) REFERENCES ledger.evidence_item(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX controls_collateral_asset_status_idx
    ON controls.collateral_asset (run, book, status);

CREATE TABLE controls.treasury_funding (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    funding_ref text NOT NULL CHECK (btrim(funding_ref) <> ''),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    branch uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('INTERBANK_BORROWING', 'SECURED_BORROWING', 'SUBORDINATED_DEBT')),
    gl_code text NOT NULL CHECK (gl_code IN ('2110', '2200', '2210')),
    counterparty_ref text NOT NULL CHECK (btrim(counterparty_ref) <> ''),
    principal bigint NOT NULL CHECK (principal > 0),
    accrued_cost bigint NOT NULL DEFAULT 0 CHECK (accrued_cost >= 0),
    annual_rate numeric(9, 6) NOT NULL CHECK (annual_rate >= 0),
    value_date date NOT NULL,
    maturity_date date NOT NULL,
    status text NOT NULL CHECK (status IN ('ACTIVE', 'REPAID')),
    evidence uuid NOT NULL,
    journal uuid NOT NULL,
    repayment_journal uuid,
    maker_actor uuid NOT NULL,
    checker_actor uuid NOT NULL,
    maker_person uuid NOT NULL,
    checker_person uuid NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, funding_ref),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, evidence) REFERENCES ledger.evidence_item(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, repayment_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, maker_actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, checker_actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, maker_person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, checker_person) REFERENCES organization.person(run, id),
    CHECK (maturity_date >= value_date),
    CHECK (maker_person <> checker_person)
);

CREATE INDEX controls_treasury_funding_status_idx
    ON controls.treasury_funding (run, book, status, maturity_date);

CREATE TABLE controls.collateral_pledge (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    pledge_ref text NOT NULL CHECK (btrim(pledge_ref) <> ''),
    contract uuid,
    funding uuid,
    asset uuid,
    product_asset uuid,
    eligible_value bigint NOT NULL CHECK (eligible_value > 0),
    pledged timestamptz NOT NULL,
    released timestamptz,
    release_journal uuid,
    status text NOT NULL CHECK (status IN ('PLEDGED', 'RELEASED')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    release_actor uuid,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, pledge_ref),
    FOREIGN KEY (run, contract) REFERENCES products.contract(run, id),
    FOREIGN KEY (run, funding) REFERENCES controls.treasury_funding(run, id),
    FOREIGN KEY (run, asset) REFERENCES controls.collateral_asset(run, id),
    FOREIGN KEY (run, product_asset) REFERENCES products.asset(run, id),
    FOREIGN KEY (run, release_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, release_actor) REFERENCES organization.actor(run, id),
    CHECK ((contract IS NOT NULL) <> (funding IS NOT NULL)),
    CHECK ((asset IS NOT NULL) <> (product_asset IS NOT NULL)),
    CHECK (released IS NULL OR released >= pledged),
    CHECK ((status = 'PLEDGED' AND released IS NULL) OR (status = 'RELEASED' AND released IS NOT NULL))
);

CREATE INDEX controls_collateral_pledge_funding_idx
    ON controls.collateral_pledge (run, funding, status);

CREATE UNIQUE INDEX controls_collateral_pledge_active_asset_uq
    ON controls.collateral_pledge (run, asset)
    WHERE asset IS NOT NULL AND status = 'PLEDGED';

CREATE UNIQUE INDEX controls_collateral_pledge_active_prod_asset_uq
    ON controls.collateral_pledge (run, product_asset)
    WHERE product_asset IS NOT NULL AND status = 'PLEDGED';

CREATE TABLE controls.treasury_placement (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    placement_ref text NOT NULL CHECK (btrim(placement_ref) <> ''),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    branch uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN (
        'INTERBANK_PLACEMENT', 'GOV_SECURITY', 'INVESTMENT_SECURITY', 'SUKUK_HOLDING'
    )),
    gl_code text NOT NULL CHECK (gl_code IN ('1110', '1130', '1140', '1150', '1300')),
    counterparty_ref text NOT NULL CHECK (btrim(counterparty_ref) <> ''),
    principal bigint NOT NULL CHECK (principal > 0),
    face_value bigint NOT NULL CHECK (face_value > 0),
    accrued_yield bigint NOT NULL DEFAULT 0 CHECK (accrued_yield >= 0),
    annual_rate numeric(9, 6) NOT NULL CHECK (annual_rate >= 0),
    value_date date NOT NULL,
    maturity_date date NOT NULL,
    status text NOT NULL CHECK (status IN ('ACTIVE', 'REDEEMED')),
    evidence uuid NOT NULL,
    journal uuid NOT NULL,
    redemption_journal uuid,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, placement_ref),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, evidence) REFERENCES ledger.evidence_item(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, redemption_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (maturity_date >= value_date)
);

CREATE INDEX controls_treasury_placement_status_idx
    ON controls.treasury_placement (run, book, status, maturity_date);

CREATE TABLE controls.board_limit (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    policy_version text NOT NULL CHECK (btrim(policy_version) <> ''),
    limit_code text NOT NULL CHECK (btrim(limit_code) <> ''),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL', 'CONSOLIDATED')),
    limit_kind text NOT NULL CHECK (limit_kind IN (
        'MIN_LCR_BPS', 'MIN_NSFR_BPS', 'MAX_MATURITY_GAP_PIASTRES',
        'MIN_CAPITAL_RATIO_BPS', 'CONCENTRATION_CAP_BPS', 'LIQUIDITY_BUFFER_FLOOR',
        'INSOLVENCY_EQUITY_FLOOR'
    )),
    threshold_value bigint NOT NULL,
    unit text NOT NULL CHECK (unit IN ('BPS', 'PIASTRES')),
    effective_date date NOT NULL,
    superseded_date date,
    board_meeting uuid NOT NULL,
    approved_by_person uuid NOT NULL,
    published_actor uuid NOT NULL,
    status text NOT NULL CHECK (status IN ('ACTIVE', 'SUPERSEDED')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, limit_code, policy_version),
    FOREIGN KEY (run, board_meeting) REFERENCES organization.meeting(run, id),
    FOREIGN KEY (run, approved_by_person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, published_actor) REFERENCES organization.actor(run, id),
    CHECK (superseded_date IS NULL OR superseded_date >= effective_date)
);

CREATE INDEX controls_board_limit_active_idx
    ON controls.board_limit (run, limit_kind, book, status, effective_date);

CREATE TABLE controls.committee_charter (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    committee uuid NOT NULL,
    committee_type text NOT NULL CHECK (committee_type IN (
        'AUDIT', 'RISK', 'NOMINATION_REMUNERATION', 'COMPLIANCE_ETHICS'
    )),
    max_term_years integer NOT NULL CHECK (max_term_years BETWEEN 1 AND 3),
    min_non_executive integer NOT NULL CHECK (min_non_executive >= 0),
    approved_meeting uuid NOT NULL,
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, committee),
    UNIQUE (run, committee_type),
    FOREIGN KEY (run, committee) REFERENCES organization.committee(run, id),
    FOREIGN KEY (run, approved_meeting) REFERENCES organization.meeting(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE controls.auditor_appointment (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    person uuid NOT NULL,
    bank_company uuid NOT NULL,
    committee uuid NOT NULL,
    firm_ref text NOT NULL CHECK (btrim(firm_ref) <> ''),
    appointed_date date NOT NULL,
    term_until date NOT NULL,
    status text NOT NULL CHECK (status IN ('ACTIVE', 'RETIRED', 'REMOVED')),
    audit_meeting uuid NOT NULL,
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, person, appointed_date),
    FOREIGN KEY (run, person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, bank_company) REFERENCES organization.company(run, id),
    FOREIGN KEY (run, committee) REFERENCES organization.committee(run, id),
    FOREIGN KEY (run, audit_meeting) REFERENCES organization.meeting(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (term_until >= appointed_date AND term_until <= (appointed_date + interval '3 years')::date)
);

CREATE TABLE controls.risk_snapshot (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    as_of_date date NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL', 'CONSOLIDATED')),
    period uuid NOT NULL,
    liquid_assets bigint NOT NULL,
    net_cash_outflows_30d bigint NOT NULL,
    lcr_bps bigint NOT NULL,
    available_stable_funding bigint NOT NULL,
    required_stable_funding bigint NOT NULL,
    nsfr_bps bigint NOT NULL,
    maturity_gap_30d bigint NOT NULL,
    total_assets bigint NOT NULL,
    total_liabilities bigint NOT NULL,
    total_equity bigint NOT NULL,
    capital_ratio_bps bigint NOT NULL,
    liquidity_status text NOT NULL CHECK (liquidity_status IN ('HEALTHY', 'WATCH', 'ILLIQUID_WARNING', 'BREACH')),
    solvency_status text NOT NULL CHECK (solvency_status IN ('SOLVENT', 'WARNING', 'NEGATIVE_EQUITY_INSOLVENT')),
    overall_status text NOT NULL CHECK (overall_status IN (
        'NORMAL', 'ELEVATED', 'LIQUIDITY_STRESS', 'INSOLVENT_ESCALATED'
    )),
    policy_version text NOT NULL CHECK (btrim(policy_version) <> ''),
    report_digest text NOT NULL CHECK (report_digest ~ '^[a-f0-9]{64}$'),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, as_of_date, book, report_digest),
    FOREIGN KEY (run, period) REFERENCES ledger.period(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX controls_risk_snapshot_date_idx
    ON controls.risk_snapshot (run, as_of_date, book);

CREATE TABLE controls.maturity_bucket (
    run uuid NOT NULL REFERENCES integration.run(id),
    snapshot uuid NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL', 'CONSOLIDATED')),
    bucket_code text NOT NULL CHECK (bucket_code IN (
        'OVERNIGHT', 'D2_7', 'D8_30', 'D31_90', 'D91_365', 'OVER_1Y'
    )),
    asset_inflows bigint NOT NULL,
    liability_outflows bigint NOT NULL,
    net_gap bigint NOT NULL,
    cumulative_gap bigint NOT NULL,
    PRIMARY KEY (run, snapshot, book, bucket_code),
    FOREIGN KEY (run, snapshot) REFERENCES controls.risk_snapshot(run, id)
);

CREATE TABLE controls.recovery_escalation (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    escalation_ref text NOT NULL CHECK (btrim(escalation_ref) <> ''),
    case_id uuid NOT NULL,
    snapshot uuid NOT NULL,
    trigger_kind text NOT NULL CHECK (trigger_kind IN (
        'LIQUIDITY_SHORTFALL', 'CAPITAL_DEFICIENCY', 'NEGATIVE_EQUITY_INSOLVENCY', 'COMBINED_CRISIS'
    )),
    severity text NOT NULL CHECK (severity IN ('AMBER', 'RED', 'SUPERVISORY_ESCALATION')),
    board_notified timestamptz NOT NULL,
    supervisor_notified timestamptz,
    supervisor_actor uuid,
    executive_suppression_blocked boolean NOT NULL DEFAULT false,
    resolution_status text NOT NULL CHECK (resolution_status IN (
        'OPEN', 'RECOVERY_PLAN_ACTIVE', 'RETEST_PASSED', 'RETEST_FAILED', 'CLOSED'
    )),
    committee_meeting uuid,
    recovery_plan_digest text NOT NULL CHECK (recovery_plan_digest ~ '^[a-f0-9]{64}$'),
    retest_snapshot uuid,
    retest_auditor_actor uuid,
    retest_passed boolean,
    closed_at timestamptz,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, escalation_ref),
    FOREIGN KEY (run, case_id) REFERENCES controls.case_record(run, id),
    FOREIGN KEY (run, snapshot) REFERENCES controls.risk_snapshot(run, id),
    FOREIGN KEY (run, supervisor_actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, committee_meeting) REFERENCES organization.meeting(run, id),
    FOREIGN KEY (run, retest_snapshot) REFERENCES controls.risk_snapshot(run, id),
    FOREIGN KEY (run, retest_auditor_actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX controls_recovery_escalation_status_idx
    ON controls.recovery_escalation (run, resolution_status, severity);

CREATE TABLE controls.recovery_action (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    escalation uuid NOT NULL,
    seq integer NOT NULL CHECK (seq > 0),
    action_kind text NOT NULL CHECK (action_kind IN (
        'CAPITAL_INJECTION', 'LIQUIDITY_BUFFER_RAISE', 'ASSET_DELEVERAGING', 'SUPERVISORY_ORDER', 'RETEST_ATTESTATION'
    )),
    amount bigint NOT NULL CHECK (amount >= 0),
    journal uuid,
    evidence uuid,
    notes_en text NOT NULL CHECK (btrim(notes_en) <> ''),
    notes_ar text NOT NULL CHECK (btrim(notes_ar) <> ''),
    executed_at timestamptz NOT NULL,
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, escalation, seq),
    FOREIGN KEY (run, escalation) REFERENCES controls.recovery_escalation(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, evidence) REFERENCES ledger.evidence_item(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);
