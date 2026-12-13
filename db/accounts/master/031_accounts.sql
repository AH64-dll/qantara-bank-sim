-- D1 Accounts: Account master, party links, lifecycle invariants, and real FK integration
-- for accounts.position(run, account, book) and organization.mandate(run, account).
-- Owned by Accounts (db/accounts/master/). Depends on migrations 001..030 only.
-- Controls: EG04, EG07, EG09, EG12 (proposed simulation rules under ORG-1).

CREATE SCHEMA IF NOT EXISTS accounts;

CREATE TABLE accounts.account (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    reference text NOT NULL CHECK (btrim(reference) <> ''),
    branch uuid NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    currency text NOT NULL DEFAULT 'EGP' CHECK (currency = 'EGP'),
    template uuid NOT NULL,
    status text NOT NULL CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
    opened date NOT NULL,
    closed date,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, reference),
    UNIQUE (run, id, book),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, template, book) REFERENCES products.template_version(run, id, book),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (
        (status = 'CLOSED' AND closed IS NOT NULL AND closed >= opened)
        OR (status IN ('ACTIVE', 'FROZEN') AND closed IS NULL)
    )
);

CREATE INDEX idx_accounts_account_branch
    ON accounts.account (run, branch, status);
CREATE INDEX idx_accounts_account_template
    ON accounts.account (run, template);
CREATE INDEX idx_accounts_account_status
    ON accounts.account (run, status);

CREATE TABLE accounts.party_link (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    account uuid NOT NULL,
    person uuid,
    company uuid,
    capacity text NOT NULL CHECK (capacity IN ('OWNER', 'BENEFICIAL_OWNER', 'SIGNATORY', 'PREPARER', 'GUARDIAN')),
    effective timestamptz NOT NULL,
    until timestamptz,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, account) REFERENCES accounts.account(run, id),
    FOREIGN KEY (run, person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, company) REFERENCES organization.company(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK ((person IS NOT NULL)::int + (company IS NOT NULL)::int = 1),
    CHECK (capacity NOT IN ('BENEFICIAL_OWNER', 'SIGNATORY', 'PREPARER') OR person IS NOT NULL),
    CHECK (until IS NULL OR until > effective)
);

CREATE INDEX idx_accounts_party_link_account
    ON accounts.party_link (run, account, capacity, effective);
CREATE INDEX idx_accounts_party_link_person
    ON accounts.party_link (run, person, capacity)
    WHERE person IS NOT NULL;
CREATE INDEX idx_accounts_party_link_company
    ON accounts.party_link (run, company, capacity)
    WHERE company IS NOT NULL;
CREATE UNIQUE INDEX uq_accounts_party_link_active_owner
    ON accounts.party_link (run, account)
    WHERE capacity = 'OWNER' AND until IS NULL;
CREATE UNIQUE INDEX uq_accounts_party_link_active_person
    ON accounts.party_link (run, account, person, capacity)
    WHERE person IS NOT NULL AND until IS NULL;
CREATE UNIQUE INDEX uq_accounts_party_link_active_company
    ON accounts.party_link (run, account, company, capacity)
    WHERE company IS NOT NULL AND until IS NULL;

CREATE FUNCTION accounts.validate_account_insert() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    branch_status text;
    tmpl_status text;
    tmpl_valid_from date;
    tmpl_valid_to date;
BEGIN
    IF NEW.status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Newly opened account % must start in ACTIVE status', NEW.id
            USING ERRCODE = '23514';
    END IF;

    SELECT status INTO branch_status
    FROM organization.branch
    WHERE run = NEW.run AND id = NEW.branch;

    IF NOT FOUND OR branch_status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Branch % is not ACTIVE in run %', NEW.branch, NEW.run
            USING ERRCODE = '23514';
    END IF;

    SELECT status, valid_from, valid_to
    INTO tmpl_status, tmpl_valid_from, tmpl_valid_to
    FROM products.template_version
    WHERE run = NEW.run AND id = NEW.template AND book = NEW.book;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Template % not found for book % in run %', NEW.template, NEW.book, NEW.run
            USING ERRCODE = '23503';
    END IF;

    IF tmpl_status NOT IN ('APPROVED', 'EFFECTIVE') THEN
        RAISE EXCEPTION 'Template % is not APPROVED or EFFECTIVE (status: %)', NEW.template, tmpl_status
            USING ERRCODE = '23514';
    END IF;

    IF NEW.opened < tmpl_valid_from OR (tmpl_valid_to IS NOT NULL AND NEW.opened > tmpl_valid_to) THEN
        RAISE EXCEPTION 'Account opened date % is outside template % validity window [%, %]',
            NEW.opened, NEW.template, tmpl_valid_from, tmpl_valid_to
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_accounts_account_before_insert
    BEFORE INSERT ON accounts.account
    FOR EACH ROW EXECUTE FUNCTION accounts.validate_account_insert();

