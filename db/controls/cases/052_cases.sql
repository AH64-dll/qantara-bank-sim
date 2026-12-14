-- P1 Operations: Append-only case timeline (controls.case_event),
-- Egyptian banking holiday calendar (controls.holiday), and EG10 customer
-- complaints & dispute resolution lifecycle (controls.complaint).
-- Owned by Operations (db/controls/cases/).
-- Depends on F3 (020/021: organization.*, controls.case_record) and D1 (032: payments.instruction).

CREATE TABLE controls.case_event (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    case_id uuid NOT NULL,
    seq integer NOT NULL CHECK (seq > 0),
    action text NOT NULL CHECK (btrim(action) <> ''),
    evidence_digest text NOT NULL CHECK (evidence_digest ~ '^[a-f0-9]{64}$'),
    due timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, case_id, seq),
    FOREIGN KEY (run, case_id) REFERENCES controls.case_record(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX idx_case_event_case_seq
    ON controls.case_event (run, case_id, seq);

CREATE FUNCTION controls.validate_case_event_write() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    prior_exists boolean;
BEGIN
    IF TG_OP IN ('UPDATE', 'DELETE') THEN
        RAISE EXCEPTION 'controls.case_event is append-only' USING ERRCODE = '55000';
    END IF;

    IF NEW.seq > 1 THEN
        SELECT EXISTS (
            SELECT 1 FROM controls.case_event e
            WHERE e.run = NEW.run AND e.case_id = NEW.case_id AND e.seq = NEW.seq - 1
        ) INTO prior_exists;
        IF NOT prior_exists THEN
            RAISE EXCEPTION 'Case event seq % for case % requires predecessor seq %',
                NEW.seq, NEW.case_id, NEW.seq - 1
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_case_event_append_only_and_seq
    BEFORE INSERT OR UPDATE OR DELETE ON controls.case_event
    FOR EACH ROW EXECUTE FUNCTION controls.validate_case_event_write();

CREATE TABLE controls.holiday (
    run uuid NOT NULL REFERENCES integration.run(id),
    holiday_date date NOT NULL,
    name_en text NOT NULL CHECK (btrim(name_en) <> ''),
    name_ar text NOT NULL CHECK (btrim(name_ar) <> ''),
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, holiday_date),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE controls.complaint (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    case_id uuid NOT NULL,
    case_ref text NOT NULL CHECK (case_ref ~ '^SIM-CMP-[A-Z0-9-]{8,48}$'),
    client_complaint_id text NOT NULL CHECK (btrim(client_complaint_id) <> ''),
    customer_person uuid,
    customer_company uuid,
    account uuid,
    original_instruction uuid,
    disputed_amount bigint CHECK (disputed_amount IS NULL OR disputed_amount > 0),
    received_date date NOT NULL,
    ack_due_date date NOT NULL,
    acknowledged_at timestamptz NOT NULL,
    external_party_involved boolean NOT NULL DEFAULT false,
    timing_notice_sent_at timestamptz,
    response_due_date date NOT NULL,
    initial_responded_at timestamptz,
    initial_responder uuid,
    initial_decision text CHECK (initial_decision IS NULL OR initial_decision IN ('UPHELD', 'REJECTED', 'PARTIAL')),
    objection_due_date date,
    objection_filed_at timestamptz,
    second_review_due_date date,
    second_reviewer uuid,
    second_reviewed_at timestamptz,
    second_decision text CHECK (second_decision IS NULL OR second_decision IN ('UPHELD', 'REJECTED', 'PARTIAL')),
    escalated_at timestamptz,
    escalation_reason text,
    opener_person uuid NOT NULL,
    refund_amount bigint CHECK (refund_amount IS NULL OR refund_amount > 0),
    refund_approver uuid,
    refund_journal uuid,
    notice_en text NOT NULL CHECK (btrim(notice_en) <> ''),
    notice_ar text NOT NULL CHECK (btrim(notice_ar) <> ''),
    stage text NOT NULL CHECK (stage IN (
        'ACKNOWLEDGED', 'EXTERNAL_PENDING', 'RESPONDED', 'OBJECTED', 'SECOND_REVIEWED', 'ESCALATED', 'CLOSED'
    )),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, case_id),
    UNIQUE (run, case_ref),
    UNIQUE (run, client_complaint_id),
    FOREIGN KEY (run, case_id) REFERENCES controls.case_record(run, id),
    FOREIGN KEY (run, customer_person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, customer_company) REFERENCES organization.company(run, id),
    FOREIGN KEY (run, account) REFERENCES accounts.account(run, id),
    FOREIGN KEY (run, original_instruction) REFERENCES payments.instruction(run, id),
    FOREIGN KEY (run, initial_responder) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, second_reviewer) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, opener_person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, refund_approver) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, refund_journal) REFERENCES ledger.journal(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK ((customer_person IS NOT NULL) <> (customer_company IS NOT NULL)),
    CHECK (ack_due_date >= received_date),
    CHECK (response_due_date >= ack_due_date),
    CHECK (second_reviewer IS NULL OR initial_responder IS NULL OR second_reviewer <> initial_responder),
    CHECK (refund_approver IS NULL OR refund_approver <> opener_person),
    CHECK (refund_approver IS NULL OR initial_responder IS NULL OR refund_approver <> initial_responder),
    CHECK (refund_journal IS NULL OR (refund_approver IS NOT NULL AND original_instruction IS NOT NULL AND refund_amount IS NOT NULL))
);

