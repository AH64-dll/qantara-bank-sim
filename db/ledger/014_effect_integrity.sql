-- F2 Accounting: Effect integrity enforcement for reversals and reciprocal pair settlement.
-- Adds dedicated deferred constraint triggers (composable with 011_ledger_invariants.sql and 013_*).

CREATE FUNCTION ledger.validate_reciprocal_pair_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Reciprocal pair cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF NEW.instruction <> OLD.instruction
       OR NEW.source_book <> OLD.source_book
       OR NEW.destination_book <> OLD.destination_book
       OR NEW.amount <> OLD.amount
       OR NEW.original IS DISTINCT FROM OLD.original THEN
        RAISE EXCEPTION 'Reciprocal pair identity and terms are immutable' USING ERRCODE = '55000';
    END IF;

    IF OLD.state <> 'OPEN' AND NEW.state <> OLD.state THEN
        RAISE EXCEPTION 'Terminal reciprocal pair % in state % cannot transition to %',
            OLD.id, OLD.state, NEW.state
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_reciprocal_pair_validate_mutation
    BEFORE UPDATE OR DELETE ON ledger.reciprocal_pair
    FOR EACH ROW EXECUTE FUNCTION ledger.validate_reciprocal_pair_mutation();

CREATE FUNCTION ledger.verify_reciprocal_pair_settlement() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    net_2120 numeric;
    net_1120 numeric;
    has_settlement_journal boolean;
BEGIN
    IF NEW.state = 'SETTLED' AND OLD.state = 'OPEN' THEN
        SELECT EXISTS (
            SELECT 1
            FROM ledger.journal j
            WHERE j.run = NEW.run
              AND j.tx_xid = pg_current_xact_id()
              AND j.kind = 'ORDINARY'
              AND (
                  SELECT count(*)
                  FROM ledger.line l
                  JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                  JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
                  WHERE l.run = j.run AND l.journal = j.id
                    AND d.pair = NEW.id AND g.code = '2120'
                    AND l.book = NEW.source_book AND l.side = 'D' AND l.amount = NEW.amount
              ) = 1
              AND (
                  SELECT count(*)
                  FROM ledger.line l
                  JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                  JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
                  WHERE l.run = j.run AND l.journal = j.id
                    AND d.pair = NEW.id AND g.code = '1120'
                    AND l.book = NEW.destination_book AND l.side = 'C' AND l.amount = NEW.amount
              ) = 1
              AND COALESCE((
                  SELECT SUM(l.amount::numeric)
                  FROM ledger.line l
                  JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                  WHERE l.run = j.run AND l.journal = j.id
                    AND g.code = '1100' AND l.book = NEW.source_book AND l.side = 'C'
              ), 0) >= NEW.amount::numeric
              AND COALESCE((
                  SELECT SUM(l.amount::numeric)
                  FROM ledger.line l
                  JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                  WHERE l.run = j.run AND l.journal = j.id
                    AND g.code = '1100' AND l.book = NEW.destination_book AND l.side = 'D'
              ), 0) >= NEW.amount::numeric
        ) INTO has_settlement_journal;

        IF NOT has_settlement_journal THEN
            RAISE EXCEPTION 'Reciprocal pair % cannot be marked SETTLED without matching 2120 D / 1120 C settlement journal in current transaction',
                NEW.id
                USING ERRCODE = '23514';
        END IF;

        SELECT
            COALESCE(SUM(CASE WHEN g.code = '2120' AND l.book = NEW.source_book
                              THEN (CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE -l.amount::numeric END)
                              ELSE 0 END), 0),
            COALESCE(SUM(CASE WHEN g.code = '1120' AND l.book = NEW.destination_book
                              THEN (CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END)
                              ELSE 0 END), 0)
        INTO net_2120, net_1120
        FROM ledger.line l
        JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
        JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
        WHERE l.run = NEW.run AND d.pair = NEW.id AND g.code IN ('2120', '1120');

        IF net_2120 <> 0 OR net_1120 <> 0 THEN
            RAISE EXCEPTION 'Reciprocal pair % settlement does not clear open 2120/1120 balances (2120=%, 1120=%)',
                NEW.id, net_2120, net_1120
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_reciprocal_pair_verify_settle
    AFTER UPDATE ON ledger.reciprocal_pair
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.verify_reciprocal_pair_settlement();

CREATE FUNCTION ledger.verify_reversal(candidate ledger.journal) RETURNS void
LANGUAGE plpgsql AS $$
DECLARE
    orig_kind text;
