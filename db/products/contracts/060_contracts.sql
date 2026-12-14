-- P2 Products: Dual-book contracts, assets, ownership/possession events,
-- installments, allocations, accrual logs, EG04 credit reports & exposure reservations,
-- hardship amendments, write-offs, and revolving card statements.
-- Owned by Product lead (db/products/contracts/).
-- Depends on F1-F3, D1 (030/031: products.template_version, accounts.account), D2, P1.
-- Purely additive; preserves D1/D2/P1 behavior.

CREATE TABLE products.contract (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    contract_ref text NOT NULL CHECK (btrim(contract_ref) <> ''),
    template uuid NOT NULL,
    account uuid NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    branch uuid NOT NULL,
    product_code text NOT NULL CHECK (product_code IN (
        'AC03', 'AC04', 'CR01', 'CR02', 'CR03', 'CD02', 'IS01'
    )),
    obligor_person uuid,
    obligor_company uuid,
    principal bigint NOT NULL CHECK (principal >= 0),
    limit_amount bigint NOT NULL DEFAULT 0 CHECK (limit_amount >= 0),
    rate numeric(24, 12) CHECK (rate IS NULL OR rate >= 0),
    basis text CHECK (basis IS NULL OR basis IN ('ACTUAL_365', 'ACTUAL_360', 'FIXED_SCHEDULE')),
    starts date NOT NULL,
    ends date,
    state text NOT NULL CHECK (state IN (
        'ACTIVE', 'MATURED', 'PAID_OFF', 'BROKEN', 'WRITTEN_OFF', 'CLOSED', 'SUSPENDED'
    )),
    terms_digest text NOT NULL CHECK (terms_digest ~ '^[a-f0-9]{64}$'),
    accrued_income bigint NOT NULL DEFAULT 0 CHECK (accrued_income >= 0),
    deferred_profit bigint NOT NULL DEFAULT 0 CHECK (deferred_profit >= 0),
    allowance_balance bigint NOT NULL DEFAULT 0 CHECK (allowance_balance >= 0),
    written_off_principal bigint NOT NULL DEFAULT 0 CHECK (written_off_principal >= 0),
    days_past_due integer NOT NULL DEFAULT 0 CHECK (days_past_due >= 0),
    is_insider_exception boolean NOT NULL DEFAULT false,
    exception_resolution_digest text CHECK (exception_resolution_digest IS NULL OR exception_resolution_digest ~ '^[a-f0-9]{64}$'),
    exception_case_id uuid,
    exception_approver uuid,
    reserved_limit bigint NOT NULL DEFAULT 0 CHECK (reserved_limit >= 0),
    created_by uuid NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, contract_ref),
    FOREIGN KEY (run, template, book) REFERENCES products.template_version(run, id, book),
    FOREIGN KEY (run, account, book) REFERENCES accounts.account(run, id, book),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, obligor_person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, obligor_company) REFERENCES organization.company(run, id),
    FOREIGN KEY (run, exception_case_id) REFERENCES controls.case_record(run, id),
    FOREIGN KEY (run, exception_approver) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, created_by) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK ((obligor_person IS NOT NULL) <> (obligor_company IS NOT NULL)),
    CHECK (ends IS NULL OR ends >= starts),
    CHECK (
        (product_code IN ('AC03', 'AC04', 'CR01', 'CR02', 'CR03', 'CD02') AND book = 'CONV')
        OR (product_code = 'IS01' AND book = 'ISL' AND rate IS NULL)
    ),
    CHECK (product_code <> 'CD02' OR principal + reserved_limit <= limit_amount),
    CHECK (
        NOT is_insider_exception
        OR (exception_resolution_digest IS NOT NULL AND exception_case_id IS NOT NULL AND exception_approver IS NOT NULL)
    )
);

CREATE INDEX products_contract_account_state_idx
    ON products.contract (run, account, state);
CREATE INDEX products_contract_book_code_idx
    ON products.contract (run, book, product_code, state);

