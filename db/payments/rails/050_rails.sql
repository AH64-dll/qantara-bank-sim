-- P1 Operations: Payment rails, non-routable debit card instruments (CD01),
-- card operation ledger, ATM dispense sessions (CS02), peer clearing & settlement
-- attempts (PY02), external peer statement lines, rail cutoffs, and scheduled
-- payments/bills (PY03).
-- Owned by Operations (db/payments/rails/).
-- Depends on F1-F3, D1 (030-043) and D2 (044). Purely additive; preserves D1/D2 behavior.

CREATE TABLE payments.instrument (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    synthetic_token text NOT NULL CHECK (synthetic_token ~ '^SIM-CARD-[A-Z0-9-]{8,48}$'),
    account uuid NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    kind text NOT NULL CHECK (kind IN ('VIRTUAL_DEBIT', 'PHYSICAL_DEBIT')),
    status text NOT NULL CHECK (status IN ('ISSUED', 'ACTIVE', 'FROZEN', 'EXPIRED', 'CLOSED')),
    expiry date NOT NULL,
    spend_limit bigint NOT NULL CHECK (spend_limit >= 0),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, synthetic_token),
    UNIQUE (run, id, account, book),
    FOREIGN KEY (run, account, book) REFERENCES accounts.account(run, id, book),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX payments_instrument_account_status_idx
    ON payments.instrument (run, account, status);

CREATE TABLE payments.card_authorization (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    instrument uuid NOT NULL,
    account uuid NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    instruction uuid NOT NULL,
    hold uuid NOT NULL,
    merchant_ref text NOT NULL CHECK (btrim(merchant_ref) <> ''),
    auth_code text NOT NULL CHECK (btrim(auth_code) <> ''),
    authorized_amount bigint NOT NULL CHECK (authorized_amount > 0),
    captured_amount bigint NOT NULL DEFAULT 0 CHECK (captured_amount >= 0),
    released_amount bigint NOT NULL DEFAULT 0 CHECK (released_amount >= 0),
    settled_amount bigint NOT NULL DEFAULT 0 CHECK (settled_amount >= 0),
    reversed_amount bigint NOT NULL DEFAULT 0 CHECK (reversed_amount >= 0),
    refunded_amount bigint NOT NULL DEFAULT 0 CHECK (refunded_amount >= 0),
    state text NOT NULL CHECK (state IN (
        'AUTHORIZED', 'PARTIALLY_CAPTURED', 'CAPTURED', 'SETTLED', 'RELEASED', 'EXPIRED', 'REVERSED'
    )),
    expires_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, instruction),
    UNIQUE (run, hold),
    UNIQUE (run, auth_code),
    FOREIGN KEY (run, instrument, account, book) REFERENCES payments.instrument(run, id, account, book),
    FOREIGN KEY (run, account, book) REFERENCES accounts.account(run, id, book),
    FOREIGN KEY (run, instruction) REFERENCES payments.instruction(run, id),
    FOREIGN KEY (run, hold) REFERENCES accounts.hold(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (captured_amount + released_amount <= authorized_amount),
    CHECK (settled_amount + reversed_amount <= captured_amount),
    CHECK (refunded_amount <= settled_amount)
);

CREATE INDEX payments_card_authorization_instrument_state_idx
    ON payments.card_authorization (run, instrument, state);

CREATE TABLE payments.card_operation (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    authorization_id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('CAPTURE', 'RELEASE', 'EXPIRE', 'SETTLE', 'REVERSAL', 'REFUND')),
    operation_ref text NOT NULL CHECK (btrim(operation_ref) <> ''),
    amount bigint NOT NULL CHECK (amount > 0),
    journal uuid,
    evidence uuid,
    request_hash text NOT NULL CHECK (request_hash ~ '^[a-f0-9]{64}$'),
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, authorization_id, kind, operation_ref),
    FOREIGN KEY (run, authorization_id) REFERENCES payments.card_authorization(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, evidence) REFERENCES ledger.evidence_item(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (kind IN ('RELEASE', 'EXPIRE') OR journal IS NOT NULL)
);

CREATE INDEX payments_card_operation_auth_idx
    ON payments.card_operation (run, authorization_id, created_at);

