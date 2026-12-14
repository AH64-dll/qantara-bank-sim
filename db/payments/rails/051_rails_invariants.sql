-- P1 Operations: Database-enforced invariants for cards, ATM sessions,
-- peer settlement, peer statement lines, return lineage, and scheduled bills.
-- Owned by Operations (db/payments/rails/).

CREATE TRIGGER payments_card_operation_immutable
    BEFORE UPDATE OR DELETE ON payments.card_operation
    FOR EACH ROW EXECUTE FUNCTION payments.reject_mutation();

CREATE FUNCTION payments.validate_instrument_write() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Card instrument cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'UPDATE' THEN
        IF NEW.synthetic_token <> OLD.synthetic_token
           OR NEW.account <> OLD.account
           OR NEW.book <> OLD.book
           OR NEW.kind <> OLD.kind THEN
            RAISE EXCEPTION 'Card instrument identity fields are immutable' USING ERRCODE = '55000';
        END IF;

        IF OLD.status IN ('EXPIRED', 'CLOSED') AND NEW.status <> OLD.status THEN
            RAISE EXCEPTION 'Terminal card status % cannot transition to %', OLD.status, NEW.status
                USING ERRCODE = '55000';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_instrument_validate_write
    BEFORE INSERT OR UPDATE OR DELETE ON payments.instrument
    FOR EACH ROW EXECUTE FUNCTION payments.validate_instrument_write();

CREATE FUNCTION payments.validate_card_auth_write() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    inst_status text;
    inst_expiry date;
    inst_limit bigint;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Card authorization cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'INSERT' THEN
        SELECT status, expiry, spend_limit
        INTO inst_status, inst_expiry, inst_limit
        FROM payments.instrument
        WHERE run = NEW.run AND id = NEW.instrument
        FOR SHARE;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Card instrument % not found in run %', NEW.instrument, NEW.run
                USING ERRCODE = '23503';
        END IF;

        IF inst_status <> 'ACTIVE' THEN
            RAISE EXCEPTION 'Card instrument % is % and cannot authorize new spending', NEW.instrument, inst_status
                USING ERRCODE = '55000';
        END IF;

        IF NEW.authorized_amount > inst_limit THEN
            RAISE EXCEPTION 'Authorization % exceeds card spend limit %', NEW.authorized_amount, inst_limit
                USING ERRCODE = '23514';
        END IF;

        RETURN NEW;
    END IF;

    IF NEW.instrument <> OLD.instrument
       OR NEW.account <> OLD.account
       OR NEW.book <> OLD.book
       OR NEW.instruction <> OLD.instruction
       OR NEW.hold <> OLD.hold
       OR NEW.authorized_amount <> OLD.authorized_amount
       OR NEW.auth_code <> OLD.auth_code THEN
        RAISE EXCEPTION 'Card authorization immutable fields cannot be modified' USING ERRCODE = '55000';
    END IF;

    IF NEW.captured_amount < OLD.captured_amount
       OR NEW.released_amount < OLD.released_amount
       OR NEW.settled_amount < OLD.settled_amount
       OR NEW.reversed_amount < OLD.reversed_amount
       OR NEW.refunded_amount < OLD.refunded_amount THEN
        RAISE EXCEPTION 'Card authorization cumulative counters cannot decrease' USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_card_authorization_validate_write
    BEFORE INSERT OR UPDATE OR DELETE ON payments.card_authorization
    FOR EACH ROW EXECUTE FUNCTION payments.validate_card_auth_write();

