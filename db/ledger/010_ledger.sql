-- F2 Accounting: Ledger schema, canonical chart dictionary, periods, journals, lines, details, reciprocal pairs, evidence and close steps.
-- Owned by Accounting (db/ledger/). Depends only on F1 integration.run(id uuid).
-- External references (actor, branch, account, cash_unit, revision, contract, asset, case_id, instruction)
-- are scoped UUIDs that F3/D1/P2 will link via additive composite foreign keys.

CREATE SCHEMA ledger;

CREATE TABLE ledger.chart_rule (
    code text PRIMARY KEY CHECK (code ~ '^[0-9]{4}$'),
    name text NOT NULL CHECK (name <> ''),
    normal_side text NOT NULL CHECK (normal_side IN ('D', 'C')),
    book_eligibility text NOT NULL CHECK (book_eligibility IN ('C', 'I', 'B')),
    class text NOT NULL CHECK (class IN ('ASSET', 'CONTRA_ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    required_detail_kind text NOT NULL CHECK (
        required_detail_kind IN (
            'ACCOUNT', 'CASH_UNIT', 'RECIPROCAL_PAIR', 'CONTRACT',
            'ASSET', 'CASE', 'INSTRUCTION', 'INSTRUCTION_OR_CASE', 'EVIDENCE'
        )
    ),
    line_mapping text NOT NULL CHECK (line_mapping <> '')
);

-- Canonical EGP simulation chart of accounts v1 (CHART.md).
INSERT INTO ledger.chart_rule (code, name, normal_side, book_eligibility, class, required_detail_kind, line_mapping) VALUES
    ('1010', 'Vault cash', 'D', 'B', 'ASSET', 'CASH_UNIT', 'ASSETS.CASH.VAULT'),
    ('1020', 'Teller cash', 'D', 'B', 'ASSET', 'CASH_UNIT', 'ASSETS.CASH.TELLER'),
    ('1030', 'ATM cash', 'D', 'B', 'ASSET', 'CASH_UNIT', 'ASSETS.CASH.ATM'),
    ('1040', 'Cash in transit', 'D', 'B', 'ASSET', 'EVIDENCE', 'ASSETS.CASH.TRANSIT'),
    ('1100', 'Simulated central settlement balance', 'D', 'B', 'ASSET', 'EVIDENCE', 'ASSETS.SETTLEMENT.CENTRAL'),
    ('1110', 'Incoming clearing receivable', 'D', 'B', 'ASSET', 'INSTRUCTION', 'ASSETS.CLEARING.INCOMING'),
    ('1120', 'Due from other book', 'D', 'B', 'ASSET', 'RECIPROCAL_PAIR', 'ASSETS.INTERBOOK.DUE_FROM'),
    ('1130', 'Peer placement principal', 'D', 'C', 'ASSET', 'EVIDENCE', 'ASSETS.TREASURY.PLACEMENT'),
    ('1140', 'Securities at simulated cost', 'D', 'C', 'ASSET', 'EVIDENCE', 'ASSETS.TREASURY.SECURITIES'),
    ('1150', 'Treasury income accrued', 'D', 'C', 'ASSET', 'EVIDENCE', 'ASSETS.TREASURY.ACCRUED'),
    ('1200', 'Consumer loan principal', 'D', 'C', 'ASSET', 'CONTRACT', 'ASSETS.CREDIT.CONSUMER'),
    ('1210', 'Business loan principal', 'D', 'C', 'ASSET', 'CONTRACT', 'ASSETS.CREDIT.BUSINESS'),
    ('1220', 'Overdraft utilized', 'D', 'C', 'ASSET', 'CONTRACT', 'ASSETS.CREDIT.OVERDRAFT'),
    ('1230', 'Revolving card principal', 'D', 'C', 'ASSET', 'CONTRACT', 'ASSETS.CREDIT.CARD'),
    ('1240', 'Interest receivable', 'D', 'C', 'ASSET', 'CONTRACT', 'ASSETS.CREDIT.INTEREST_RECEIVABLE'),
    ('1290', 'Credit loss allowance', 'C', 'B', 'CONTRA_ASSET', 'EVIDENCE', 'ASSETS.CONTRA.ALLOWANCE'),
    ('1300', 'Goods held for Murabaha', 'D', 'I', 'ASSET', 'ASSET', 'ASSETS.ISLAMIC.INVENTORY'),
    ('1310', 'Gross sale receivable', 'D', 'I', 'ASSET', 'CONTRACT', 'ASSETS.ISLAMIC.RECEIVABLE'),
    ('1320', 'Deferred sale profit', 'C', 'I', 'CONTRA_ASSET', 'CONTRACT', 'ASSETS.CONTRA.DEFERRED_PROFIT'),
    ('1400', 'Equipment cost', 'D', 'B', 'ASSET', 'ASSET', 'ASSETS.FIXED.EQUIPMENT'),
    ('1410', 'Accumulated depreciation', 'C', 'B', 'CONTRA_ASSET', 'ASSET', 'ASSETS.CONTRA.DEPRECIATION'),
    ('1500', 'Confirmed recoverable difference', 'D', 'B', 'ASSET', 'CASE', 'ASSETS.OTHER.RECOVERABLE_DIFF'),
    ('2010', 'Current account deposits', 'C', 'B', 'LIABILITY', 'ACCOUNT', 'LIABILITIES.DEPOSITS.CURRENT'),
    ('2020', 'Savings deposits', 'C', 'C', 'LIABILITY', 'ACCOUNT', 'LIABILITIES.DEPOSITS.SAVINGS'),
    ('2030', 'Term deposits', 'C', 'C', 'LIABILITY', 'CONTRACT', 'LIABILITIES.DEPOSITS.TERM'),
    ('2040', 'Deposit interest payable', 'C', 'C', 'LIABILITY', 'CONTRACT', 'LIABILITIES.DEPOSITS.INTEREST_PAYABLE'),
    ('2100', 'Outgoing clearing payable', 'C', 'B', 'LIABILITY', 'INSTRUCTION', 'LIABILITIES.CLEARING.OUTGOING'),
    ('2110', 'Card clearing payable', 'C', 'B', 'LIABILITY', 'INSTRUCTION', 'LIABILITIES.CLEARING.CARD'),
    ('2120', 'Due to other book', 'C', 'B', 'LIABILITY', 'RECIPROCAL_PAIR', 'LIABILITIES.INTERBOOK.DUE_TO'),
    ('2130', 'Pending or unallocated incoming funds', 'C', 'B', 'LIABILITY', 'INSTRUCTION_OR_CASE', 'LIABILITIES.CLEARING.PENDING'),
    ('2200', 'Secured interbank borrowing', 'C', 'C', 'LIABILITY', 'EVIDENCE', 'LIABILITIES.FUNDING.BORROWING'),
    ('2210', 'Funding cost payable', 'C', 'C', 'LIABILITY', 'EVIDENCE', 'LIABILITIES.FUNDING.COST_PAYABLE'),
    ('2300', 'Operating payables', 'C', 'B', 'LIABILITY', 'EVIDENCE', 'LIABILITIES.OPERATING.PAYABLES'),
    ('2310', 'Simulated tax payable', 'C', 'B', 'LIABILITY', 'EVIDENCE', 'LIABILITIES.TAX.PAYABLE'),
    ('3010', 'Paid-in capital', 'C', 'B', 'EQUITY', 'EVIDENCE', 'EQUITY.CAPITAL'),
    ('3020', 'Retained earnings or deficit', 'C', 'B', 'EQUITY', 'EVIDENCE', 'EQUITY.RETAINED'),
    ('3030', 'Appropriated reserves', 'C', 'B', 'EQUITY', 'EVIDENCE', 'EQUITY.RESERVES'),
    ('4010', 'Credit interest income', 'C', 'C', 'INCOME', 'CONTRACT', 'INCOME.INTEREST.CREDIT'),
    ('4020', 'Treasury yield', 'C', 'C', 'INCOME', 'EVIDENCE', 'INCOME.TREASURY.YIELD'),
    ('4030', 'Earned sale profit', 'C', 'I', 'INCOME', 'CONTRACT', 'INCOME.ISLAMIC.SALE_PROFIT'),
    ('4040', 'Service fee income', 'C', 'B', 'INCOME', 'EVIDENCE', 'INCOME.FEES'),
    ('4050', 'Recovery income', 'C', 'B', 'INCOME', 'EVIDENCE', 'INCOME.RECOVERY'),
    ('5010', 'Deposit interest expense', 'D', 'C', 'EXPENSE', 'CONTRACT', 'EXPENSE.INTEREST.DEPOSIT'),
    ('5020', 'Wholesale funding expense', 'D', 'C', 'EXPENSE', 'EVIDENCE', 'EXPENSE.FUNDING'),
    ('5030', 'Credit loss expense', 'D', 'B', 'EXPENSE', 'EVIDENCE', 'EXPENSE.CREDIT_LOSS'),
    ('5040', 'Staff cost', 'D', 'B', 'EXPENSE', 'EVIDENCE', 'EXPENSE.STAFF'),
    ('5050', 'Operating cost', 'D', 'B', 'EXPENSE', 'EVIDENCE', 'EXPENSE.OPERATING'),
    ('5060', 'Depreciation', 'D', 'B', 'EXPENSE', 'ASSET', 'EXPENSE.DEPRECIATION'),
    ('5070', 'Simulated tax expense', 'D', 'B', 'EXPENSE', 'EVIDENCE', 'EXPENSE.TAX'),
    ('5080', 'Approved cash loss', 'D', 'B', 'EXPENSE', 'CASE', 'EXPENSE.CASH_LOSS');

CREATE TABLE ledger.gl_account (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    code text NOT NULL REFERENCES ledger.chart_rule(code),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    normal_side text NOT NULL CHECK (normal_side IN ('D', 'C')),
    class text NOT NULL CHECK (class IN ('ASSET', 'CONTRA_ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    line_mapping text NOT NULL CHECK (line_mapping <> ''),
    active_from date NOT NULL,
    retired date,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, code, book, active_from),
    UNIQUE (run, id, book),
    CHECK (retired IS NULL OR retired >= active_from)
);

CREATE INDEX ledger_gl_account_lookup_idx ON ledger.gl_account (run, code, book, active_from);

CREATE TABLE ledger.period (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    business_date date NOT NULL,
    state text NOT NULL CHECK (state IN ('OPEN', 'CLOSING', 'SEALED')),
    cutoff timestamptz,
    sealed timestamptz,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, business_date),
    CHECK (
        (state = 'OPEN' AND sealed IS NULL)
        OR (state = 'CLOSING' AND cutoff IS NOT NULL AND sealed IS NULL)
        OR (state = 'SEALED' AND cutoff IS NOT NULL AND sealed IS NOT NULL)
    )
);

CREATE UNIQUE INDEX ledger_period_one_open_per_run ON ledger.period (run) WHERE state = 'OPEN';

CREATE TABLE ledger.journal (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    effect text NOT NULL CHECK (effect <> ''),
    payload_digest text NOT NULL CHECK (payload_digest ~ '^[a-f0-9]{64}$'),
    kind text NOT NULL CHECK (kind IN ('ORDINARY', 'REVERSAL', 'CLOSE_ADJUSTMENT', 'YEAR_CLOSE')),
    rule text NOT NULL CHECK (rule <> ''),
    period uuid NOT NULL,
    revision uuid,
    original uuid,
    value_date date NOT NULL,
    posted timestamptz NOT NULL,
    source_ref text NOT NULL CHECK (source_ref <> ''),
    currency text NOT NULL CHECK (currency = 'EGP'),
    tx_xid xid8 NOT NULL DEFAULT pg_current_xact_id(),
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, effect),
    FOREIGN KEY (run, period) REFERENCES ledger.period(run, id),
    FOREIGN KEY (run, original) REFERENCES ledger.journal(run, id),
    CHECK (original IS NULL OR original <> id),
    CHECK (kind <> 'REVERSAL' OR original IS NOT NULL)
);