CREATE FUNCTION accounts.validate_account_mutation() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    pos_booked bigint;
    pos_reserved bigint;
    pos_od_util bigint;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Account % cannot be deleted', OLD.id
            USING ERRCODE = '55000';
    END IF;

    IF NEW.run <> OLD.run
       OR NEW.id <> OLD.id
       OR NEW.reference <> OLD.reference
       OR NEW.branch <> OLD.branch
       OR NEW.book <> OLD.book
       OR NEW.currency <> OLD.currency
       OR NEW.template <> OLD.template
       OR NEW.opened <> OLD.opened
       OR NEW.actor <> OLD.actor
       OR NEW.correlation <> OLD.correlation
       OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'Account identity, branch, book, currency, template, opened date and creation evidence are immutable'
            USING ERRCODE = '55000';
    END IF;

    IF OLD.status = 'CLOSED' THEN
        RAISE EXCEPTION 'Closed account % cannot be modified', OLD.id
            USING ERRCODE = '55000';
    END IF;

    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'Account version must increment monotonically on update'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'CLOSED' AND OLD.status <> 'CLOSED' THEN
        SELECT booked, reserved, overdraft_utilized
        INTO pos_booked, pos_reserved, pos_od_util
        FROM accounts.position
        WHERE run = NEW.run AND account = NEW.id
        FOR UPDATE;

        IF FOUND THEN
            IF pos_booked <> 0 OR pos_reserved <> 0 OR pos_od_util <> 0 THEN
                RAISE EXCEPTION 'Account % cannot close with non-zero position (booked=%, reserved=%, overdraft_utilized=%)',
                    NEW.id, pos_booked, pos_reserved, pos_od_util
                    USING ERRCODE = '23514';
            END IF;
        END IF;

        IF EXISTS (
            SELECT 1 FROM accounts.hold
            WHERE run = NEW.run AND account = NEW.id AND state = 'ACTIVE'
        ) THEN
            RAISE EXCEPTION 'Account % cannot close while active holds exist', NEW.id
                USING ERRCODE = '23514';
        END IF;

        IF EXISTS (
            SELECT 1 FROM controls.case_record
            WHERE run = NEW.run AND subject_ref = NEW.id AND status <> 'CLOSED'
        ) THEN
            RAISE EXCEPTION 'Account % cannot close while unresolved claims or cases exist', NEW.id
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_accounts_account_validate_mutation
    BEFORE UPDATE OR DELETE ON accounts.account
    FOR EACH ROW EXECUTE FUNCTION accounts.validate_account_mutation();

CREATE FUNCTION accounts.validate_party_link_insert() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    acct_status text;
    party_status text;
BEGIN
    SELECT status INTO acct_status
    FROM accounts.account
    WHERE run = NEW.run AND id = NEW.account
    FOR SHARE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Account % not found in run %', NEW.account, NEW.run
            USING ERRCODE = '23503';
    END IF;

    IF acct_status = 'CLOSED' THEN
        RAISE EXCEPTION 'Cannot link party to CLOSED account %', NEW.account
            USING ERRCODE = '55000';
    END IF;

    IF NEW.person IS NOT NULL THEN
        SELECT status INTO party_status
        FROM organization.person
        WHERE run = NEW.run AND id = NEW.person;
        IF NOT FOUND OR party_status <> 'ACTIVE' THEN
            RAISE EXCEPTION 'Linked person % is not ACTIVE in run %', NEW.person, NEW.run
                USING ERRCODE = '23514';
        END IF;
    ELSE
        SELECT status INTO party_status
        FROM organization.company
        WHERE run = NEW.run AND id = NEW.company;
        IF NOT FOUND OR party_status <> 'ACTIVE' THEN
            RAISE EXCEPTION 'Linked company % is not ACTIVE in run %', NEW.company, NEW.run
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_accounts_party_link_before_insert
    BEFORE INSERT ON accounts.party_link
    FOR EACH ROW EXECUTE FUNCTION accounts.validate_party_link_insert();

CREATE FUNCTION accounts.validate_party_link_mutation() RETURNS trigger
LANGUAGE plpgsql AS $fn$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Account party link % cannot be deleted', OLD.id
            USING ERRCODE = '55000';
    END IF;

    IF NEW.run <> OLD.run
       OR NEW.id <> OLD.id
       OR NEW.account <> OLD.account
       OR NEW.person IS DISTINCT FROM OLD.person
       OR NEW.company IS DISTINCT FROM OLD.company
       OR NEW.capacity <> OLD.capacity
       OR NEW.effective <> OLD.effective
       OR NEW.actor <> OLD.actor
       OR NEW.correlation <> OLD.correlation
       OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'Party link identity, party, capacity, effective instant and creation evidence are immutable'
            USING ERRCODE = '55000';
    END IF;

    IF OLD.until IS NOT NULL THEN
        RAISE EXCEPTION 'Ended party link % cannot be modified', OLD.id
            USING ERRCODE = '55000';
    END IF;

    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'Party link version must increment monotonically on update'
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_accounts_party_link_validate_mutation
    BEFORE UPDATE OR DELETE ON accounts.party_link
    FOR EACH ROW EXECUTE FUNCTION accounts.validate_party_link_mutation();

-- Prevent retiring a product template while non-closed accounts still reference it.
CREATE FUNCTION accounts.check_template_retirement() RETURNS trigger
LANGUAGE plpgsql AS $fn$
BEGIN
    IF NEW.status = 'RETIRED' AND OLD.status <> 'RETIRED' THEN
        IF EXISTS (
            SELECT 1 FROM accounts.account
            WHERE run = NEW.run AND template = NEW.id AND status <> 'CLOSED'
        ) THEN
            RAISE EXCEPTION 'Template % cannot be retired while non-closed accounts reference it', NEW.id
                USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_template_version_check_retirement
    BEFORE UPDATE OF status ON products.template_version
    FOR EACH ROW EXECUTE FUNCTION accounts.check_template_retirement();

-- Integrate real composite foreign keys for F2 accounts.position and F3 organization.mandate.
ALTER TABLE accounts.position
    ADD CONSTRAINT fk_accounts_position_account_book
    FOREIGN KEY (run, account, book)
    REFERENCES accounts.account(run, id, book);

ALTER TABLE organization.mandate
    ADD CONSTRAINT fk_organization_mandate_account
    FOREIGN KEY (run, account)
    REFERENCES accounts.account(run, id);
