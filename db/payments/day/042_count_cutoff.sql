-- D1 / EG06. Keep the period lock until commit. A version row also makes
-- a stale repeatable-read closer retry after a concurrent cash count.
CREATE TABLE payments.count_boundary (
    run uuid NOT NULL,
    business_date date NOT NULL,
    generation bigint NOT NULL,
    PRIMARY KEY (run, business_date),
    FOREIGN KEY (run, business_date) REFERENCES ledger.period(run, business_date)
);

CREATE FUNCTION payments.touch_count_boundary(r uuid, d date) RETURNS void
LANGUAGE sql AS $$
    INSERT INTO payments.count_boundary VALUES (r,d,1)
    ON CONFLICT (run,business_date) DO UPDATE
    SET generation=payments.count_boundary.generation+1;
$$;

CREATE FUNCTION payments.guard_count_date() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF (NEW.run,NEW.id,NEW.discrepancy_case) IS DISTINCT FROM
           (OLD.run,OLD.id,OLD.discrepancy_case) THEN
            RAISE EXCEPTION 'Cash count identity and case are immutable' USING ERRCODE='55000';
        END IF;
        RETURN NEW;
    END IF;
    PERFORM 1 FROM ledger.period WHERE run=NEW.run
        AND business_date=NEW.business_date AND state='OPEN' FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Cash count requires open business date' USING ERRCODE='55000';
    END IF;
    PERFORM 1 FROM payments.cash_unit WHERE run=NEW.run AND id=NEW.unit
        AND balance=NEW.expected FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Expected cash must match the locked unit' USING ERRCODE='23514';
    END IF;
    IF NEW.status='REVIEWED' OR NEW.reviewer IS NOT NULL OR
       (NEW.variance <> 0) <> (NEW.discrepancy_case IS NOT NULL) THEN
        RAISE EXCEPTION 'Invalid initial cash review state' USING ERRCODE='23514';
    END IF;
    PERFORM payments.touch_count_boundary(NEW.run,NEW.business_date);
    RETURN NEW;
END;
$$;
CREATE TRIGGER payments_count_date BEFORE INSERT OR UPDATE ON payments.cash_count
FOR EACH ROW EXECUTE FUNCTION payments.guard_count_date();

CREATE FUNCTION payments.guard_period_variance() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM payments.touch_count_boundary(OLD.run,OLD.business_date);
    IF EXISTS (SELECT 1 FROM payments.cash_count WHERE run=OLD.run
               AND business_date=OLD.business_date AND status='VARIANCE_OPEN') THEN
        RAISE EXCEPTION 'Cash variance requires independent review before close' USING ERRCODE='55000';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER payments_period_variance BEFORE UPDATE OF state ON ledger.period
FOR EACH ROW WHEN (OLD.state IS DISTINCT FROM NEW.state AND NEW.state IN ('CLOSING','SEALED'))
EXECUTE FUNCTION payments.guard_period_variance();
