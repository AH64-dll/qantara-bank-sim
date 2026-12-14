-- D1 Payments Integrity (ORG-1 / EG04, EG07, EG09):
-- 1. Race-safe database guards rejecting ledger.line, accounts.position, and accounts.hold writes
--    against CLOSED accounts (serialized via FOR SHARE on accounts.account).
-- 2. Immutability guard preventing payments.instruction.posted_journal from being overwritten once set.
-- 3. Durable append-only payments.hold_capture registry for stable domain capture IDs independent of
--    requestKey, preserving all capture journal and reciprocal-pair links across partial captures.

CREATE FUNCTION payments.guard_closed_account_write() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    acct_status text;
    acct_closed date;
BEGIN
    IF NEW.account IS NULL THEN
        RETURN NEW;
    END IF;

    SELECT a.status, a.closed
    INTO acct_status, acct_closed
    FROM accounts.account a
    WHERE a.run = NEW.run AND a.id = NEW.account
    FOR SHARE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Account % not found in run %', NEW.account, NEW.run
            USING ERRCODE = '23503';
    END IF;

    IF acct_status = 'CLOSED' OR acct_closed IS NOT NULL THEN
        RAISE EXCEPTION 'Cannot write %.% for CLOSED account %', TG_TABLE_SCHEMA, TG_TABLE_NAME, NEW.account
            USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_ledger_line_guard_closed_account
    BEFORE INSERT ON ledger.line
    FOR EACH ROW
    WHEN (NEW.account IS NOT NULL)
    EXECUTE FUNCTION payments.guard_closed_account_write();

CREATE TRIGGER trg_accounts_position_guard_closed_account
    BEFORE INSERT OR UPDATE ON accounts.position
    FOR EACH ROW
    EXECUTE FUNCTION payments.guard_closed_account_write();

CREATE TRIGGER trg_accounts_hold_guard_closed_account
    BEFORE INSERT OR UPDATE ON accounts.hold
    FOR EACH ROW
    EXECUTE FUNCTION payments.guard_closed_account_write();

CREATE FUNCTION payments.guard_instruction_posted_journal() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.posted_journal IS NOT NULL AND NEW.posted_journal IS DISTINCT FROM OLD.posted_journal THEN
        RAISE EXCEPTION 'Payment instruction % posted_journal is immutable once set', OLD.id
            USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_instruction_guard_posted_journal
    BEFORE UPDATE ON payments.instruction
    FOR EACH ROW
    EXECUTE FUNCTION payments.guard_instruction_posted_journal();

CREATE TABLE payments.hold_capture (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    instruction uuid NOT NULL,
    hold uuid NOT NULL,
    capture_id text CHECK (capture_id IS NULL OR btrim(capture_id) <> ''),
    request_hash text NOT NULL CHECK (request_hash ~ '^[a-f0-9]{64}$'),
    credit_account uuid NOT NULL,
    amount bigint NOT NULL CHECK (amount > 0),
    release_remainder boolean NOT NULL,
    journal uuid NOT NULL,
    reciprocal_pair uuid,
    captured_total bigint NOT NULL CHECK (captured_total > 0),
    remaining_after bigint NOT NULL CHECK (remaining_after >= 0),
    hold_state text NOT NULL CHECK (hold_state IN ('ACTIVE', 'CAPTURED')),
    instruction_state text NOT NULL CHECK (instruction_state IN ('APPROVED', 'POSTED', 'PARTIAL')),
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, journal),
    FOREIGN KEY (run, instruction) REFERENCES payments.instruction(run, id),
    FOREIGN KEY (run, hold) REFERENCES accounts.hold(run, id),
    FOREIGN KEY (run, credit_account) REFERENCES accounts.account(run, id),
    FOREIGN KEY (run, journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, reciprocal_pair) REFERENCES ledger.reciprocal_pair(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE UNIQUE INDEX payments_hold_capture_domain_id_uq
    ON payments.hold_capture (run, hold, capture_id)
    WHERE capture_id IS NOT NULL;

CREATE INDEX payments_hold_capture_instruction_idx
    ON payments.hold_capture (run, instruction, created_at, id);

CREATE INDEX payments_hold_capture_credit_account_idx
    ON payments.hold_capture (run, credit_account);

CREATE FUNCTION payments.validate_hold_capture_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    inst_kind text;
    hold_inst uuid;
    hold_acct uuid;
    rev_source uuid;
BEGIN
    SELECT i.kind INTO inst_kind
    FROM payments.instruction i
    WHERE i.run = NEW.run AND i.id = NEW.instruction;

    IF NOT FOUND OR inst_kind <> 'HOLD' THEN
        RAISE EXCEPTION 'Hold capture instruction % must exist with kind HOLD', NEW.instruction
            USING ERRCODE = '23514';
    END IF;

    SELECT h.instruction, h.account INTO hold_inst, hold_acct
    FROM accounts.hold h
    WHERE h.run = NEW.run AND h.id = NEW.hold;

    IF NOT FOUND OR hold_inst <> NEW.instruction THEN
        RAISE EXCEPTION 'Hold % does not belong to instruction %', NEW.hold, NEW.instruction
            USING ERRCODE = '23514';
    END IF;

    SELECT r.source INTO rev_source
    FROM payments.instruction_revision r
    WHERE r.run = NEW.run AND r.instruction = NEW.instruction AND r.revision = 1;

    IF rev_source IS NULL OR rev_source <> hold_acct THEN
        RAISE EXCEPTION 'Hold % account % does not match hold instruction % source account',
            NEW.hold, hold_acct, NEW.instruction
            USING ERRCODE = '23514';
    END IF;

    IF NEW.credit_account = hold_acct THEN
        RAISE EXCEPTION 'Hold capture credit account cannot equal held source account %', hold_acct
            USING ERRCODE = '23514';
    END IF;

    IF NEW.capture_id IS NULL THEN
        IF NEW.hold_state = 'ACTIVE' OR NEW.remaining_after > 0 THEN
            RAISE EXCEPTION 'Partial hold capture requires a non-null domain capture_id'
                USING ERRCODE = '23514';
        END IF;
        IF EXISTS (
            SELECT 1 FROM payments.hold_capture c
            WHERE c.run = NEW.run AND c.hold = NEW.hold
        ) THEN
            RAISE EXCEPTION 'Subsequent capture on hold % requires a non-null domain capture_id', NEW.hold
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_hold_capture_before_insert
    BEFORE INSERT ON payments.hold_capture
    FOR EACH ROW
    EXECUTE FUNCTION payments.validate_hold_capture_insert();

CREATE TRIGGER payments_hold_capture_immutable
    BEFORE UPDATE OR DELETE ON payments.hold_capture
    FOR EACH ROW
    EXECUTE FUNCTION payments.reject_mutation();