CREATE TABLE payments.atm_session (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    cash_unit uuid NOT NULL,
    branch uuid NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    account uuid NOT NULL,
    instruction uuid NOT NULL,
    hold uuid NOT NULL,
    terminal_ref text NOT NULL CHECK (btrim(terminal_ref) <> ''),
    amount bigint NOT NULL CHECK (amount > 0),
    state text NOT NULL CHECK (state IN (
        'RESERVED', 'DISPENSED', 'RELEASED', 'AMBIGUOUS_PENDING', 'RESOLVED_DISPENSED', 'RESOLVED_RELEASED'
    )),
    dispense_journal uuid,
    discrepancy_case uuid,
    terminal_evidence uuid,
    resolver uuid,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, instruction),
    UNIQUE (run, hold),
    UNIQUE (run, terminal_ref),
    FOREIGN KEY (run, cash_unit, branch, book) REFERENCES payments.cash_unit(run, id, branch, book),
    FOREIGN KEY (run, account, book) REFERENCES accounts.account(run, id, book),
    FOREIGN KEY (run, instruction) REFERENCES payments.instruction(run, id),
    FOREIGN KEY (run, hold) REFERENCES accounts.hold(run, id),
    FOREIGN KEY (run, dispense_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, discrepancy_case) REFERENCES controls.case_record(run, id),
    FOREIGN KEY (run, terminal_evidence) REFERENCES ledger.evidence_item(run, id),
    FOREIGN KEY (run, resolver) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (state NOT IN ('DISPENSED', 'RESOLVED_DISPENSED') OR dispense_journal IS NOT NULL),
    CHECK (state NOT IN ('AMBIGUOUS_PENDING', 'RESOLVED_DISPENSED', 'RESOLVED_RELEASED') OR discrepancy_case IS NOT NULL),
    CHECK (state NOT IN ('RESOLVED_DISPENSED', 'RESOLVED_RELEASED') OR (terminal_evidence IS NOT NULL AND resolver IS NOT NULL))
);

CREATE INDEX payments_atm_session_unit_state_idx
    ON payments.atm_session (run, cash_unit, state);

CREATE TABLE payments.rail_cutoff (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    rail text NOT NULL CHECK (rail IN ('INSTANT', 'BATCH', 'GROSS')),
    cutoff_time time NOT NULL,
    active boolean NOT NULL DEFAULT true,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, rail),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE payments.settlement_attempt (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    instruction uuid NOT NULL,
    rail text NOT NULL CHECK (rail IN ('INSTANT', 'BATCH', 'GROSS', 'CARD')),
    direction text NOT NULL CHECK (direction IN ('OUTGOING', 'INCOMING')),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    branch uuid NOT NULL,
    account uuid NOT NULL,
    amount bigint NOT NULL CHECK (amount > 0),
    currency text NOT NULL DEFAULT 'EGP' CHECK (currency = 'EGP'),
    adapter text NOT NULL CHECK (adapter ~ '^SIM-[A-Z0-9_-]{2,40}$'),
    peer_code text NOT NULL CHECK (btrim(peer_code) <> ''),
    external_ref text NOT NULL CHECK (btrim(external_ref) <> ''),
    state text NOT NULL CHECK (state IN ('ACCEPTED', 'PENDING', 'CONFIRMED', 'SETTLED', 'REJECTED')),
    value_date date NOT NULL,
    settlement_date date,
    peer_ref text CHECK (peer_ref IS NULL OR btrim(peer_ref) <> ''),
    confirmed timestamptz,
    clearing_journal uuid NOT NULL,
    settlement_journal uuid,
    release_journal uuid,
    rejection_journal uuid,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, adapter, external_ref),
    UNIQUE (run, instruction),
    FOREIGN KEY (run, instruction) REFERENCES payments.instruction(run, id),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, account, book) REFERENCES accounts.account(run, id, book),
    FOREIGN KEY (run, clearing_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, settlement_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, release_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, rejection_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (state <> 'SETTLED' OR (peer_ref IS NOT NULL AND settlement_date IS NOT NULL AND confirmed IS NOT NULL AND settlement_journal IS NOT NULL)),
    CHECK (NOT (direction = 'INCOMING' AND state = 'SETTLED') OR release_journal IS NOT NULL),
    CHECK (state <> 'REJECTED' OR rejection_journal IS NOT NULL)
);

