CREATE SCHEMA IF NOT EXISTS controls;

CREATE TABLE controls.case_record (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    category text NOT NULL CHECK (btrim(category) <> ''),
    subject_ref uuid NOT NULL,
    owner uuid NOT NULL,
    purpose text NOT NULL CHECK (btrim(purpose) <> ''),
    status text NOT NULL CHECK (status IN ('OPEN', 'UNDER_REVIEW', 'ESCALATED', 'CLOSED')),
    opened timestamptz NOT NULL,
    due timestamptz,
    correlation uuid NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, owner) REFERENCES organization.actor(run, id),
    CHECK (due IS NULL OR due >= opened)
);

CREATE INDEX idx_case_record_owner_status_due
    ON controls.case_record (run, owner, status, due);

CREATE TABLE controls.audit_event (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    actor uuid,
    person uuid,
    subject_ref text,
    action text NOT NULL CHECK (btrim(action) <> ''),
    resource_type text NOT NULL CHECK (btrim(resource_type) <> ''),
    resource uuid NOT NULL,
    purpose text NOT NULL CHECK (btrim(purpose) <> ''),
    policy text NOT NULL CHECK (btrim(policy) <> ''),
    outcome text NOT NULL CHECK (outcome IN ('ALLOW', 'DENY')),
    reason_code text NOT NULL CHECK (btrim(reason_code) <> ''),
    at timestamptz NOT NULL,
    correlation uuid NOT NULL,
    details jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(details) = 'object'),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, person) REFERENCES organization.person(run, id)
);

CREATE INDEX idx_audit_event_resource
    ON controls.audit_event (run, resource_type, resource, at);
CREATE INDEX idx_audit_event_correlation
    ON controls.audit_event (run, correlation);

CREATE FUNCTION controls.reject_audit_event_mutation() RETURNS trigger
LANGUAGE plpgsql AS $fn$
BEGIN
    RAISE EXCEPTION 'controls.audit_event is append-only'
        USING ERRCODE = '23514';
END;
$fn$;

CREATE TRIGGER trg_audit_event_append_only
    BEFORE UPDATE OR DELETE ON controls.audit_event
    FOR EACH ROW EXECUTE FUNCTION controls.reject_audit_event_mutation();

CREATE TABLE controls.limit_bucket (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    scope text NOT NULL CHECK (btrim(scope) <> ''),
    rule text NOT NULL CHECK (btrim(rule) <> ''),
    window_start timestamptz NOT NULL,
    cap bigint NOT NULL CHECK (cap >= 0),
    consumed bigint NOT NULL DEFAULT 0 CHECK (consumed >= 0 AND consumed <= cap),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, scope, rule, window_start)
);
