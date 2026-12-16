-- R1 Production-parity Operations, Single-Writer Fencing, Operational Snapshot Manifests & Scale Indexes.
-- Strictly additive migration (090). Preserves all F0-I2 schemas, digests, and invariants.
-- Controls covered: EG01, EG02, EG05, EG06, EG07, EG08 (ORG-1 simulation only).

CREATE TABLE integration.writer_lease (
    run uuid PRIMARY KEY REFERENCES integration.run(id),
    writer_id text NOT NULL CHECK (btrim(writer_id) <> ''),
    fencing_token bigint NOT NULL CHECK (fencing_token > 0),
    state text NOT NULL CHECK (state IN ('ACTIVE', 'DRAINING', 'FENCED')),
    acquired_at timestamptz NOT NULL DEFAULT now(),
    heartbeat_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    metadata_json jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metadata_json) = 'object')
);

CREATE TABLE integration.writer_lease_audit (
    seq bigserial PRIMARY KEY,
    run uuid NOT NULL REFERENCES integration.run(id),
    writer_id text NOT NULL CHECK (btrim(writer_id) <> ''),
    fencing_token bigint NOT NULL CHECK (fencing_token >= 0),
    action text NOT NULL CHECK (action IN ('ACQUIRE', 'RENEW', 'DRAIN', 'FENCE', 'PROMOTE', 'REJECT_STALE')),
    reason text NOT NULL DEFAULT '',
    occurred_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX integration_writer_lease_audit_run_seq_idx
    ON integration.writer_lease_audit (run, seq DESC);

CREATE FUNCTION integration.forbid_writer_lease_audit_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Writer lease audit log is append-only and immutable' USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER trg_writer_lease_audit_immutable
    BEFORE UPDATE OR DELETE ON integration.writer_lease_audit
    FOR EACH ROW EXECUTE FUNCTION integration.forbid_writer_lease_audit_mutation();

CREATE TABLE integration.operational_snapshot_manifest (
    run uuid NOT NULL REFERENCES integration.run(id),
    manifest_id text NOT NULL CHECK (btrim(manifest_id) <> ''),
    fencing_token bigint NOT NULL CHECK (fencing_token >= 0),
    wal_lsn text NOT NULL CHECK (btrim(wal_lsn) <> ''),
    journal_count bigint NOT NULL CHECK (journal_count >= 0),
    trial_balance_digest text NOT NULL CHECK (trial_balance_digest ~ '^[a-f0-9]{64}$'),
    pending_close_jobs jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(pending_close_jobs) = 'array'),
    pending_instructions jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(pending_instructions) = 'array'),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, manifest_id)
);

CREATE INDEX integration_browser_session_run_actor_idx
    ON integration.browser_session (run, actor, expires_at);

CREATE INDEX ledger_journal_run_period_idx
    ON ledger.journal (run, period, id);
