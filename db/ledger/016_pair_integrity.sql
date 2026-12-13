-- F2 Accounting (EG02/EG06 ORG-1): Additive reciprocal pair single-use and detail integrity.
-- Composes with 010_ledger.sql, 011_ledger_invariants.sql, 014_effect_integrity.sql and 015_pair_lifecycle.sql.

CREATE FUNCTION ledger.guard_line_detail_pair_gl() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    line_gl_code text;
BEGIN
    IF NEW.pair IS NOT NULL THEN
        SELECT g.code
        INTO line_gl_code
        FROM ledger.line l
        JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
        WHERE l.run = NEW.run AND l.journal = NEW.journal AND l.seq = NEW.seq;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Unknown ledger line (%, %, %) for reciprocal pair detail',
                NEW.run, NEW.journal, NEW.seq
                USING ERRCODE = '23503';
        END IF;

        IF line_gl_code NOT IN ('1120', '2120') THEN
            RAISE EXCEPTION 'Reciprocal pair detail is only permitted on GL 1120 or 2120 (found GL %)',
                line_gl_code
                USING ERRCODE = '23514';
        END IF;

        IF EXISTS (
            SELECT 1
            FROM ledger.line_detail d
            WHERE d.run = NEW.run
              AND d.journal = NEW.journal
              AND d.seq = NEW.seq
              AND d.pair IS NOT NULL
        ) THEN
            RAISE EXCEPTION 'Reciprocal pair detail may appear at most once per line (journal %, seq %)',
                NEW.journal, NEW.seq
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_line_detail_pair_gl_guard
    BEFORE INSERT ON ledger.line_detail
    FOR EACH ROW EXECUTE FUNCTION ledger.guard_line_detail_pair_gl();

CREATE FUNCTION ledger.guard_terminal_pair_immutable() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.state <> 'OPEN' AND NEW.state = OLD.state THEN
        RAISE EXCEPTION 'Terminal reciprocal pair % in state % cannot be modified',
            OLD.id, OLD.state
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_reciprocal_pair_terminal_immutable
    BEFORE UPDATE ON ledger.reciprocal_pair
    FOR EACH ROW EXECUTE FUNCTION ledger.guard_terminal_pair_immutable();

CREATE FUNCTION ledger.verify_pair_single_use(
    p_run uuid,
    p_pair_id uuid,
    p_require_journal boolean,
    p_touch_open boolean
) RETURNS void
LANGUAGE plpgsql AS $$
DECLARE
    rp record;
    stats record;
