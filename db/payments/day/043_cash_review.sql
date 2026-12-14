-- ORG-1 EG06 EG07. Keep teller evidence separate from independent review.
-- Historical reviewed rows lack a recorded note and keep their original fields.
ALTER TABLE payments.cash_count
    ADD COLUMN review_note text,
    ADD COLUMN reviewed_at timestamptz,
    ADD COLUMN review_actor uuid,
    ADD COLUMN review_correlation uuid,
    ADD FOREIGN KEY (run, review_actor) REFERENCES organization.actor(run,id);

CREATE FUNCTION payments.validate_review_evidence() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    who uuid;
    login uuid;
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.review_note IS NOT NULL OR NEW.reviewed_at IS NOT NULL OR
           NEW.review_actor IS NOT NULL OR NEW.review_correlation IS NOT NULL THEN
            RAISE EXCEPTION 'New count cannot include review evidence' USING ERRCODE='23514';
        END IF;
        who := NEW.counter;
        login := NEW.actor;
    ELSE
        IF (NEW.actor,NEW.correlation,NEW.created_at) IS DISTINCT FROM
           (OLD.actor,OLD.correlation,OLD.created_at) THEN
            RAISE EXCEPTION 'Original count evidence is immutable' USING ERRCODE='55000';
        END IF;
        IF OLD.status='REVIEWED' OR NEW.status <> 'REVIEWED' OR NEW.version <> OLD.version+1
           OR NEW.reviewed_at IS NULL OR NEW.review_correlation IS NULL
           OR NEW.review_note IS NULL OR char_length(NEW.review_note) > 500
           OR NEW.review_note !~ '[^[:space:]]' THEN
            RAISE EXCEPTION 'Independent cash review evidence required' USING ERRCODE='23514';
        END IF;
        who := NEW.reviewer;
        login := NEW.review_actor;
    END IF;
    PERFORM 1 FROM organization.actor a JOIN organization.person p
        ON (a.run,a.person)=(p.run,p.id)
        WHERE a.run=NEW.run AND a.id=login AND a.person=who AND a.kind='HUMAN'
          AND a.status='ACTIVE' AND p.status='ACTIVE' FOR SHARE OF a,p;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Cash evidence requires a matching active human' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payments_review_evidence BEFORE INSERT OR UPDATE ON payments.cash_count
FOR EACH ROW EXECUTE FUNCTION payments.validate_review_evidence();
