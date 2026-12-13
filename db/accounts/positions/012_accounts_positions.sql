-- F2 Accounting: Account positions and holds.
-- Owned by Accounting (db/accounts/positions/). Depends only on F1 integration.run(id uuid).
-- D1 adds accounts.account and payments.instruction later and links composite foreign keys.

CREATE SCHEMA IF NOT EXISTS accounts;

CREATE TABLE accounts.position (
    run uuid NOT NULL REFERENCES integration.run(id),
    account uuid NOT NULL,
    book text NOT NULL DEFAULT 'CONV' CHECK (book IN ('CONV', 'ISL')),
    currency text NOT NULL DEFAULT 'EGP' CHECK (currency = 'EGP'),
    booked bigint NOT NULL DEFAULT 0 CHECK (booked >= 0),
    reserved bigint NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    overdraft_limit bigint NOT NULL DEFAULT 0 CHECK (overdraft_limit >= 0),
    overdraft_utilized bigint NOT NULL DEFAULT 0 CHECK (overdraft_utilized >= 0),
    facility uuid,
    last_seq integer NOT NULL DEFAULT 0 CHECK (last_seq >= 0),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, account),
    CHECK (overdraft_limit = 0 OR facility IS NOT NULL),
    CHECK (book = 'CONV' OR overdraft_limit = 0),
    CHECK (overdraft_utilized <= overdraft_limit),
    CHECK (booked::numeric - reserved::numeric + (overdraft_limit::numeric - overdraft_utilized::numeric) >= 0)
);

CREATE INDEX accounts_position_facility_idx ON accounts.position (run, facility) WHERE facility IS NOT NULL;

CREATE TABLE accounts.hold (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    account uuid NOT NULL,
    instruction uuid NOT NULL,
    original bigint NOT NULL CHECK (original > 0),
    captured bigint NOT NULL DEFAULT 0 CHECK (captured >= 0),
    released bigint NOT NULL DEFAULT 0 CHECK (released >= 0),
    expires timestamptz NOT NULL,
    state text NOT NULL CHECK (state IN ('ACTIVE', 'CAPTURED', 'RELEASED', 'EXPIRED')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, account, instruction),
    FOREIGN KEY (run, account) REFERENCES accounts.position(run, account),
    CHECK (captured + released <= original),
    CHECK (
        (state = 'ACTIVE' AND captured + released < original)
        OR (state = 'CAPTURED' AND captured > 0 AND captured + released = original)
        OR (state = 'RELEASED' AND released > 0 AND captured + released = original)
        OR (state = 'EXPIRED' AND released > 0 AND captured + released = original)
    )
);

CREATE INDEX accounts_hold_state_expires_idx ON accounts.hold (run, state, expires);
CREATE INDEX accounts_hold_open_account_expires_idx ON accounts.hold (run, account, expires) WHERE state = 'ACTIVE';

CREATE FUNCTION accounts.validate_position_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Account position cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF NEW.book <> OLD.book OR NEW.currency <> OLD.currency THEN
        RAISE EXCEPTION 'Account position book and currency are immutable' USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER accounts_position_validate_mutation
    BEFORE UPDATE OR DELETE ON accounts.position
    FOR EACH ROW EXECUTE FUNCTION accounts.validate_position_mutation();

CREATE FUNCTION accounts.validate_hold_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Account hold cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF NEW.account <> OLD.account OR NEW.instruction <> OLD.instruction OR NEW.original <> OLD.original THEN
        RAISE EXCEPTION 'Account hold identity and original amount are immutable' USING ERRCODE = '55000';
    END IF;

    IF OLD.state <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Terminal hold in state % cannot transition', OLD.state USING ERRCODE = '55000';
    END IF;

    IF NEW.captured < OLD.captured OR NEW.released < OLD.released THEN
        RAISE EXCEPTION 'Hold captured and released amounts are monotonic' USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER accounts_hold_validate_mutation
    BEFORE UPDATE OR DELETE ON accounts.hold
    FOR EACH ROW EXECUTE FUNCTION accounts.validate_hold_mutation();
