-- D1 Payments: Database-enforced payment invariants (immutability, scoped initiating party
-- validation, legal state transitions, sequential revisions, payroll manifest total check,
-- cash unit/count immutability and no self-review).

CREATE FUNCTION payments.reject_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Payment record in %.% is immutable', TG_TABLE_SCHEMA, TG_TABLE_NAME
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER payments_instruction_revision_immutable
    BEFORE UPDATE OR DELETE ON payments.instruction_revision
    FOR EACH ROW EXECUTE FUNCTION payments.reject_mutation();

CREATE TRIGGER payments_transition_append_only
    BEFORE UPDATE OR DELETE ON payments.transition
    FOR EACH ROW EXECUTE FUNCTION payments.reject_mutation();

CREATE FUNCTION payments.validate_cash_unit_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Cash unit cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF NEW.branch <> OLD.branch OR NEW.kind <> OLD.kind
       OR NEW.code <> OLD.code OR NEW.book <> OLD.book THEN
        RAISE EXCEPTION 'Cash unit identity (branch, kind, code, book) is immutable'
            USING ERRCODE = '55000';
    END IF;

    IF NEW.balance < 0 THEN
        RAISE EXCEPTION 'Cash unit balance cannot be negative' USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_cash_unit_validate_mutation
    BEFORE UPDATE OR DELETE ON payments.cash_unit
    FOR EACH ROW EXECUTE FUNCTION payments.validate_cash_unit_mutation();

CREATE FUNCTION payments.validate_cash_count_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Cash count record cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF NEW.unit <> OLD.unit OR NEW.business_date <> OLD.business_date
       OR NEW.attempt <> OLD.attempt OR NEW.expected <> OLD.expected
       OR NEW.counted <> OLD.counted OR NEW.variance <> OLD.variance
       OR NEW.counter <> OLD.counter THEN
        RAISE EXCEPTION 'Cash count measurement fields are immutable' USING ERRCODE = '55000';
    END IF;

    IF OLD.status = 'REVIEWED' THEN
        RAISE EXCEPTION 'Reviewed cash count cannot be modified' USING ERRCODE = '55000';
    END IF;

    IF NEW.reviewer IS NOT NULL AND NEW.reviewer = NEW.counter THEN
        RAISE EXCEPTION 'Cash count reviewer must be distinct from counter' USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_cash_count_validate_mutation
    BEFORE UPDATE OR DELETE ON payments.cash_count
    FOR EACH ROW EXECUTE FUNCTION payments.validate_cash_count_mutation();

CREATE FUNCTION payments.validate_instruction_write() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    party_exists boolean;
    parent_state text;
    parent_kind text;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Payment instruction cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'INSERT' THEN
        IF NEW.initiating_party_kind = 'PERSON' THEN
            SELECT EXISTS (
                SELECT 1 FROM organization.person p
                WHERE p.run = NEW.run AND p.id = NEW.initiating_party
            ) INTO party_exists;
        ELSE
            SELECT EXISTS (
                SELECT 1 FROM organization.company c
                WHERE c.run = NEW.run AND c.id = NEW.initiating_party
            ) INTO party_exists;
        END IF;

        IF NOT party_exists THEN
            RAISE EXCEPTION 'Initiating party % (%) does not exist in run %',
                NEW.initiating_party, NEW.initiating_party_kind, NEW.run
                USING ERRCODE = '23503';
        END IF;

        IF NEW.kind = 'REVERSAL' THEN
            SELECT i.state, i.kind INTO parent_state, parent_kind
            FROM payments.instruction i
            WHERE i.run = NEW.run AND i.id = NEW.parent;

            IF NOT FOUND THEN
                RAISE EXCEPTION 'Reversal parent instruction % not found in run %', NEW.parent, NEW.run
                    USING ERRCODE = '23503';
            END IF;
            IF parent_kind = 'REVERSAL' THEN
                RAISE EXCEPTION 'Cannot reverse a reversal instruction %', NEW.parent
                    USING ERRCODE = '23514';
            END IF;
            IF parent_state NOT IN ('POSTED', 'PARTIAL', 'SETTLED') THEN
                RAISE EXCEPTION 'Reversal parent instruction % is not posted (state=%)', NEW.parent, parent_state
                    USING ERRCODE = '23514';
            END IF;
        END IF;

        RETURN NEW;
    END IF;

    -- UPDATE checks
    IF NEW.kind <> OLD.kind
       OR NEW.initiating_party <> OLD.initiating_party
       OR NEW.initiating_party_kind <> OLD.initiating_party_kind
       OR NEW.client_instruction_id <> OLD.client_instruction_id
       OR NEW.creation_hash <> OLD.creation_hash
       OR NEW.maker <> OLD.maker
       OR NEW.parent IS DISTINCT FROM OLD.parent THEN
        RAISE EXCEPTION 'Payment instruction identity fields are immutable' USING ERRCODE = '55000';
    END IF;

    IF OLD.state IN ('POSTED', 'PARTIAL', 'REJECTED', 'CANCELLED', 'SETTLED', 'FAILED') THEN
        RAISE EXCEPTION 'Terminal payment instruction in state % cannot be modified', OLD.state
            USING ERRCODE = '55000';
    END IF;

    IF NEW.current_revision < OLD.current_revision THEN
        RAISE EXCEPTION 'Instruction current_revision cannot decrease (% -> %)', OLD.current_revision, NEW.current_revision
            USING ERRCODE = '23514';
    END IF;

    IF NEW.current_revision > OLD.current_revision AND OLD.state NOT IN ('DRAFT', 'PENDING_APPROVAL') THEN
        RAISE EXCEPTION 'Cannot create new revision in state %', OLD.state
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_instruction_validate_write
    BEFORE INSERT OR UPDATE OR DELETE ON payments.instruction
    FOR EACH ROW EXECUTE FUNCTION payments.validate_instruction_write();

