-- D1 Payments: Cash units, cash counts, payment instructions, immutable revisions,
-- payroll manifest items and append-only state transitions.
-- Owned by Payments (db/payments/day/).
-- Depends on F1 (integration.run), F2 (ledger.journal), F3 (organization.*, controls.case_record),
-- and concurrent D1 Accounts (030/031: accounts.account, accounts.party_link).
-- Deferred upstream FKs from ledger/organization/accounts.hold to payments.* are applied in 039.

CREATE SCHEMA IF NOT EXISTS payments;

CREATE TABLE payments.cash_unit (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    branch uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('VAULT', 'TILL', 'ATM')),
    code text NOT NULL CHECK (btrim(code) <> ''),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    custodian uuid,
    state text NOT NULL CHECK (state IN ('OPEN', 'CLOSED', 'SUSPENDED')),
    balance bigint NOT NULL DEFAULT 0 CHECK (balance >= 0),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, branch, code, book),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, custodian) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX payments_cash_unit_branch_state_idx
    ON payments.cash_unit (run, branch, state);
CREATE INDEX payments_cash_unit_custodian_idx
    ON payments.cash_unit (run, custodian)
    WHERE custodian IS NOT NULL;

CREATE TABLE payments.cash_count (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    unit uuid NOT NULL,
    business_date date NOT NULL,
    attempt integer NOT NULL CHECK (attempt > 0),
    expected bigint NOT NULL CHECK (expected >= 0),
    counted bigint NOT NULL CHECK (counted >= 0),
    variance bigint NOT NULL CHECK (variance = counted - expected),
    counter uuid NOT NULL,
    reviewer uuid,
    discrepancy_case uuid,
    status text NOT NULL CHECK (status IN ('MATCHED', 'VARIANCE_OPEN', 'REVIEWED')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, unit, business_date, attempt),
    FOREIGN KEY (run, unit) REFERENCES payments.cash_unit(run, id),
    FOREIGN KEY (run, counter) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, reviewer) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, discrepancy_case) REFERENCES controls.case_record(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (reviewer IS NULL OR reviewer <> counter),
    CHECK (
        (variance = 0 AND status IN ('MATCHED', 'REVIEWED'))
        OR (variance <> 0 AND status IN ('VARIANCE_OPEN', 'REVIEWED'))
    ),
    CHECK (status <> 'REVIEWED' OR reviewer IS NOT NULL)
);

CREATE INDEX payments_cash_count_date_status_idx
    ON payments.cash_count (run, business_date, status);

CREATE TABLE payments.instruction (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN (
        'OPENING_CASH', 'CASH_DEPOSIT', 'CASH_WITHDRAWAL',
        'PAYROLL', 'TRANSFER', 'REVERSAL', 'HOLD',
        'RETURN', 'EXTERNAL_PAYMENT'
    )),
    initiating_party uuid NOT NULL,
    initiating_party_kind text NOT NULL CHECK (initiating_party_kind IN ('PERSON', 'COMPANY')),
    client_instruction_id text NOT NULL CHECK (btrim(client_instruction_id) <> ''),
    creation_hash text NOT NULL CHECK (creation_hash ~ '^[a-f0-9]{64}$'),
    maker uuid NOT NULL,
    state text NOT NULL CHECK (state IN (
        'DRAFT', 'PENDING_APPROVAL', 'APPROVED', 'POSTED', 'PARTIAL',
        'REJECTED', 'CANCELLED', 'RECONCILIATION_PENDING', 'SETTLED', 'FAILED'
    )),
    current_revision integer NOT NULL DEFAULT 1 CHECK (current_revision > 0),
    parent uuid,
    scheduled timestamptz,
    posted_journal uuid,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, initiating_party, kind, client_instruction_id),
    FOREIGN KEY (run, maker) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, parent) REFERENCES payments.instruction(run, id),
    FOREIGN KEY (run, posted_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (parent IS NULL OR parent <> id),
    CHECK (kind NOT IN ('REVERSAL', 'RETURN') OR parent IS NOT NULL)
);

