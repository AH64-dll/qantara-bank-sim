-- EG06. A pair starts open. Only journals in the transition transaction
-- can retire it. The settlement and net balance checks live in 014.
CREATE FUNCTION ledger.guard_pair_lifecycle() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.state <> 'OPEN' THEN
            RAISE EXCEPTION 'Reciprocal pair must start OPEN' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.state = 'REVERSED' AND OLD.state = 'OPEN' AND NOT EXISTS (
        SELECT FROM ledger.journal j
        JOIN ledger.line_detail d ON (d.run, d.journal) = (j.run, j.id)
        JOIN ledger.line l ON (l.run, l.journal, l.seq) = (d.run, d.journal, d.seq)
        JOIN ledger.gl_account g ON (g.run, g.id, g.book) = (l.run, l.gl, l.book)
        WHERE j.run = NEW.run AND j.kind = 'REVERSAL'
          AND j.tx_xid = pg_current_xact_id() AND d.pair = NEW.id
          AND g.code = '2120' AND l.book = NEW.source_book AND l.side = 'D'
          AND l.amount = NEW.amount
    ) THEN
        RAISE EXCEPTION 'Reciprocal pair requires a matching reversal journal' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_pair_lifecycle
    AFTER INSERT OR UPDATE ON ledger.reciprocal_pair
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.guard_pair_lifecycle();
