-- F2 Accounting: Database-enforced ledger invariants (immutability, chart eligibility,
-- non-overlapping GL validity, period state transitions, deferred per-book balance,
-- subsidiary evidence verification, reciprocal pair matching and reversal caps).

CREATE FUNCTION ledger.reject_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Ledger record in %.% is immutable', TG_TABLE_SCHEMA, TG_TABLE_NAME
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER ledger_chart_rule_immutable
    BEFORE INSERT OR UPDATE OR DELETE ON ledger.chart_rule
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_mutation();

CREATE TRIGGER ledger_journal_immutable
    BEFORE UPDATE OR DELETE ON ledger.journal
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_mutation();

CREATE TRIGGER ledger_line_immutable
    BEFORE UPDATE OR DELETE ON ledger.line
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_mutation();

CREATE TRIGGER ledger_line_detail_immutable
    BEFORE UPDATE OR DELETE ON ledger.line_detail
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_mutation();

CREATE TRIGGER ledger_evidence_item_immutable
    BEFORE UPDATE OR DELETE ON ledger.evidence_item
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_mutation();

CREATE FUNCTION ledger.validate_gl_account() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    rule_row ledger.chart_rule%ROWTYPE;
BEGIN
    SELECT * INTO rule_row FROM ledger.chart_rule WHERE code = NEW.code;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unlisted GL code: %', NEW.code USING ERRCODE = '23514';
    END IF;

    IF NEW.normal_side <> rule_row.normal_side THEN
        RAISE EXCEPTION 'GL % normal_side % violates chart rule %', NEW.code, NEW.normal_side, rule_row.normal_side
            USING ERRCODE = '23514';
    END IF;

    IF NEW.class <> rule_row.class THEN
        RAISE EXCEPTION 'GL % class % violates chart rule %', NEW.code, NEW.class, rule_row.class
            USING ERRCODE = '23514';
    END IF;

    IF (rule_row.book_eligibility = 'C' AND NEW.book <> 'CONV')
       OR (rule_row.book_eligibility = 'I' AND NEW.book <> 'ISL') THEN
        RAISE EXCEPTION 'GL % is not eligible for book % (allowed: %)', NEW.code, NEW.book, rule_row.book_eligibility
            USING ERRCODE = '23514';
    END IF;

    IF TG_OP = 'UPDATE' THEN
        IF NEW.code <> OLD.code OR NEW.book <> OLD.book OR NEW.normal_side <> OLD.normal_side
           OR NEW.class <> OLD.class OR NEW.active_from <> OLD.active_from THEN
            RAISE EXCEPTION 'GL account identity and active_from are immutable' USING ERRCODE = '55000';
        END IF;
    END IF;

    IF EXISTS (
        SELECT 1
        FROM ledger.gl_account existing
        WHERE existing.run = NEW.run
          AND existing.code = NEW.code
          AND existing.book = NEW.book
          AND existing.id <> NEW.id
          AND existing.active_from <= COALESCE(NEW.retired, 'infinity'::date)
          AND NEW.active_from <= COALESCE(existing.retired, 'infinity'::date)
    ) THEN
        RAISE EXCEPTION 'Overlapping validity window for GL % in book %', NEW.code, NEW.book
            USING ERRCODE = '23P01';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_gl_account_validate
    BEFORE INSERT OR UPDATE ON ledger.gl_account
    FOR EACH ROW EXECUTE FUNCTION ledger.validate_gl_account();

CREATE FUNCTION ledger.validate_period_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Ledger period cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF NEW.business_date <> OLD.business_date THEN
        RAISE EXCEPTION 'Ledger period business_date is immutable' USING ERRCODE = '55000';
    END IF;

    IF OLD.state = 'SEALED' THEN
        RAISE EXCEPTION 'Sealed ledger period cannot be modified' USING ERRCODE = '55000';
    END IF;

    IF OLD.state = 'OPEN' AND NEW.state NOT IN ('OPEN', 'CLOSING') THEN
        RAISE EXCEPTION 'Invalid period transition from OPEN to %', NEW.state USING ERRCODE = '23514';
    END IF;

    IF OLD.state = 'CLOSING' AND NEW.state NOT IN ('CLOSING', 'SEALED') THEN
        RAISE EXCEPTION 'Invalid period transition from CLOSING to %', NEW.state USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_period_validate_mutation
    BEFORE UPDATE OR DELETE ON ledger.period
    FOR EACH ROW EXECUTE FUNCTION ledger.validate_period_mutation();