CREATE INDEX payments_settlement_attempt_peer_state_idx
    ON payments.settlement_attempt (run, peer_code, book, state, value_date);

CREATE TABLE payments.peer_item (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    adapter text NOT NULL CHECK (adapter ~ '^SIM-[A-Z0-9_-]{2,40}$'),
    peer_code text NOT NULL CHECK (btrim(peer_code) <> ''),
    statement_ref text NOT NULL CHECK (btrim(statement_ref) <> ''),
    cutoff_date date NOT NULL,
    seq integer NOT NULL CHECK (seq > 0),
    external_ref text NOT NULL CHECK (btrim(external_ref) <> ''),
    peer_ref text NOT NULL CHECK (btrim(peer_ref) <> ''),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    currency text NOT NULL DEFAULT 'EGP' CHECK (currency = 'EGP'),
    amount bigint NOT NULL CHECK (amount > 0),
    direction text NOT NULL CHECK (direction IN ('OUTGOING', 'INCOMING')),
    matched uuid,
    statement_digest text NOT NULL CHECK (statement_digest ~ '^[a-f0-9]{64}$'),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, adapter, statement_ref, seq),
    FOREIGN KEY (run, matched) REFERENCES payments.settlement_attempt(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE UNIQUE INDEX payments_peer_item_matched_uq
    ON payments.peer_item (run, matched)
    WHERE matched IS NOT NULL;

CREATE INDEX payments_peer_item_unmatched_idx
    ON payments.peer_item (run, peer_code, cutoff_date)
    WHERE matched IS NULL;

CREATE TABLE payments.schedule (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    client_schedule_id text NOT NULL CHECK (btrim(client_schedule_id) <> ''),
    kind text NOT NULL CHECK (kind IN ('INTERNAL_TRANSFER', 'EXTERNAL_BILL')),
    source_account uuid NOT NULL,
    source_book text NOT NULL CHECK (source_book IN ('CONV', 'ISL')),
    target_account uuid,
    biller_code text CHECK (biller_code IS NULL OR btrim(biller_code) <> ''),
    biller_ref text CHECK (biller_ref IS NULL OR btrim(biller_ref) <> ''),
    peer_code text CHECK (peer_code IS NULL OR btrim(peer_code) <> ''),
    rail text CHECK (rail IS NULL OR rail IN ('INSTANT', 'BATCH', 'GROSS')),
    amount bigint NOT NULL CHECK (amount > 0),
    currency text NOT NULL DEFAULT 'EGP' CHECK (currency = 'EGP'),
    cadence text NOT NULL CHECK (cadence IN ('ONCE', 'DAILY', 'WEEKLY', 'MONTHLY')),
    start_date date NOT NULL,
    end_date date,
    status text NOT NULL CHECK (status IN ('ACTIVE', 'CANCELLED', 'COMPLETED')),
    cancelled_at timestamptz,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, source_account, client_schedule_id),
    FOREIGN KEY (run, source_account, source_book) REFERENCES accounts.account(run, id, book),
    FOREIGN KEY (run, target_account) REFERENCES accounts.account(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (end_date IS NULL OR end_date >= start_date),
    CHECK (kind <> 'INTERNAL_TRANSFER' OR (target_account IS NOT NULL AND target_account <> source_account)),
    CHECK (kind <> 'EXTERNAL_BILL' OR (biller_code IS NOT NULL AND biller_ref IS NOT NULL AND peer_code IS NOT NULL AND rail IS NOT NULL))
);

CREATE TABLE payments.schedule_occurrence (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    schedule uuid NOT NULL,
    scheduled_date date NOT NULL,
    state text NOT NULL CHECK (state IN ('PENDING', 'POSTED', 'SETTLED', 'CANCELLED', 'FAILED')),
    instruction uuid,
    journal uuid,
    executed_at timestamptz,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, schedule, scheduled_date),
    FOREIGN KEY (run, schedule) REFERENCES payments.schedule(run, id),
    FOREIGN KEY (run, instruction) REFERENCES payments.instruction(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (state NOT IN ('POSTED', 'SETTLED') OR instruction IS NOT NULL)
);

CREATE INDEX payments_schedule_occurrence_date_state_idx
    ON payments.schedule_occurrence (run, scheduled_date, state);
