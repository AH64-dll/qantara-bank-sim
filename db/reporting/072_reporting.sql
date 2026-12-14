-- I1 Financial Reporting, Close Adjustments, Peer Reconciliation, Close Cycles, and Supervisory Inspection
-- Controls covered: EG02, EG05, EG06, EG08 (ORG-1 simulation only).

CREATE SCHEMA IF NOT EXISTS reporting;

CREATE TABLE reporting.peer_reconciliation (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    period uuid NOT NULL,
    as_of_date date NOT NULL,
    peer_ref text NOT NULL CHECK (btrim(peer_ref) <> ''),
    statement_digest text NOT NULL CHECK (statement_digest ~ '^[a-f0-9]{64}$'),
    internal_clearing_balance bigint NOT NULL,
    peer_clearing_balance bigint NOT NULL,
    variance bigint NOT NULL,
    status text NOT NULL CHECK (status IN ('MATCHED', 'DISCREPANCY')),
    evidence uuid NOT NULL,
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, period, peer_ref, statement_digest),
    FOREIGN KEY (run, period) REFERENCES ledger.period(run, id),
    FOREIGN KEY (run, evidence) REFERENCES ledger.evidence_item(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE reporting.close_adjustment (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    adjustment_ref text NOT NULL CHECK (btrim(adjustment_ref) <> ''),
    period uuid NOT NULL,
    adjustment_kind text NOT NULL CHECK (adjustment_kind IN (
        'ACCRUAL_TRUE_UP', 'TAX_PROVISION', 'RESERVE_APPROPRIATION', 'YEAR_CLOSE', 'RECLASSIFICATION'
    )),
    rule text NOT NULL CHECK (rule IN ('J11', 'J12', 'J13')),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    reason_digest text NOT NULL CHECK (reason_digest ~ '^[a-f0-9]{64}$'),
    lines_digest text NOT NULL CHECK (lines_digest ~ '^[a-f0-9]{64}$'),
    maker_actor uuid NOT NULL,
    maker_person uuid NOT NULL,
    checker_actor uuid,
    checker_person uuid,
    status text NOT NULL CHECK (status IN ('PROPOSED', 'APPROVED', 'POSTED', 'REJECTED')),
    journal uuid,
    evidence uuid NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, adjustment_ref),
    FOREIGN KEY (run, period) REFERENCES ledger.period(run, id),
    FOREIGN KEY (run, maker_actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, maker_person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, checker_actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, checker_person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, evidence) REFERENCES ledger.evidence_item(run, id),
    CHECK (checker_person IS NULL OR checker_person <> maker_person)
);

CREATE TABLE reporting.snapshot (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    period uuid NOT NULL,
    as_of_date date NOT NULL,
    cutoff timestamptz NOT NULL,
    phase text NOT NULL CHECK (phase IN (
        'PRE_QUARTER_CLOSE', 'POST_QUARTER_CLOSE', 'PRE_YEAR_CLOSE', 'POST_YEAR_CLOSE', 'INTERIM_PUBLISHED', 'AUDITED_FINAL'
    )),
    version_no integer NOT NULL CHECK (version_no > 0),
    tb_conv_digest text NOT NULL CHECK (tb_conv_digest ~ '^[a-f0-9]{64}$'),
    tb_isl_digest text NOT NULL CHECK (tb_isl_digest ~ '^[a-f0-9]{64}$'),
    reciprocal_digest text NOT NULL CHECK (reciprocal_digest ~ '^[a-f0-9]{64}$'),
    snapshot_digest text NOT NULL CHECK (snapshot_digest ~ '^[a-f0-9]{64}$'),
    prior_snapshot uuid,
    supersedes_note text,
    published boolean NOT NULL DEFAULT false,
    published_at timestamptz,
    sim_banner boolean NOT NULL DEFAULT true CHECK (sim_banner = true),
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, period, phase, version_no),
    FOREIGN KEY (run, period) REFERENCES ledger.period(run, id),
    FOREIGN KEY (run, prior_snapshot) REFERENCES reporting.snapshot(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX reporting_snapshot_period_idx
    ON reporting.snapshot (run, period, phase, version_no);

CREATE TABLE reporting.statement_version (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    snapshot uuid NOT NULL,
    statement_kind text NOT NULL CHECK (statement_kind IN (
        'BALANCE_SHEET', 'INCOME_STATEMENT', 'CASH_FLOW_SUMMARY', 'TRIAL_BALANCE', 'PRUDENTIAL_RETURN'
    )),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL', 'CONSOLIDATED')),
    currency text NOT NULL DEFAULT 'EGP' CHECK (currency = 'EGP'),
    total_assets bigint NOT NULL,
    total_liabilities bigint NOT NULL,
    total_equity bigint NOT NULL,
    total_income bigint NOT NULL,
    total_expense bigint NOT NULL,
    net_income bigint NOT NULL,
    eliminated_reciprocal bigint NOT NULL DEFAULT 0 CHECK (eliminated_reciprocal >= 0),
    statement_digest text NOT NULL CHECK (statement_digest ~ '^[a-f0-9]{64}$'),
    content_json jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, snapshot, statement_kind, book),
    FOREIGN KEY (run, snapshot) REFERENCES reporting.snapshot(run, id)
);