CREATE FUNCTION ledger.validate_journal_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    p_state text;
BEGIN
    SELECT state INTO p_state
    FROM ledger.period
    WHERE run = NEW.run AND id = NEW.period FOR SHARE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown period % in run %', NEW.period, NEW.run USING ERRCODE = '23503';
    END IF;

    IF NEW.tx_xid <> pg_current_xact_id() THEN
        RAISE EXCEPTION 'Journal must belong to the posting transaction' USING ERRCODE = '23514';
    END IF;
    IF NEW.kind = 'REVERSAL' THEN
        PERFORM 1 FROM ledger.journal WHERE run = NEW.run AND id = NEW.original FOR UPDATE;
    END IF;

    IF p_state = 'SEALED' THEN
        RAISE EXCEPTION 'Cannot post journal to SEALED period %', NEW.period USING ERRCODE = '55000';
    END IF;

    IF p_state = 'CLOSING' AND NEW.kind NOT IN ('CLOSE_ADJUSTMENT', 'YEAR_CLOSE') THEN
        RAISE EXCEPTION 'Period % is CLOSING; only close adjustments are permitted', NEW.period USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_journal_before_insert
    BEFORE INSERT ON ledger.journal
    FOR EACH ROW EXECUTE FUNCTION ledger.validate_journal_insert();

CREATE FUNCTION ledger.validate_line_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    j_tx xid8;
    p_date date;
    gl_active_from date;
    gl_retired date;
BEGIN
    SELECT j.tx_xid, p.business_date
    INTO j_tx, p_date
    FROM ledger.journal j
    JOIN ledger.period p ON p.run = j.run AND p.id = j.period
    WHERE j.run = NEW.run AND j.id = NEW.journal;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown journal % in run %', NEW.journal, NEW.run USING ERRCODE = '23503';
    END IF;

    IF j_tx <> pg_current_xact_id() THEN
        RAISE EXCEPTION 'Cannot append lines to already-committed journal %', NEW.journal USING ERRCODE = '55000';
    END IF;

    SELECT active_from, retired
    INTO gl_active_from, gl_retired
    FROM ledger.gl_account
    WHERE run = NEW.run AND id = NEW.gl AND book = NEW.book;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'GL account % not found in book %', NEW.gl, NEW.book USING ERRCODE = '23503';
    END IF;

    IF p_date < gl_active_from OR (gl_retired IS NOT NULL AND p_date > gl_retired) THEN
        RAISE EXCEPTION 'GL account % is not active on business date %', NEW.gl, p_date USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_line_before_insert
    BEFORE INSERT ON ledger.line
    FOR EACH ROW EXECUTE FUNCTION ledger.validate_line_insert();

CREATE FUNCTION ledger.validate_line_detail_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    j_tx xid8;
BEGIN
    SELECT tx_xid INTO j_tx
    FROM ledger.journal
    WHERE run = NEW.run AND id = NEW.journal;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Unknown journal % in run %', NEW.journal, NEW.run USING ERRCODE = '23503';
    END IF;

    IF j_tx <> pg_current_xact_id() THEN
        RAISE EXCEPTION 'Cannot append line detail to already-committed journal %', NEW.journal USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_line_detail_before_insert
    BEFORE INSERT ON ledger.line_detail
    FOR EACH ROW EXECUTE FUNCTION ledger.validate_line_detail_insert();

CREATE FUNCTION ledger.verify_journal_at_commit() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    line_count integer;
    unbalanced record;
    missing_detail record;
    rp record;
    cnt_2120 integer;
    cnt_1120 integer;
    side_2120 text;
    side_1120 text;
    amt_2120 bigint;
    amt_1120 bigint;