CREATE INDEX ledger_journal_period_idx ON ledger.journal (run, period, posted, id);
CREATE INDEX ledger_journal_original_idx ON ledger.journal (run, original) WHERE original IS NOT NULL;

CREATE TABLE ledger.reciprocal_pair (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    instruction uuid NOT NULL,
    source_book text NOT NULL CHECK (source_book IN ('CONV', 'ISL')),
    destination_book text NOT NULL CHECK (destination_book IN ('CONV', 'ISL')),
    amount bigint NOT NULL CHECK (amount > 0),
    state text NOT NULL CHECK (state IN ('OPEN', 'SETTLED', 'REVERSED')),
    original uuid,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, original) REFERENCES ledger.reciprocal_pair(run, id),
    CHECK (source_book <> destination_book),
    CHECK (original IS NULL OR original <> id)
);

CREATE INDEX ledger_reciprocal_pair_state_idx ON ledger.reciprocal_pair (run, state, source_book, destination_book);
CREATE INDEX ledger_reciprocal_pair_instruction_idx ON ledger.reciprocal_pair (run, instruction);

CREATE TABLE ledger.evidence_item (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    kind text NOT NULL CHECK (kind <> ''),
    external_key text NOT NULL CHECK (external_key <> ''),
    version_no integer NOT NULL CHECK (version_no > 0),
    digest text NOT NULL CHECK (digest ~ '^[a-f0-9]{64}$'),
    source_scope text NOT NULL CHECK (source_scope <> ''),
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, kind, external_key, version_no)
);