CREATE TABLE reporting.report_source (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    statement uuid NOT NULL,
    snapshot uuid NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL', 'CONSOLIDATED')),
    gl text NOT NULL CHECK (btrim(gl) <> ''),
    source_kind text NOT NULL CHECK (source_kind IN ('LEDGER_LINE', 'GL_AGGREGATE', 'ELIMINATION')),
    journal uuid,
    line_seq integer,
    debit_amount bigint NOT NULL CHECK (debit_amount >= 0),
    credit_amount bigint NOT NULL CHECK (credit_amount >= 0),
    net_balance bigint NOT NULL,
    eliminated boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, statement) REFERENCES reporting.statement_version(run, id),
    FOREIGN KEY (run, snapshot) REFERENCES reporting.snapshot(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, journal, line_seq) REFERENCES ledger.line(run, journal, seq)
);

CREATE INDEX reporting_report_source_stmt_idx
    ON reporting.report_source (run, statement, gl);

CREATE TABLE reporting.close_cycle_job (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    period uuid NOT NULL,
    retained_branch uuid NOT NULL,
    FOREIGN KEY (run, retained_branch) REFERENCES organization.branch(run, id),
    cycle_kind text NOT NULL CHECK (cycle_kind IN ('QUARTER_CLOSE', 'YEAR_CLOSE')),
    state text NOT NULL CHECK (state IN (
        'PENDING',
        'ROLLED_TO_CLOSING',
        'PRE_CLOSE_SNAPSHOTTED',
        'INCOME_CLOSED_CONV',
        'INCOME_CLOSED_ISL',
        'SEALED',
        'POST_CLOSE_SNAPSHOTTED',
        'COMPLETED'
    )),
    cutoff timestamptz NOT NULL,
    pre_close_snapshot uuid,
    conv_close_journal uuid,
    isl_close_journal uuid,
    post_close_snapshot uuid,
    last_error text,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, period, cycle_kind),
    FOREIGN KEY (run, period) REFERENCES ledger.period(run, id),
    FOREIGN KEY (run, pre_close_snapshot) REFERENCES reporting.snapshot(run, id),
    FOREIGN KEY (run, conv_close_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, isl_close_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, post_close_snapshot) REFERENCES reporting.snapshot(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE reporting.supervisory_inspection (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    snapshot uuid NOT NULL,
    inspector_actor uuid NOT NULL,
    inspector_role text NOT NULL CHECK (inspector_role IN ('SUPERVISOR', 'EXTERNAL_AUDITOR', 'INTERNAL_AUDITOR')),
    inspection_outcome text NOT NULL CHECK (inspection_outcome IN ('PASSED', 'FINDINGS_OPEN', 'ESCALATED')),
    recomputed_digest text NOT NULL CHECK (recomputed_digest ~ '^[a-f0-9]{64}$'),
    findings_json jsonb NOT NULL,
    inspected_at timestamptz NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, snapshot) REFERENCES reporting.snapshot(run, id),
    FOREIGN KEY (run, inspector_actor) REFERENCES organization.actor(run, id)
);
