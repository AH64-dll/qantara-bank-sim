-- I1 Reporting Immutability, Close Adjustment Integrity, and Source Line Provenance Invariants
-- Enforces EG02, EG05, EG06, DATABASE.md reporting-from-entries discipline.

-- 1. Close adjustment invariants:
--    - Dual control required (maker_person <> checker_person) before APPROVED/POSTED.
--    - Posted adjustment journal MUST have kind IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE') and
--      MUST NOT debit or credit customer deposit accounts (2010 or 2020).
CREATE FUNCTION reporting.validate_close_adjustment() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    j_kind text;
    j_book text;
    touches_customer_deposits boolean;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Close adjustment records cannot be deleted'
            USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'UPDATE' AND OLD.status = 'POSTED' THEN
        RAISE EXCEPTION 'Posted close adjustment % is immutable', OLD.id
            USING ERRCODE = '55000';
    END IF;

    IF NEW.status IN ('APPROVED', 'POSTED') THEN
        IF NEW.checker_actor IS NULL OR NEW.checker_person IS NULL THEN
            RAISE EXCEPTION 'Close adjustment % requires independent checker approval before %', NEW.id, NEW.status
                USING ERRCODE = '23514';
        END IF;
        IF NEW.checker_person = NEW.maker_person THEN
            RAISE EXCEPTION 'Close adjustment maker cannot approve own adjustment across any login'
                USING ERRCODE = '23514';
        END IF;
    END IF;

    IF NEW.status = 'POSTED' THEN
        IF NEW.journal IS NULL THEN
            RAISE EXCEPTION 'Posted close adjustment % must reference a posted journal', NEW.id
                USING ERRCODE = '23514';
        END IF;

        SELECT j.kind INTO j_kind
        FROM ledger.journal j
        WHERE j.run = NEW.run AND j.id = NEW.journal;

        IF j_kind NOT IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE') THEN
            RAISE EXCEPTION 'Close adjustment % must link to CLOSE_ADJUSTMENT or YEAR_CLOSE journal (got %)', NEW.id, j_kind
                USING ERRCODE = '23514';
        END IF;

        SELECT EXISTS (
            SELECT 1
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            WHERE l.run = NEW.run AND l.journal = NEW.journal
              AND g.code IN ('2010', '2020')
        ) INTO touches_customer_deposits;

        IF touches_customer_deposits THEN
            RAISE EXCEPTION 'Close adjustment % cannot alter customer deposit liabilities (2010/2020)', NEW.id
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER reporting_close_adjustment_invariants
    BEFORE INSERT OR UPDATE OR DELETE ON reporting.close_adjustment
    FOR EACH ROW EXECUTE FUNCTION reporting.validate_close_adjustment();

-- 2. Immutable reporting snapshot & statement version & report source provenance:
--    - Snapshots are immutable except a single transition published false -> true.
--    - Prior statement versions and report_source rows are strictly append-only.
CREATE FUNCTION reporting.validate_snapshot_immutability() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Reporting snapshot % cannot be deleted', OLD.id
            USING ERRCODE = '55000';
    END IF;

    IF OLD.tb_conv_digest <> NEW.tb_conv_digest
       OR OLD.tb_isl_digest <> NEW.tb_isl_digest
       OR OLD.reciprocal_digest <> NEW.reciprocal_digest
       OR OLD.snapshot_digest <> NEW.snapshot_digest
       OR OLD.cutoff <> NEW.cutoff
       OR OLD.phase <> NEW.phase
       OR OLD.version_no <> NEW.version_no
       OR OLD.as_of_date <> NEW.as_of_date THEN
        RAISE EXCEPTION 'Reporting snapshot % figures and cutoff are immutable; publish a new version instead', OLD.id
            USING ERRCODE = '55000';
    END IF;

    IF OLD.published = true AND NEW.published = false THEN
        RAISE EXCEPTION 'Published reporting snapshot % cannot be unpublished', OLD.id
            USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER reporting_snapshot_immutable
    BEFORE UPDATE OR DELETE ON reporting.snapshot
    FOR EACH ROW EXECUTE FUNCTION reporting.validate_snapshot_immutability();

CREATE FUNCTION reporting.prevent_statement_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Statement versions, report source provenance, and supervisory inspections are immutable'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER reporting_statement_version_immutable
    BEFORE UPDATE OR DELETE ON reporting.statement_version
    FOR EACH ROW EXECUTE FUNCTION reporting.prevent_statement_mutation();

CREATE TRIGGER reporting_report_source_immutable
    BEFORE UPDATE OR DELETE ON reporting.report_source
    FOR EACH ROW EXECUTE FUNCTION reporting.prevent_statement_mutation();

CREATE TRIGGER reporting_supervisory_inspection_immutable
    BEFORE UPDATE OR DELETE ON reporting.supervisory_inspection
    FOR EACH ROW EXECUTE FUNCTION reporting.prevent_statement_mutation();