BEGIN
    -- 1. Require at least two lines.
    SELECT count(*) INTO line_count
    FROM ledger.line
    WHERE run = NEW.run AND journal = NEW.id;

    IF line_count < 2 THEN
        RAISE EXCEPTION 'Journal % must have at least two lines (found %)', NEW.id, line_count
            USING ERRCODE = '23514';
    END IF;

    -- 2. Enforce exact per-book balance (not merely global totals).
    SELECT
        l.book,
        COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE 0 END), 0) AS debits,
        COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE 0 END), 0) AS credits
    INTO unbalanced
    FROM ledger.line l
    WHERE l.run = NEW.run AND l.journal = NEW.id
    GROUP BY l.book
    HAVING COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE 0 END), 0)
        <> COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE 0 END), 0)
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION 'Journal % unbalanced in book %: debits=% credits=%',
            NEW.id, unbalanced.book, unbalanced.debits, unbalanced.credits
            USING ERRCODE = '23514';
    END IF;

    -- 3. Enforce required subsidiary references per CHART.md and SCHEMA.md.
    SELECT l.seq, g.code, r.required_detail_kind
    INTO missing_detail
    FROM ledger.line l
    JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
    JOIN ledger.chart_rule r ON r.code = g.code
    WHERE l.run = NEW.run AND l.journal = NEW.id
      AND NOT (
          CASE r.required_detail_kind
              WHEN 'ACCOUNT' THEN l.account IS NOT NULL
              WHEN 'CASH_UNIT' THEN l.cash_unit IS NOT NULL
              WHEN 'RECIPROCAL_PAIR' THEN EXISTS (
                  SELECT 1 FROM ledger.line_detail d
                  WHERE d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.pair IS NOT NULL
              )
              WHEN 'CONTRACT' THEN EXISTS (
                  SELECT 1 FROM ledger.line_detail d
                  WHERE d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.contract IS NOT NULL
              )
              WHEN 'ASSET' THEN EXISTS (
                  SELECT 1 FROM ledger.line_detail d
                  WHERE d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.asset IS NOT NULL
              )
              WHEN 'CASE' THEN EXISTS (
                  SELECT 1 FROM ledger.line_detail d
                  WHERE d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.case_id IS NOT NULL
              )
              WHEN 'INSTRUCTION' THEN EXISTS (
                  SELECT 1 FROM ledger.line_detail d
                  WHERE d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.instruction IS NOT NULL
              )
              WHEN 'INSTRUCTION_OR_CASE' THEN EXISTS (
                  SELECT 1 FROM ledger.line_detail d
                  WHERE d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
                    AND (d.instruction IS NOT NULL OR d.case_id IS NOT NULL)
              )
              WHEN 'EVIDENCE' THEN EXISTS (
                  SELECT 1 FROM ledger.line_detail d
                  WHERE d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.evidence IS NOT NULL
              )
              ELSE false
          END
      )
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION 'Journal % line % (GL %) missing required subsidiary detail (%)',
            NEW.id, missing_detail.seq, missing_detail.code, missing_detail.required_detail_kind
            USING ERRCODE = '23514';
    END IF;

    -- 4. Verify reciprocal pair matching (GL 1120 and 2120) together in the same journal.
    FOR rp IN
        SELECT DISTINCT p.id, p.source_book, p.destination_book, p.amount
        FROM ledger.line l
        JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
        JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.pair IS NOT NULL
        JOIN ledger.reciprocal_pair p ON p.run = d.run AND p.id = d.pair
        WHERE l.run = NEW.run AND l.journal = NEW.id AND g.code IN ('1120', '2120')
    LOOP
        SELECT count(*), MIN(l.side), MIN(l.amount)
        INTO cnt_2120, side_2120, amt_2120
        FROM ledger.line l
        JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
        JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
        WHERE l.run = NEW.run AND l.journal = NEW.id
          AND d.pair = rp.id AND g.code = '2120' AND l.book = rp.source_book;

        SELECT count(*), MIN(l.side), MIN(l.amount)
        INTO cnt_1120, side_1120, amt_1120
        FROM ledger.line l
        JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
        JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
        WHERE l.run = NEW.run AND l.journal = NEW.id
          AND d.pair = rp.id AND g.code = '1120' AND l.book = rp.destination_book;

        IF cnt_2120 <> 1 OR cnt_1120 <> 1
           OR amt_2120 <> rp.amount OR amt_1120 <> rp.amount
           OR NOT ((side_2120 = 'C' AND side_1120 = 'D') OR (side_2120 = 'D' AND side_1120 = 'C')) THEN
            RAISE EXCEPTION 'Journal % reciprocal pair % failed matched 2120/1120 verification', NEW.id, rp.id
                USING ERRCODE = '23514';
        END IF;

        -- Ensure no extraneous 1120/2120 lines reference this pair in the wrong book.
        IF EXISTS (
            SELECT 1
            FROM ledger.line l
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
            WHERE l.run = NEW.run AND l.journal = NEW.id AND d.pair = rp.id
              AND (
                  (g.code = '2120' AND l.book <> rp.source_book)
                  OR (g.code = '1120' AND l.book <> rp.destination_book)
              )
        ) THEN
            RAISE EXCEPTION 'Journal % reciprocal pair % has line in mismatched book', NEW.id, rp.id
                USING ERRCODE = '23514';
        END IF;
    END LOOP;

    -- 5. Cap cumulative reversals per book at the original journal's eligible debit total.
    IF NEW.kind = 'REVERSAL' THEN
        -- Every reversed leg must offset the original subsidiary. Grouping
        -- puts nullable dimensions in the same bucket for the two sides.
        IF EXISTS (
            SELECT 1
            FROM ledger.journal j
            JOIN ledger.line l ON l.run = j.run AND l.journal = j.id
            JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
            WHERE j.run = NEW.run AND (j.id = NEW.original OR
                  (j.original = NEW.original AND j.kind = 'REVERSAL'))
            GROUP BY l.book, g.code, l.branch, l.account, l.cash_unit,
                     (l.side = 'D') = (j.id = NEW.original)
            HAVING sum(CASE WHEN j.id = NEW.original THEN l.amount::numeric ELSE -l.amount::numeric END) < 0
        ) THEN
            RAISE EXCEPTION 'Reversal exceeds or diverges from original journal %', NEW.original
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_journal_verify_commit
    AFTER INSERT ON ledger.journal
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.verify_journal_at_commit();