CREATE INDEX payments_instruction_state_scheduled_idx
    ON payments.instruction (run, state, scheduled);
CREATE INDEX payments_instruction_parent_idx
    ON payments.instruction (run, parent)
    WHERE parent IS NOT NULL;
CREATE INDEX payments_instruction_maker_idx
    ON payments.instruction (run, maker);

CREATE TABLE payments.instruction_revision (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    instruction uuid NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    source uuid,
    target uuid,
    cash_unit uuid,
    branch uuid,
    original_journal uuid,
    total bigint NOT NULL CHECK (total > 0),
    currency text NOT NULL DEFAULT 'EGP' CHECK (currency = 'EGP'),
    digest text NOT NULL CHECK (digest ~ '^[a-f0-9]{64}$'),
    policy text NOT NULL DEFAULT 'ORG-1' CHECK (btrim(policy) <> ''),
    reason text,
    submitted_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, instruction, revision),
    FOREIGN KEY (run, instruction) REFERENCES payments.instruction(run, id),
    FOREIGN KEY (run, source) REFERENCES accounts.account(run, id),
    FOREIGN KEY (run, target) REFERENCES accounts.account(run, id),
    FOREIGN KEY (run, cash_unit) REFERENCES payments.cash_unit(run, id),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, original_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (source IS NULL OR target IS NULL OR source <> target)
);

CREATE INDEX payments_instruction_revision_source_idx
    ON payments.instruction_revision (run, source)
    WHERE source IS NOT NULL;
CREATE INDEX payments_instruction_revision_target_idx
    ON payments.instruction_revision (run, target)
    WHERE target IS NOT NULL;

CREATE TABLE payments.payroll_item (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    revision uuid NOT NULL,
    item_key text NOT NULL CHECK (btrim(item_key) <> ''),
    destination uuid NOT NULL,
    amount bigint NOT NULL CHECK (amount > 0),
    state text NOT NULL CHECK (state IN ('PENDING', 'POSTED', 'FAILED', 'REJECTED', 'CANCELLED')),
    effect text CHECK (effect IS NULL OR btrim(effect) <> ''),
    journal uuid,
    failure_code text,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, revision, item_key),
    FOREIGN KEY (run, revision) REFERENCES payments.instruction_revision(run, id),
    FOREIGN KEY (run, destination) REFERENCES accounts.account(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (state <> 'POSTED' OR (effect IS NOT NULL AND journal IS NOT NULL))
);

CREATE INDEX payments_payroll_item_revision_state_idx
    ON payments.payroll_item (run, revision, state);
CREATE INDEX payments_payroll_item_destination_idx
    ON payments.payroll_item (run, destination);

CREATE TABLE payments.transition (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    instruction uuid NOT NULL,
    seq integer NOT NULL CHECK (seq > 0),
    revision integer NOT NULL CHECK (revision > 0),
    previous text CHECK (previous IS NULL OR previous IN (
        'DRAFT', 'PENDING_APPROVAL', 'APPROVED', 'POSTED', 'PARTIAL',
        'REJECTED', 'CANCELLED', 'RECONCILIATION_PENDING', 'SETTLED', 'FAILED'
    )),
    next text NOT NULL CHECK (next IN (
        'DRAFT', 'PENDING_APPROVAL', 'APPROVED', 'POSTED', 'PARTIAL',
        'REJECTED', 'CANCELLED', 'RECONCILIATION_PENDING', 'SETTLED', 'FAILED'
    )),
    reason text NOT NULL CHECK (btrim(reason) <> ''),
    at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, instruction, seq),
    FOREIGN KEY (run, instruction) REFERENCES payments.instruction(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX payments_transition_instruction_idx
    ON payments.transition (run, instruction, seq);