CREATE TABLE products.asset (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    tag text NOT NULL CHECK (btrim(tag) <> ''),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    branch uuid NOT NULL,
    cost bigint NOT NULL CHECK (cost > 0),
    eligible_value bigint NOT NULL CHECK (eligible_value >= 0),
    status text NOT NULL CHECK (status IN ('ACQUIRED', 'POSSESSED', 'SOLD', 'PLEDGED', 'RETIRED')),
    supplier_ref text NOT NULL CHECK (btrim(supplier_ref) <> ''),
    acquisition_journal uuid,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, tag),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, acquisition_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE products.ownership_event (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    asset uuid NOT NULL,
    cycle integer NOT NULL CHECK (cycle > 0),
    kind text NOT NULL CHECK (kind IN ('ACQUISITION', 'POSSESSION', 'SALE')),
    evidence_digest text NOT NULL CHECK (evidence_digest ~ '^[a-f0-9]{64}$'),
    effective timestamptz NOT NULL,
    contract uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, asset, cycle, kind),
    FOREIGN KEY (run, asset) REFERENCES products.asset(run, id),
    FOREIGN KEY (run, contract) REFERENCES products.contract(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (kind <> 'SALE' OR contract IS NOT NULL)
);

CREATE TABLE products.installment (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    contract uuid NOT NULL,
    seq integer NOT NULL CHECK (seq > 0),
    due date NOT NULL,
    principal bigint NOT NULL CHECK (principal >= 0),
    income bigint NOT NULL CHECK (income >= 0),
    paid_principal bigint NOT NULL DEFAULT 0 CHECK (paid_principal >= 0 AND paid_principal <= principal),
    paid_income bigint NOT NULL DEFAULT 0 CHECK (paid_income >= 0 AND paid_income <= income),
    status text NOT NULL CHECK (status IN ('SCHEDULED', 'PARTIAL', 'PAID', 'OVERDUE', 'WRITTEN_OFF')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, contract, seq),
    FOREIGN KEY (run, contract) REFERENCES products.contract(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (principal + income > 0)
);

CREATE INDEX products_installment_status_due_idx
    ON products.installment (run, status, due);

CREATE TABLE products.allocation (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    installment uuid NOT NULL,
    journal uuid NOT NULL,
    component text NOT NULL CHECK (component IN ('PRINCIPAL', 'INCOME', 'PROFIT', 'FEE')),
    delta bigint NOT NULL CHECK (delta <> 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, installment, journal, component),
    FOREIGN KEY (run, installment) REFERENCES products.installment(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE products.accrual_log (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    contract uuid NOT NULL,
    accrual_date date NOT NULL,
    kind text NOT NULL CHECK (kind IN (
        'LOAN_INTEREST', 'SAVINGS_ACCRUAL', 'SAVINGS_CREDIT', 'TERM_ACCRUAL', 'MURABAHA_PROFIT', 'CARD_INTEREST'
    )),
    amount bigint NOT NULL CHECK (amount > 0),
    journal uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, contract, accrual_date, kind),
    FOREIGN KEY (run, contract) REFERENCES products.contract(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE products.credit_report (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    obligor_person uuid,
    obligor_company uuid,
    report_ref text NOT NULL CHECK (btrim(report_ref) <> ''),
    score integer NOT NULL CHECK (score BETWEEN 300 AND 850),
    valid_until date NOT NULL,
    report_digest text NOT NULL CHECK (report_digest ~ '^[a-f0-9]{64}$'),
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, report_ref),
    FOREIGN KEY (run, obligor_person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, obligor_company) REFERENCES organization.company(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK ((obligor_person IS NOT NULL) <> (obligor_company IS NOT NULL))
);

CREATE TABLE products.related_party (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    person uuid NOT NULL,
    relationship text NOT NULL CHECK (relationship IN ('DIRECTOR', 'EXECUTIVE', 'MAJOR_SHAREHOLDER', 'BOARD_RELATIVE')),
    insider boolean NOT NULL DEFAULT true,
    effective date NOT NULL,
    until date,
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, person, relationship, effective),
    FOREIGN KEY (run, person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (until IS NULL OR until >= effective)
);

CREATE TABLE controls.exposure_group_limit (
    run uuid NOT NULL REFERENCES integration.run(id),
    group_ref uuid NOT NULL,
    cap bigint NOT NULL CHECK (cap >= 0),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, group_ref),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE controls.exposure_reservation (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    group_ref uuid NOT NULL,
    contract uuid NOT NULL,
    amount bigint NOT NULL CHECK (amount > 0),
    status text NOT NULL CHECK (status IN ('ACTIVE', 'RELEASED', 'EXPIRED')),
    expiry timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, group_ref, contract),
    FOREIGN KEY (run, group_ref) REFERENCES controls.exposure_group_limit(run, group_ref),
    FOREIGN KEY (run, contract) REFERENCES products.contract(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX idx_exposure_reservation_group_status
    ON controls.exposure_reservation (run, group_ref, status);

CREATE TABLE products.contract_amendment (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    contract uuid NOT NULL,
    seq integer NOT NULL CHECK (seq > 0),
    amendment_ref text NOT NULL CHECK (btrim(amendment_ref) <> ''),
    kind text NOT NULL CHECK (kind IN ('HARDSHIP_EXTENSION', 'SCHEDULE_AMENDMENT')),
    reason_digest text NOT NULL CHECK (reason_digest ~ '^[a-f0-9]{64}$'),
    original_schedule_digest text NOT NULL CHECK (original_schedule_digest ~ '^[a-f0-9]{64}$'),
    approver uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, contract, seq),
    UNIQUE (run, contract, amendment_ref),
    FOREIGN KEY (run, contract) REFERENCES products.contract(run, id),
    FOREIGN KEY (run, approver) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE products.writeoff_record (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    contract uuid NOT NULL,
    principal_written_off bigint NOT NULL CHECK (principal_written_off > 0),
    deferred_profit_reversed bigint NOT NULL DEFAULT 0 CHECK (deferred_profit_reversed >= 0),
    allowance_used bigint NOT NULL CHECK (allowance_used > 0),
    journal uuid NOT NULL,
    case_id uuid NOT NULL,
    approver uuid NOT NULL,
    recovered_total bigint NOT NULL DEFAULT 0 CHECK (recovered_total >= 0),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, contract),
    FOREIGN KEY (run, contract) REFERENCES products.contract(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, case_id) REFERENCES controls.case_record(run, id),
    FOREIGN KEY (run, approver) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE products.revolving_statement (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    contract uuid NOT NULL,
    statement_date date NOT NULL,
    due_date date NOT NULL,
    opening_principal bigint NOT NULL CHECK (opening_principal >= 0),
    captures_total bigint NOT NULL CHECK (captures_total >= 0),
    payments_total bigint NOT NULL CHECK (payments_total >= 0),
    closing_principal bigint NOT NULL CHECK (closing_principal >= 0),
    minimum_due bigint NOT NULL CHECK (minimum_due >= 0),
    status text NOT NULL CHECK (status IN ('ISSUED', 'PAID', 'OVERDUE')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, contract, statement_date),
    FOREIGN KEY (run, contract) REFERENCES products.contract(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (due_date >= statement_date)
);

CREATE TABLE products.revolving_hold (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    contract uuid NOT NULL,
    hold_ref text NOT NULL CHECK (btrim(hold_ref) <> ''),
    amount bigint NOT NULL CHECK (amount > 0),
    captured_amount bigint NOT NULL DEFAULT 0 CHECK (captured_amount >= 0 AND captured_amount <= amount),
    status text NOT NULL CHECK (status IN ('ACTIVE', 'CAPTURED', 'RELEASED', 'EXPIRED')),
    expires_at timestamptz NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, contract, hold_ref),
    FOREIGN KEY (run, contract) REFERENCES products.contract(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE products.term_break_quote (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    contract uuid NOT NULL,
    quote_ref text NOT NULL CHECK (btrim(quote_ref) <> ''),
    principal bigint NOT NULL CHECK (principal > 0),
    accrued_snapshot bigint NOT NULL CHECK (accrued_snapshot >= 0),
    quoted_interest_payout bigint NOT NULL CHECK (quoted_interest_payout >= 0 AND quoted_interest_payout <= accrued_snapshot),
    forfeited_interest bigint NOT NULL CHECK (forfeited_interest = accrued_snapshot - quoted_interest_payout),
    expires_at timestamptz NOT NULL,
    status text NOT NULL CHECK (status IN ('QUOTED', 'EXECUTED', 'EXPIRED')),
    approver uuid NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, contract, quote_ref),
    FOREIGN KEY (run, contract) REFERENCES products.contract(run, id),
    FOREIGN KEY (run, approver) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);
