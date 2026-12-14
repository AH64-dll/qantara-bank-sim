-- D2 integrated bank day runtime persistence: synthetic clock, protected browser sessions,
-- monotonic outbox cursor, durable close jobs, and immutable signed close snapshots.

ALTER TABLE integration.outbox
    ADD COLUMN seq bigserial NOT NULL;

CREATE UNIQUE INDEX integration_outbox_run_seq_uq
    ON integration.outbox (run, seq);

CREATE TABLE integration.run_clock (
    run uuid PRIMARY KEY REFERENCES integration.run(id),
    current_instant timestamptz NOT NULL,
    business_date date NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE integration.browser_session (
    token_sha256 text PRIMARY KEY CHECK (token_sha256 ~ '^[a-f0-9]{64}$'),
    run uuid NOT NULL REFERENCES integration.run(id),
    actor uuid NOT NULL,
    subject text NOT NULL CHECK (btrim(subject) <> ''),
    client_id text NOT NULL CHECK (btrim(client_id) <> ''),
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX integration_browser_session_exp_idx
    ON integration.browser_session (expires_at);

CREATE TABLE integration.close_job (
    run uuid NOT NULL REFERENCES integration.run(id),
    period uuid NOT NULL,
    client_instruction_id text NOT NULL CHECK (btrim(client_instruction_id) <> ''),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    business_date date NOT NULL,
    cutoff timestamptz NOT NULL,
    state text NOT NULL CHECK (state IN ('PENDING', 'ROLLED', 'SEALED', 'FAILED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, period),
    FOREIGN KEY (run, period) REFERENCES ledger.period(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX integration_close_job_state_idx
    ON integration.close_job (state, updated_at);

CREATE SCHEMA IF NOT EXISTS reporting;

CREATE TABLE reporting.close_snapshot (
    run uuid NOT NULL REFERENCES integration.run(id),
    period uuid NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    business_date date NOT NULL,
    cutoff timestamptz NOT NULL,
    policy text NOT NULL CHECK (btrim(policy) <> ''),
    source_digest text NOT NULL CHECK (source_digest ~ '^[a-f0-9]{64}$'),
    totals jsonb NOT NULL CHECK (jsonb_typeof(totals) = 'array'),
    signer_id text NOT NULL CHECK (btrim(signer_id) <> ''),
    key_id text NOT NULL CHECK (btrim(key_id) <> ''),
    public_key_der bytea NOT NULL,
    signature text NOT NULL CHECK (signature ~ '^[A-Za-z0-9_-]{85}[AQgw]$'),
    payload_digest text NOT NULL CHECK (payload_digest ~ '^[a-f0-9]{64}$'),
    sealed_at timestamptz NOT NULL,
    PRIMARY KEY (run, period, revision),
    FOREIGN KEY (run, period) REFERENCES ledger.period(run, id)
);

CREATE FUNCTION reporting.forbid_snapshot_mutation() RETURNS trigger
LANGUAGE plpgsql AS $fn$
BEGIN
    RAISE EXCEPTION 'Sealed close snapshots are immutable' USING ERRCODE = '55000';
END;
$fn$;

CREATE TRIGGER trg_close_snapshot_immutable
    BEFORE UPDATE OR DELETE ON reporting.close_snapshot
    FOR EACH ROW EXECUTE FUNCTION reporting.forbid_snapshot_mutation();