BEGIN
    -- Serialize concurrent transactions touching this reciprocal pair.
    SELECT id, source_book, destination_book, amount, state
    INTO rp
    FROM ledger.reciprocal_pair
    WHERE run = p_run AND id = p_pair_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown reciprocal pair % in run %', p_pair_id, p_run
            USING ERRCODE = '23503';
    END IF;

    -- Create a new tuple version on OPEN pairs during opening commits so
    -- concurrent REPEATABLE READ / SERIALIZABLE openers fail with 40001
    -- instead of committing against stale snapshots without a write conflict.
    IF p_touch_open AND rp.state = 'OPEN' THEN
        UPDATE ledger.reciprocal_pair
        SET updated_at = updated_at
        WHERE run = p_run AND id = p_pair_id AND state = 'OPEN';
    END IF;

    SELECT
        COUNT(DISTINCT j.id) AS total_journals,
        COUNT(DISTINCT j.id) FILTER (
            WHERE g.code = '2120' AND l.book = rp.source_book AND l.side = 'C'
        ) AS open_2120_journals,
        COUNT(DISTINCT j.id) FILTER (
            WHERE g.code = '1120' AND l.book = rp.destination_book AND l.side = 'D'
        ) AS open_1120_journals,
        COUNT(DISTINCT j.id) FILTER (
            WHERE g.code = '2120' AND l.book = rp.source_book AND l.side = 'D'
        ) AS clear_2120_journals,
        COUNT(DISTINCT j.id) FILTER (
            WHERE g.code = '1120' AND l.book = rp.destination_book AND l.side = 'C'
        ) AS clear_1120_journals,
        COUNT(DISTINCT j.id) FILTER (
            WHERE j.kind <> 'ORDINARY'
              AND (
                  (g.code = '2120' AND l.book = rp.source_book AND l.side = 'C')
                  OR (g.code = '1120' AND l.book = rp.destination_book AND l.side = 'D')
              )
        ) AS non_ordinary_open_journals,
        COUNT(DISTINCT j.id) FILTER (
            WHERE j.kind NOT IN ('ORDINARY', 'REVERSAL')
        ) AS invalid_kind_journals,
        COUNT(*) FILTER (
            WHERE g.code NOT IN ('1120', '2120')
        ) AS invalid_gl_details,
        COALESCE(SUM(CASE WHEN g.code = '2120' AND l.book = rp.source_book
                          THEN (CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE -l.amount::numeric END)
                          ELSE 0 END), 0) AS net_2120,
        COALESCE(SUM(CASE WHEN g.code = '1120' AND l.book = rp.destination_book
                          THEN (CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END)
                          ELSE 0 END), 0) AS net_1120
    INTO stats
    FROM ledger.line_detail d
    JOIN ledger.line l ON l.run = d.run AND l.journal = d.journal AND l.seq = d.seq
    JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
    JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
    WHERE d.run = p_run AND d.pair = rp.id;

    IF stats.invalid_gl_details > 0 THEN
        RAISE EXCEPTION 'Reciprocal pair % detail is only permitted on GL 1120 or 2120', rp.id
            USING ERRCODE = '23514';
    END IF;

    IF stats.invalid_kind_journals > 0 THEN
        RAISE EXCEPTION 'Reciprocal pair % only permits ORDINARY or REVERSAL journals', rp.id
            USING ERRCODE = '23514';
    END IF;

    IF stats.non_ordinary_open_journals > 0 THEN
        RAISE EXCEPTION 'Reciprocal pair % opening legs require an ORDINARY journal', rp.id
            USING ERRCODE = '23514';
    END IF;

    IF stats.open_2120_journals > 1 OR stats.open_1120_journals > 1 THEN
        RAISE EXCEPTION 'Reciprocal pair % cannot be opened more than once (open_2120=%, open_1120=%)',
            rp.id, stats.open_2120_journals, stats.open_1120_journals
            USING ERRCODE = '23514';
    END IF;

    IF stats.clear_2120_journals > 1 OR stats.clear_1120_journals > 1 THEN
        RAISE EXCEPTION 'Reciprocal pair % cannot be cleared more than once (clear_2120=%, clear_1120=%)',
            rp.id, stats.clear_2120_journals, stats.clear_1120_journals
            USING ERRCODE = '23514';
    END IF;

    IF stats.open_2120_journals <> stats.open_1120_journals
       OR stats.clear_2120_journals <> stats.clear_1120_journals
       OR stats.net_2120 <> stats.net_1120
       OR stats.total_journals <> (stats.open_2120_journals + stats.clear_2120_journals) THEN
        RAISE EXCEPTION 'Reciprocal pair % has unmatched or duplicate 2120/1120 journal entries', rp.id
            USING ERRCODE = '23514';
    END IF;

    IF rp.state = 'OPEN' THEN
        IF stats.clear_2120_journals <> 0 OR stats.clear_1120_journals <> 0 THEN
            RAISE EXCEPTION 'Reciprocal pair % cannot be cleared while OPEN; require 1100 settlement or full reversal transition', rp.id
                USING ERRCODE = '23514';
        END IF;
        IF p_require_journal AND stats.open_2120_journals <> 1 THEN
            RAISE EXCEPTION 'Reciprocal pair % OPEN journal must leave exactly one opening entry', rp.id
                USING ERRCODE = '23514';
        END IF;
        IF NOT ((stats.open_2120_journals = 0 AND stats.net_2120 = 0)
             OR (stats.open_2120_journals = 1 AND stats.net_2120 = rp.amount::numeric)) THEN
            RAISE EXCEPTION 'Reciprocal pair % in OPEN state has invalid net balance (open=%, net=%)',
                rp.id, stats.open_2120_journals, stats.net_2120
                USING ERRCODE = '23514';
        END IF;
    ELSIF rp.state = 'SETTLED' THEN
        IF stats.open_2120_journals <> 1 OR stats.clear_2120_journals <> 1
           OR stats.net_2120 <> 0 OR stats.net_1120 <> 0 THEN
            RAISE EXCEPTION 'Reciprocal pair % SETTLED state requires one opening and one settlement with zero net', rp.id
                USING ERRCODE = '23514';
        END IF;
        IF NOT EXISTS (
            SELECT 1
            FROM ledger.journal j
            JOIN ledger.line l2120 ON l2120.run = j.run AND l2120.journal = j.id
            JOIN ledger.gl_account g2120 ON g2120.run = l2120.run AND g2120.id = l2120.gl AND g2120.book = l2120.book
            JOIN ledger.line_detail d2120 ON d2120.run = l2120.run AND d2120.journal = l2120.journal AND d2120.seq = l2120.seq
            WHERE j.run = p_run
              AND j.kind = 'ORDINARY'
              AND d2120.pair = rp.id
              AND g2120.code = '2120'
              AND l2120.book = rp.source_book
              AND l2120.side = 'D'
              AND l2120.amount = rp.amount
              AND COALESCE((
                  SELECT SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE -l.amount::numeric END)
                  FROM ledger.line l
                  JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                  WHERE l.run = j.run AND l.journal = j.id
                    AND g.code = '1100' AND l.book = rp.source_book
              ), 0) >= rp.amount::numeric
              AND COALESCE((
                  SELECT SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END)
                  FROM ledger.line l
                  JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                  WHERE l.run = j.run AND l.journal = j.id
                    AND g.code = '1100' AND l.book = rp.destination_book
              ), 0) >= rp.amount::numeric
        ) THEN
            RAISE EXCEPTION 'Reciprocal pair % settlement requires net 1100 settlement legs in both books', rp.id
                USING ERRCODE = '23514';
        END IF;
    ELSIF rp.state = 'REVERSED' THEN
        IF stats.open_2120_journals <> 1 OR stats.clear_2120_journals <> 1
           OR stats.net_2120 <> 0 OR stats.net_1120 <> 0 THEN
            RAISE EXCEPTION 'Reciprocal pair % REVERSED state requires one opening and one full reversal with zero net', rp.id
                USING ERRCODE = '23514';
        END IF;
        IF NOT EXISTS (
            SELECT 1
            FROM ledger.journal j_rev
            JOIN ledger.line l_rev ON l_rev.run = j_rev.run AND l_rev.journal = j_rev.id
            JOIN ledger.gl_account g_rev ON g_rev.run = l_rev.run AND g_rev.id = l_rev.gl AND g_rev.book = l_rev.book
            JOIN ledger.line_detail d_rev ON d_rev.run = l_rev.run AND d_rev.journal = l_rev.journal AND d_rev.seq = l_rev.seq
            JOIN ledger.journal j_open ON j_open.run = j_rev.run AND j_open.id = j_rev.original
            JOIN ledger.line l_open ON l_open.run = j_open.run AND l_open.journal = j_open.id
            JOIN ledger.gl_account g_open ON g_open.run = l_open.run AND g_open.id = l_open.gl AND g_open.book = l_open.book
            JOIN ledger.line_detail d_open ON d_open.run = l_open.run AND d_open.journal = l_open.journal AND d_open.seq = l_open.seq
            WHERE j_rev.run = p_run
              AND j_rev.kind = 'REVERSAL'
              AND d_rev.pair = rp.id
              AND g_rev.code = '2120'
              AND l_rev.book = rp.source_book
              AND l_rev.side = 'D'
              AND l_rev.amount = rp.amount
              AND j_open.kind = 'ORDINARY'
              AND d_open.pair = rp.id
              AND g_open.code = '2120'
              AND l_open.book = rp.source_book
              AND l_open.side = 'C'
              AND l_open.amount = rp.amount
        ) THEN
            RAISE EXCEPTION 'Reciprocal pair % REVERSED state requires a full reversal of its opening journal', rp.id
                USING ERRCODE = '23514';
        END IF;
    END IF;
END;
$$;

CREATE FUNCTION ledger.verify_journal_pair_integrity_at_commit() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    pair_id uuid;
BEGIN
    FOR pair_id IN
        SELECT DISTINCT d.pair
        FROM ledger.line_detail d
        WHERE d.run = NEW.run AND d.journal = NEW.id AND d.pair IS NOT NULL
        ORDER BY d.pair ASC
    LOOP
        PERFORM ledger.verify_pair_single_use(NEW.run, pair_id, true, true);
    END LOOP;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_journal_verify_pair_integrity
    AFTER INSERT ON ledger.journal
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.verify_journal_pair_integrity_at_commit();

CREATE FUNCTION ledger.verify_pair_transition_at_commit() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.state <> OLD.state THEN
        PERFORM ledger.verify_pair_single_use(NEW.run, NEW.id, true, false);
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_reciprocal_pair_verify_integrity
    AFTER UPDATE ON ledger.reciprocal_pair
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.verify_pair_transition_at_commit();