CREATE INDEX idx_complaint_stage_due
    ON controls.complaint (run, stage, response_due_date);

CREATE INDEX idx_complaint_original_instruction
    ON controls.complaint (run, original_instruction)
    WHERE original_instruction IS NOT NULL;

CREATE FUNCTION controls.validate_complaint_write() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    legal boolean := false;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Complaint record cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'UPDATE' THEN
        IF NEW.case_id <> OLD.case_id
           OR NEW.case_ref <> OLD.case_ref
           OR NEW.client_complaint_id <> OLD.client_complaint_id
           OR NEW.opener_person <> OLD.opener_person
           OR NEW.received_date <> OLD.received_date
           OR NEW.ack_due_date <> OLD.ack_due_date
           OR NEW.original_instruction IS DISTINCT FROM OLD.original_instruction THEN
            RAISE EXCEPTION 'Complaint identity and original payment link are immutable'
                USING ERRCODE = '55000';
        END IF;

        IF OLD.refund_journal IS NOT NULL AND NEW.refund_journal IS DISTINCT FROM OLD.refund_journal THEN
            RAISE EXCEPTION 'Complaint refund journal is immutable once posted'
                USING ERRCODE = '55000';
        END IF;

        IF OLD.stage = 'CLOSED' AND NEW.stage <> 'CLOSED' THEN
            RAISE EXCEPTION 'Closed complaint cannot reopen to %', NEW.stage USING ERRCODE = '55000';
        END IF;

        IF NEW.stage <> OLD.stage THEN
            legal := CASE OLD.stage
                WHEN 'ACKNOWLEDGED' THEN NEW.stage IN ('EXTERNAL_PENDING', 'RESPONDED', 'ESCALATED', 'CLOSED')
                WHEN 'EXTERNAL_PENDING' THEN NEW.stage IN ('RESPONDED', 'ESCALATED', 'CLOSED')
                WHEN 'RESPONDED' THEN NEW.stage IN ('OBJECTED', 'CLOSED')
                WHEN 'OBJECTED' THEN NEW.stage IN ('SECOND_REVIEWED', 'ESCALATED', 'CLOSED')
                WHEN 'SECOND_REVIEWED' THEN NEW.stage IN ('ESCALATED', 'CLOSED')
                WHEN 'ESCALATED' THEN NEW.stage IN ('CLOSED')
                ELSE false
            END;
            IF NOT legal THEN
                RAISE EXCEPTION 'Illegal complaint stage transition: % -> %', OLD.stage, NEW.stage
                    USING ERRCODE = '23514';
            END IF;
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_complaint_validate_write
    BEFORE INSERT OR UPDATE OR DELETE ON controls.complaint
    FOR EACH ROW EXECUTE FUNCTION controls.validate_complaint_write();