CREATE FUNCTION payments.validate_revision_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    inst_state text;
    prior_exists boolean;
BEGIN
    SELECT state INTO inst_state
    FROM payments.instruction
    WHERE run = NEW.run AND id = NEW.instruction;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Instruction % not found in run %', NEW.instruction, NEW.run
            USING ERRCODE = '23503';
    END IF;

    IF inst_state IN ('POSTED', 'PARTIAL', 'REJECTED', 'CANCELLED', 'SETTLED', 'FAILED') THEN
        RAISE EXCEPTION 'Cannot append revision to terminal instruction % (state=%)', NEW.instruction, inst_state
            USING ERRCODE = '55000';
    END IF;

    IF NEW.revision > 1 THEN
        SELECT EXISTS (
            SELECT 1 FROM payments.instruction_revision r
            WHERE r.run = NEW.run AND r.instruction = NEW.instruction AND r.revision = NEW.revision - 1
        ) INTO prior_exists;
        IF NOT prior_exists THEN
            RAISE EXCEPTION 'Revision % for instruction % requires prior revision %',
                NEW.revision, NEW.instruction, NEW.revision - 1
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_instruction_revision_before_insert
    BEFORE INSERT ON payments.instruction_revision
    FOR EACH ROW EXECUTE FUNCTION payments.validate_revision_insert();

CREATE FUNCTION payments.validate_payroll_item_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Payroll item cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF NEW.revision <> OLD.revision
       OR NEW.item_key <> OLD.item_key
       OR NEW.destination <> OLD.destination
       OR NEW.amount <> OLD.amount THEN
        RAISE EXCEPTION 'Payroll item manifest fields are immutable' USING ERRCODE = '55000';
    END IF;

    IF OLD.state IN ('POSTED', 'REJECTED', 'CANCELLED') THEN
        RAISE EXCEPTION 'Terminal payroll item in state % cannot transition', OLD.state
            USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_payroll_item_validate_mutation
    BEFORE UPDATE OR DELETE ON payments.payroll_item
    FOR EACH ROW EXECUTE FUNCTION payments.validate_payroll_item_mutation();

CREATE FUNCTION payments.verify_payroll_manifest_at_commit() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    inst_kind text;
    item_count integer;
    item_sum numeric;
BEGIN
    SELECT kind INTO inst_kind
    FROM payments.instruction
    WHERE run = NEW.run AND id = NEW.instruction;

    IF inst_kind = 'PAYROLL' THEN
        SELECT count(*), COALESCE(SUM(amount::numeric), 0)
        INTO item_count, item_sum
        FROM payments.payroll_item
        WHERE run = NEW.run AND revision = NEW.id;

        IF item_count < 1 THEN
            RAISE EXCEPTION 'Payroll revision % must contain at least one item', NEW.id
                USING ERRCODE = '23514';
        END IF;

        IF item_sum <> NEW.total::numeric THEN
            RAISE EXCEPTION 'Payroll revision % manifest sum % does not match revision total %',
                NEW.id, item_sum, NEW.total
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER payments_payroll_manifest_verify_commit
    AFTER INSERT ON payments.instruction_revision
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION payments.verify_payroll_manifest_at_commit();

CREATE FUNCTION payments.validate_transition_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    prior_next text;
    legal boolean := false;
BEGIN
    IF NEW.seq = 1 THEN
        IF NEW.previous IS NOT NULL THEN
            RAISE EXCEPTION 'Initial transition (seq=1) must have NULL previous state'
                USING ERRCODE = '23514';
        END IF;
        legal := NEW.next IN ('DRAFT', 'PENDING_APPROVAL', 'APPROVED', 'POSTED');
    ELSE
        SELECT t.next INTO prior_next
        FROM payments.transition t
        WHERE t.run = NEW.run AND t.instruction = NEW.instruction AND t.seq = NEW.seq - 1;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Transition seq % for instruction % missing predecessor seq %',
                NEW.seq, NEW.instruction, NEW.seq - 1
                USING ERRCODE = '23514';
        END IF;

        IF NEW.previous IS DISTINCT FROM prior_next THEN
            RAISE EXCEPTION 'Transition previous state % does not match prior state %',
                NEW.previous, prior_next
                USING ERRCODE = '23514';
        END IF;

        legal := CASE NEW.previous
            WHEN 'DRAFT' THEN NEW.next IN ('PENDING_APPROVAL', 'APPROVED', 'POSTED', 'CANCELLED')
            WHEN 'PENDING_APPROVAL' THEN NEW.next IN ('PENDING_APPROVAL', 'APPROVED', 'POSTED', 'PARTIAL', 'REJECTED', 'CANCELLED')
            WHEN 'APPROVED' THEN NEW.next IN ('APPROVED', 'POSTED', 'PARTIAL', 'CANCELLED', 'RECONCILIATION_PENDING', 'FAILED')
            WHEN 'RECONCILIATION_PENDING' THEN NEW.next IN ('SETTLED', 'POSTED', 'FAILED')
            ELSE false
        END;
    END IF;

    IF NOT legal THEN
        RAISE EXCEPTION 'Illegal payment state transition: % -> %', COALESCE(NEW.previous, 'NULL'), NEW.next
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_transition_before_insert
    BEFORE INSERT ON payments.transition
    FOR EACH ROW EXECUTE FUNCTION payments.validate_transition_insert();