CREATE FUNCTION payments.validate_atm_session_write() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    unit_kind text;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'ATM session cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'INSERT' THEN
        SELECT kind INTO unit_kind
        FROM payments.cash_unit
        WHERE run = NEW.run AND id = NEW.cash_unit;

        IF NOT FOUND OR unit_kind <> 'ATM' THEN
            RAISE EXCEPTION 'ATM session cash_unit % must have kind ATM', NEW.cash_unit
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF NEW.cash_unit <> OLD.cash_unit
       OR NEW.branch <> OLD.branch
       OR NEW.book <> OLD.book
       OR NEW.account <> OLD.account
       OR NEW.instruction <> OLD.instruction
       OR NEW.hold <> OLD.hold
       OR NEW.terminal_ref <> OLD.terminal_ref
       OR NEW.amount <> OLD.amount THEN
        RAISE EXCEPTION 'ATM session identity fields are immutable' USING ERRCODE = '55000';
    END IF;

    IF OLD.state IN ('DISPENSED', 'RELEASED', 'RESOLVED_DISPENSED', 'RESOLVED_RELEASED') THEN
        RAISE EXCEPTION 'Terminal ATM session in state % cannot be modified', OLD.state
            USING ERRCODE = '55000';
    END IF;

    IF OLD.state = 'RESERVED' AND NEW.state NOT IN ('DISPENSED', 'RELEASED', 'AMBIGUOUS_PENDING') THEN
        RAISE EXCEPTION 'Illegal ATM transition: RESERVED -> %', NEW.state USING ERRCODE = '23514';
    END IF;

    IF OLD.state = 'AMBIGUOUS_PENDING' AND NEW.state NOT IN ('RESOLVED_DISPENSED', 'RESOLVED_RELEASED') THEN
        RAISE EXCEPTION 'Illegal ATM transition: AMBIGUOUS_PENDING -> %', NEW.state USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_atm_session_validate_write
    BEFORE INSERT OR UPDATE OR DELETE ON payments.atm_session
    FOR EACH ROW EXECUTE FUNCTION payments.validate_atm_session_write();

CREATE FUNCTION payments.validate_settlement_attempt_write() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Settlement attempt cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'INSERT' THEN
        RETURN NEW;
    END IF;

    IF NEW.instruction <> OLD.instruction
       OR NEW.rail <> OLD.rail
       OR NEW.direction <> OLD.direction
       OR NEW.book <> OLD.book
       OR NEW.branch <> OLD.branch
       OR NEW.account <> OLD.account
       OR NEW.amount <> OLD.amount
       OR NEW.currency <> OLD.currency
       OR NEW.adapter <> OLD.adapter
       OR NEW.peer_code <> OLD.peer_code
       OR NEW.external_ref <> OLD.external_ref
       OR NEW.value_date <> OLD.value_date
       OR NEW.clearing_journal <> OLD.clearing_journal THEN
        RAISE EXCEPTION 'Settlement attempt immutable fields cannot be changed' USING ERRCODE = '55000';
    END IF;

    IF OLD.state IN ('SETTLED', 'REJECTED') THEN
        RAISE EXCEPTION 'Terminal settlement attempt in state % cannot be modified', OLD.state
            USING ERRCODE = '55000';
    END IF;

    IF OLD.state = 'ACCEPTED' AND NEW.state NOT IN ('PENDING', 'CONFIRMED', 'SETTLED', 'REJECTED') THEN
        RAISE EXCEPTION 'Illegal settlement transition: ACCEPTED -> %', NEW.state USING ERRCODE = '23514';
    END IF;

    IF OLD.state = 'PENDING' AND NEW.state NOT IN ('CONFIRMED', 'SETTLED', 'REJECTED') THEN
        RAISE EXCEPTION 'Illegal settlement transition: PENDING -> %', NEW.state USING ERRCODE = '23514';
    END IF;

    IF OLD.state = 'CONFIRMED' AND NEW.state NOT IN ('SETTLED', 'REJECTED') THEN
        RAISE EXCEPTION 'Illegal settlement transition: CONFIRMED -> %', NEW.state USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_settlement_attempt_validate_write
    BEFORE INSERT OR UPDATE OR DELETE ON payments.settlement_attempt
    FOR EACH ROW EXECUTE FUNCTION payments.validate_settlement_attempt_write();

CREATE FUNCTION payments.validate_return_parent_instruction() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    parent_kind text;
    parent_state text;