BEGIN
    -- 1. Strict reversal integrity: forbid reversal-of-reversal, forbid settled J03 reversal,
    -- and bind every reversed leg to exact original GL, book, branch, servicing_branch,
    -- account, cash_unit, opposite side, and exact line_detail roles/targets.
    IF candidate.kind = 'REVERSAL' THEN
        SELECT kind INTO orig_kind
        FROM ledger.journal
        WHERE run = candidate.run AND id = candidate.original FOR UPDATE;

        IF orig_kind = 'REVERSAL' THEN
            RAISE EXCEPTION 'Cannot reverse a reversal journal %', candidate.original
                USING ERRCODE = '23514';
        END IF;

        -- Serialize with concurrent reciprocal pair settlement.
        PERFORM 1
        FROM ledger.reciprocal_pair p
        WHERE p.run = candidate.run
          AND p.id IN (
              SELECT d.pair
              FROM ledger.line_detail d
              WHERE d.run = candidate.run AND d.journal = candidate.original AND d.pair IS NOT NULL
          )
        ORDER BY p.id ASC
        FOR UPDATE;

        IF EXISTS (
            SELECT 1
            FROM ledger.reciprocal_pair p
            WHERE p.run = candidate.run
              AND p.id IN (
                  SELECT d.pair
                  FROM ledger.line_detail d
                  WHERE d.run = candidate.run AND d.journal = candidate.original AND d.pair IS NOT NULL
              )
              AND (
                  p.state = 'SETTLED'
                  OR EXISTS (
                      SELECT 1
                      FROM ledger.journal sj
                      JOIN ledger.line sl ON sl.run = sj.run AND sl.journal = sj.id
                      JOIN ledger.gl_account sg ON sg.run = sl.run AND sg.id = sl.gl AND sg.book = sl.book
                      JOIN ledger.line_detail sd ON sd.run = sl.run AND sd.journal = sl.journal AND sd.seq = sl.seq
                      WHERE sj.run = p.run
                        AND sj.kind <> 'REVERSAL'
                        AND sd.pair = p.id
                        AND (
                            (sg.code = '2120' AND sl.book = p.source_book AND sl.side = 'D')
                            OR (sg.code = '1120' AND sl.book = p.destination_book AND sl.side = 'C')
                        )
                  )
              )
        ) THEN
            RAISE EXCEPTION 'Cannot reverse settled reciprocal pair referenced by journal %', candidate.original
                USING ERRCODE = '23514';
        END IF;

        IF EXISTS (
            SELECT 1
            FROM (
                SELECT
                    l.book,
                    g.code,
                    l.branch,
                    l.servicing_branch,
                    l.account,
                    l.cash_unit,
                    ((l.side = 'D') = (j.id = candidate.original)) AS side_bucket,
                    COALESCE(
                        (
                            SELECT jsonb_agg(
                                jsonb_build_array(
                                    d.role,
                                    CASE
                                        WHEN d.pair IS NOT NULL THEN 'PAIR'
                                        WHEN d.contract IS NOT NULL THEN 'CONTRACT'
                                        WHEN d.asset IS NOT NULL THEN 'ASSET'
                                        WHEN d.case_id IS NOT NULL THEN 'CASE'
                                        WHEN d.instruction IS NOT NULL THEN 'INSTRUCTION'
                                        WHEN d.evidence IS NOT NULL THEN 'EVIDENCE'
                                    END,
                                    COALESCE(d.pair, d.contract, d.asset, d.case_id, d.instruction, d.evidence)::text
                                )
                                ORDER BY d.role COLLATE "C" ASC
                            )
                            FROM ledger.line_detail d
                            WHERE d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
                        ),
                        '[]'::jsonb
                    ) AS detail_sig,
                    CASE WHEN j.id = candidate.original THEN l.amount::numeric ELSE -l.amount::numeric END AS signed_amt
                FROM ledger.journal j
                JOIN ledger.line l ON l.run = j.run AND l.journal = j.id
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE j.run = candidate.run
                  AND (j.id = candidate.original OR (j.original = candidate.original AND j.kind = 'REVERSAL'))
            ) legs
            GROUP BY book, code, branch, servicing_branch, account, cash_unit, side_bucket, detail_sig
            HAVING SUM(signed_amt) < 0
        ) THEN
            RAISE EXCEPTION 'Reversal exceeds or diverges from original journal %', candidate.original
                USING ERRCODE = '23514';
        END IF;
    END IF;

END;
$$;

CREATE FUNCTION ledger.verify_effect_integrity_at_commit() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    rp record;
    net_2120 numeric;
    net_1120 numeric;
BEGIN
    IF NEW.kind = 'REVERSAL' THEN
        PERFORM ledger.verify_reversal(NEW);
    END IF;
    -- 2. Reciprocal pair net balance integrity across open/settled/reversed lifecycle.
    FOR rp IN
        SELECT DISTINCT p.id, p.source_book, p.destination_book, p.amount, p.state
        FROM ledger.line l
        JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
        JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.pair IS NOT NULL
        JOIN ledger.reciprocal_pair p ON p.run = d.run AND p.id = d.pair
        WHERE l.run = NEW.run AND l.journal = NEW.id AND g.code IN ('1120', '2120')
        ORDER BY p.id ASC
    LOOP
        SELECT
            COALESCE(SUM(CASE WHEN g.code = '2120' AND l.book = rp.source_book
                              THEN (CASE WHEN l.side = 'C' THEN l.amount::numeric ELSE -l.amount::numeric END)
                              ELSE 0 END), 0),
            COALESCE(SUM(CASE WHEN g.code = '1120' AND l.book = rp.destination_book
                              THEN (CASE WHEN l.side = 'D' THEN l.amount::numeric ELSE -l.amount::numeric END)
                              ELSE 0 END), 0)
        INTO net_2120, net_1120
        FROM ledger.line l
        JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
        JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
        WHERE l.run = NEW.run AND d.pair = rp.id AND g.code IN ('1120', '2120');

        IF net_2120 <> net_1120
           OR (rp.state = 'OPEN' AND net_2120 NOT IN (0, rp.amount::numeric))
           OR (rp.state IN ('SETTLED', 'REVERSED') AND net_2120 <> 0) THEN
            RAISE EXCEPTION 'Journal % leaves reciprocal pair % in invalid net balance (state=%, 2120=%, 1120=%)',
                NEW.id, rp.id, rp.state, net_2120, net_1120
                USING ERRCODE = '23514';
        END IF;
    END LOOP;

    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_journal_verify_effect_integrity
    AFTER INSERT ON ledger.journal
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.verify_effect_integrity_at_commit();
