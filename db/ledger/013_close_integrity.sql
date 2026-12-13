-- F2 Accounting: Dated close integrity, chronological sealing, full active-book coverage,
-- cutoff immutability and post-seal ledger.close_step immutability.

CREATE FUNCTION ledger.validate_period_close_integrity() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('period-lifecycle:' || NEW.run::text, 0));

    IF TG_OP = 'INSERT' THEN
        IF NEW.state = 'SEALED' THEN
            RAISE EXCEPTION 'Period % cannot be inserted directly as SEALED; roll to CLOSING first', NEW.business_date
                USING ERRCODE = '23514';
        END IF;

        IF EXISTS (
            SELECT 1
            FROM ledger.period existing
            WHERE existing.run = NEW.run
              AND existing.state = 'SEALED'
              AND NEW.business_date < existing.business_date
        ) THEN
            RAISE EXCEPTION 'Cannot insert period % earlier than an already SEALED period', NEW.business_date
                USING ERRCODE = '55000';
        END IF;

        RETURN NEW;
    END IF;

    -- Defer updates on already-SEALED rows to ledger_period_validate_mutation.
    IF OLD.state = 'SEALED' THEN
        RETURN NEW;
    END IF;

    IF OLD.state = 'OPEN' AND NEW.state = 'CLOSING' THEN
        IF EXISTS (
            SELECT 1
            FROM ledger.journal j
            WHERE j.run = NEW.run
              AND j.period = NEW.id
              AND j.kind NOT IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE')
              AND j.posted > NEW.cutoff
        ) THEN
            RAISE EXCEPTION 'Period % cutoff % precedes posted ordinary or reversal journal', NEW.business_date, NEW.cutoff
                USING ERRCODE = '23514';
        END IF;
    END IF;

    IF OLD.state = 'CLOSING' AND NEW.cutoff IS DISTINCT FROM OLD.cutoff THEN
        RAISE EXCEPTION 'Ledger period cutoff is immutable once CLOSING'
            USING ERRCODE = '55000';
    END IF;

    IF OLD.state = 'CLOSING' AND NEW.state = 'SEALED' THEN
        IF NEW.sealed < NEW.cutoff THEN
            RAISE EXCEPTION 'Period % sealed timestamp % cannot precede cutoff %', NEW.business_date, NEW.sealed, NEW.cutoff
                USING ERRCODE = '23514';
        END IF;

        IF EXISTS (
            SELECT 1
            FROM ledger.period earlier
            WHERE earlier.run = NEW.run
              AND earlier.business_date < NEW.business_date
              AND earlier.state <> 'SEALED'
        ) THEN
            RAISE EXCEPTION 'Cannot seal period % while an earlier period is still OPEN or CLOSING', NEW.business_date
                USING ERRCODE = '23514';
        END IF;

        IF EXISTS (
            SELECT 1
            FROM ledger.journal j
            JOIN ledger.period p ON p.run = j.run AND p.id = j.period
            WHERE j.run = NEW.run
              AND p.business_date <= NEW.business_date
              AND j.kind NOT IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE')
              AND (
                  (p.id = NEW.id AND j.posted > NEW.cutoff)
                  OR (p.id <> NEW.id AND (p.cutoff IS NULL OR j.posted > p.cutoff))
              )
        ) THEN
            RAISE EXCEPTION 'Cannot seal period % with post-cutoff non-adjustment journals', NEW.business_date
                USING ERRCODE = '23514';
        END IF;

        IF EXISTS (
            SELECT 1
            FROM ledger.close_step cs
            WHERE cs.run = NEW.run
              AND cs.period = NEW.id
              AND cs.state <> 'COMPLETED'
        ) THEN
            RAISE EXCEPTION 'Cannot seal period % with incomplete close_step records', NEW.business_date
                USING ERRCODE = '23514';
        END IF;

        IF EXISTS (
            WITH active_books AS (
                SELECT DISTINCT g.book
                FROM ledger.gl_account g
                WHERE g.run = NEW.run
                  AND g.active_from <= NEW.business_date
                  AND (g.retired IS NULL OR g.retired >= NEW.business_date)
                UNION
                SELECT DISTINCT l.book
                FROM ledger.line l
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                WHERE l.run = NEW.run
                  AND p.business_date <= NEW.business_date
                UNION
                SELECT DISTINCT cs.book
                FROM ledger.close_step cs
                WHERE cs.run = NEW.run
                  AND cs.period = NEW.id
            ),
            required_steps(step) AS (
                VALUES
                    ('VERIFY_TRIAL_BALANCE'),
                    ('RECONCILE_POSITIONS'),
                    ('RECONCILE_RECIPROCALS'),
                    ('SEAL_DIGEST')
            )
            SELECT 1
            FROM active_books ab
            CROSS JOIN required_steps rs
            WHERE NOT EXISTS (
                SELECT 1
                FROM ledger.close_step cs
                WHERE cs.run = NEW.run
                  AND cs.period = NEW.id
                  AND cs.book = ab.book
                  AND cs.step = rs.step
                  AND cs.state = 'COMPLETED'
                  AND cs.digest IS NOT NULL
            )
        ) THEN
            RAISE EXCEPTION 'Cannot seal period % without completed close steps for all active books', NEW.business_date
                USING ERRCODE = '23514';
        END IF;

        IF NOT EXISTS (
            SELECT 1
            FROM ledger.close_step cs
            WHERE cs.run = NEW.run
              AND cs.period = NEW.id
              AND cs.step = 'SEAL_DIGEST'
              AND cs.state = 'COMPLETED'
              AND cs.digest IS NOT NULL
        ) THEN
            RAISE EXCEPTION 'Cannot seal period % without completed close steps', NEW.business_date
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_period_close_integrity
    BEFORE INSERT OR UPDATE ON ledger.period
    FOR EACH ROW EXECUTE FUNCTION ledger.validate_period_close_integrity();