CREATE TABLE ledger.line (
    run uuid NOT NULL REFERENCES integration.run(id),
    journal uuid NOT NULL,
    seq integer NOT NULL CHECK (seq > 0),
    gl uuid NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    branch uuid NOT NULL,
    servicing_branch uuid,
    account uuid,
    cash_unit uuid,
    side text NOT NULL CHECK (side IN ('D', 'C')),
    amount bigint NOT NULL CHECK (amount > 0),
    account_seq integer,
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, journal, seq),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, gl, book) REFERENCES ledger.gl_account(run, id, book),
    CHECK (
        (account IS NULL AND account_seq IS NULL)
        OR (account IS NOT NULL AND account_seq IS NOT NULL AND account_seq > 0)
    )
);

CREATE UNIQUE INDEX ledger_line_account_seq_uq ON ledger.line (run, account, account_seq) WHERE account IS NOT NULL;
CREATE INDEX ledger_line_gl_book_idx ON ledger.line (run, book, gl);
CREATE INDEX ledger_line_cash_unit_idx ON ledger.line (run, cash_unit) WHERE cash_unit IS NOT NULL;

CREATE TABLE ledger.line_detail (
    run uuid NOT NULL REFERENCES integration.run(id),
    journal uuid NOT NULL,
    seq integer NOT NULL,
    role text NOT NULL CHECK (role <> ''),
    pair uuid,
    contract uuid,
    asset uuid,
    case_id uuid,
    instruction uuid,
    evidence uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, journal, seq, role),
    FOREIGN KEY (run, journal, seq) REFERENCES ledger.line(run, journal, seq),
    FOREIGN KEY (run, pair) REFERENCES ledger.reciprocal_pair(run, id),
    FOREIGN KEY (run, evidence) REFERENCES ledger.evidence_item(run, id),
    CHECK (
        (CASE WHEN pair IS NOT NULL THEN 1 ELSE 0 END)
        + (CASE WHEN contract IS NOT NULL THEN 1 ELSE 0 END)
        + (CASE WHEN asset IS NOT NULL THEN 1 ELSE 0 END)
        + (CASE WHEN case_id IS NOT NULL THEN 1 ELSE 0 END)
        + (CASE WHEN instruction IS NOT NULL THEN 1 ELSE 0 END)
        + (CASE WHEN evidence IS NOT NULL THEN 1 ELSE 0 END) = 1
    )
);

CREATE INDEX ledger_line_detail_pair_idx ON ledger.line_detail (run, pair) WHERE pair IS NOT NULL;
CREATE INDEX ledger_line_detail_contract_idx ON ledger.line_detail (run, contract) WHERE contract IS NOT NULL;
CREATE INDEX ledger_line_detail_asset_idx ON ledger.line_detail (run, asset) WHERE asset IS NOT NULL;

CREATE TABLE ledger.close_step (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    period uuid NOT NULL,
    step text NOT NULL CHECK (step <> ''),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    state text NOT NULL CHECK (state IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED')),
    checkpoint text NOT NULL CHECK (checkpoint <> ''),
    digest text CHECK (digest IS NULL OR digest ~ '^[a-f0-9]{64}$'),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, period, book, step),
    FOREIGN KEY (run, period) REFERENCES ledger.period(run, id),
    CHECK (state <> 'COMPLETED' OR digest IS NOT NULL)
);