BEGIN
    IF NEW.kind = 'RETURN' THEN
        SELECT i.kind, i.state INTO parent_kind, parent_state
        FROM payments.instruction i
        WHERE i.run = NEW.run AND i.id = NEW.parent;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Return parent instruction % not found in run %', NEW.parent, NEW.run
                USING ERRCODE = '23503';
        END IF;

        IF parent_kind <> 'EXTERNAL_PAYMENT' THEN
            RAISE EXCEPTION 'Return parent instruction % must have kind EXTERNAL_PAYMENT', NEW.parent
                USING ERRCODE = '23514';
        END IF;

        IF parent_state <> 'SETTLED' THEN
            RAISE EXCEPTION 'Return parent instruction % must be SETTLED (state=%)', NEW.parent, parent_state
                USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_instruction_validate_return_parent
    BEFORE INSERT ON payments.instruction
    FOR EACH ROW
    WHEN (NEW.kind = 'RETURN')
    EXECUTE FUNCTION payments.validate_return_parent_instruction();

CREATE FUNCTION payments.validate_peer_item_write() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    att record;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Peer statement item cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'UPDATE' THEN
        IF NEW.adapter <> OLD.adapter
           OR NEW.peer_code <> OLD.peer_code
           OR NEW.statement_ref <> OLD.statement_ref
           OR NEW.cutoff_date <> OLD.cutoff_date
           OR NEW.seq <> OLD.seq
           OR NEW.external_ref <> OLD.external_ref
           OR NEW.peer_ref <> OLD.peer_ref
           OR NEW.book <> OLD.book
           OR NEW.currency <> OLD.currency
           OR NEW.amount <> OLD.amount
           OR NEW.direction <> OLD.direction
           OR NEW.statement_digest <> OLD.statement_digest THEN
            RAISE EXCEPTION 'Peer statement line fields are immutable' USING ERRCODE = '55000';
        END IF;

        IF OLD.matched IS NOT NULL AND NEW.matched IS DISTINCT FROM OLD.matched THEN
            RAISE EXCEPTION 'Peer statement match link cannot be overwritten once matched'
                USING ERRCODE = '55000';
        END IF;
    END IF;

    IF NEW.matched IS NOT NULL THEN
        SELECT adapter, peer_code, external_ref, book, currency, amount, direction
        INTO att
        FROM payments.settlement_attempt
        WHERE run = NEW.run AND id = NEW.matched;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Matched settlement attempt % not found', NEW.matched USING ERRCODE = '23503';
        END IF;

        IF att.adapter <> NEW.adapter
           OR att.peer_code <> NEW.peer_code
           OR att.external_ref <> NEW.external_ref
           OR att.book <> NEW.book
           OR att.currency <> NEW.currency
           OR att.amount <> NEW.amount
           OR att.direction <> NEW.direction THEN
            RAISE EXCEPTION 'Peer item % does not match settlement attempt % economic fields', NEW.id, NEW.matched
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_peer_item_validate_write
    BEFORE INSERT OR UPDATE OR DELETE ON payments.peer_item
    FOR EACH ROW EXECUTE FUNCTION payments.validate_peer_item_write();

CREATE FUNCTION payments.validate_schedule_occurrence_write() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Schedule occurrence cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'UPDATE' THEN
        IF NEW.schedule <> OLD.schedule OR NEW.scheduled_date <> OLD.scheduled_date THEN
            RAISE EXCEPTION 'Schedule occurrence identity is immutable' USING ERRCODE = '55000';
        END IF;

        IF OLD.state IN ('POSTED', 'SETTLED', 'CANCELLED') THEN
            IF OLD.state = 'POSTED' AND NEW.state = 'SETTLED' THEN
                RETURN NEW;
            END IF;
            RAISE EXCEPTION 'Terminal schedule occurrence in state % cannot transition to %', OLD.state, NEW.state
                USING ERRCODE = '55000';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_schedule_occurrence_validate_write
    BEFORE INSERT OR UPDATE OR DELETE ON payments.schedule_occurrence
    FOR EACH ROW EXECUTE FUNCTION payments.validate_schedule_occurrence_write();