CREATE FUNCTION ledger.validate_close_step_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    target_run uuid;
    target_period uuid;
    p_state text;
BEGIN
    IF TG_OP = 'DELETE' THEN
        target_run := OLD.run;
        target_period := OLD.period;
    ELSE
        target_run := NEW.run;
        target_period := NEW.period;
    END IF;

    SELECT state INTO p_state
    FROM ledger.period
    WHERE run = target_run AND id = target_period
    FOR SHARE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown period % in run %', target_period, target_run
            USING ERRCODE = '23503';
    END IF;

    IF TG_OP = 'DELETE' THEN
        IF p_state = 'SEALED' THEN
            RAISE EXCEPTION 'Cannot delete close_step for SEALED period %', target_period
                USING ERRCODE = '55000';
        END IF;
        RAISE EXCEPTION 'Ledger close_step cannot be deleted'
            USING ERRCODE = '55000';
    END IF;

    IF p_state = 'SEALED' THEN
        RAISE EXCEPTION 'Cannot modify or add close_step for SEALED period %', target_period
            USING ERRCODE = '55000';
    END IF;

    IF p_state = 'OPEN' THEN
        RAISE EXCEPTION 'Cannot record close_step for OPEN period %; roll to CLOSING first', target_period
            USING ERRCODE = '23514';
    END IF;

    IF TG_OP = 'UPDATE' THEN
        IF NEW.run <> OLD.run
           OR NEW.id <> OLD.id
           OR NEW.period <> OLD.period
           OR NEW.book <> OLD.book
           OR NEW.step <> OLD.step THEN
            RAISE EXCEPTION 'Ledger close_step identity is immutable'
                USING ERRCODE = '55000';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_close_step_validate_mutation
    BEFORE INSERT OR UPDATE OR DELETE ON ledger.close_step
    FOR EACH ROW EXECUTE FUNCTION ledger.validate_close_step_mutation();
