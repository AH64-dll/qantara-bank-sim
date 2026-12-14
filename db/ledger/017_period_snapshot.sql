-- EG06. The period FOR SHARE lock drains writers but cannot refresh an
-- existing REPEATABLE READ snapshot. Track committed changes to each period.
-- Spread writes across fixed slots so unrelated tellers need not all update
-- one row. Each connection uses one slot throughout its transaction.
CREATE TABLE ledger.period_write (
    run uuid NOT NULL,
    period uuid NOT NULL,
    slot smallint NOT NULL CHECK (slot BETWEEN 0 AND 63),
    writer xid8 NOT NULL,
    PRIMARY KEY (run,period,slot),
    FOREIGN KEY (run,period) REFERENCES ledger.period(run,id)
);

CREATE FUNCTION ledger.track_period_write() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO ledger.period_write (run,period,slot,writer)
    VALUES (NEW.run,NEW.period,pg_backend_pid() % 64,pg_current_xact_id())
    ON CONFLICT (run,period,slot) DO UPDATE SET writer=EXCLUDED.writer
        WHERE ledger.period_write.writer <> EXCLUDED.writer;
    RETURN NULL;
END;
$$;

CREATE TRIGGER ledger_journal_period_write AFTER INSERT ON ledger.journal
FOR EACH ROW EXECUTE FUNCTION ledger.track_period_write();

CREATE FUNCTION ledger.check_period_snapshot() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    -- At READ COMMITTED the period gate precedes fresh reconciliation reads.
    -- At stronger isolation, touch every possible slot under the exclusive
    -- period lock. A writer invisible to this snapshot forces SQLSTATE 40001,
    -- including a writer that created its slot for the first time.
    IF current_setting('transaction_isolation') IN ('repeatable read','serializable') THEN
        INSERT INTO ledger.period_write (run,period,slot,writer)
        SELECT OLD.run,OLD.id,i,pg_current_xact_id() FROM generate_series(0,63) i
        ON CONFLICT (run,period,slot) DO UPDATE SET writer=EXCLUDED.writer;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_period_check_snapshot BEFORE UPDATE OF state ON ledger.period
FOR EACH ROW WHEN (OLD.state IS DISTINCT FROM NEW.state)
EXECUTE FUNCTION ledger.check_period_snapshot();
