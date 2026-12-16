-- I2 Full Institutional Simulation, Oversight, Governance Extensions, and Shock Replay Persistence.
-- Strictly additive migration (080). Preserves all F0-I1 tables, digests, and invariants.
-- Controls covered: EG01, EG02, EG03, EG05, EG06, EG07, EG08, EG09, EG11 (ORG-1 simulation only).

CREATE TABLE integration.simulation_shock (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    shock_kind text NOT NULL CHECK (shock_kind IN (
        'DEPOSIT_FLIGHT', 'SETTLEMENT_DELAY', 'RATE_SHOCK', 'CREDIT_LOSS', 'MISSED_SALARY'
    )),
    causal_event_id text NOT NULL CHECK (btrim(causal_event_id) <> ''),
    business_date date NOT NULL,
    intensity_bps integer NOT NULL CHECK (intensity_bps >= 0),
    parameters_json jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(parameters_json) = 'object'),
    status text NOT NULL CHECK (status IN ('SCHEDULED', 'APPLIED', 'REVERSED')),
    triggered_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, causal_event_id),
    FOREIGN KEY (run, triggered_by) REFERENCES organization.actor(run, id)
);

CREATE INDEX integration_simulation_shock_date_idx
    ON integration.simulation_shock (run, business_date, created_at);

CREATE TABLE integration.simulation_replay_summary (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    scenario_name text NOT NULL CHECK (btrim(scenario_name) <> ''),
    seed bigint NOT NULL,
    checkpoint_ref text NOT NULL DEFAULT '',
    metrics_json jsonb NOT NULL CHECK (jsonb_typeof(metrics_json) = 'object'),
    trial_balance_digest text NOT NULL CHECK (trial_balance_digest ~ '^[a-f0-9]{64}$'),
    unbalanced_count integer NOT NULL DEFAULT 0 CHECK (unbalanced_count >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, scenario_name)
);

CREATE TABLE controls.aml_investigation (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    case_ref text NOT NULL CHECK (btrim(case_ref) <> ''),
    subject_party uuid,
    related_parties_json jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(related_parties_json) = 'array'),
    findings_summary text NOT NULL CHECK (btrim(findings_summary) <> ''),
    status text NOT NULL CHECK (status IN ('OPEN', 'UNDER_OFFICER_REVIEW', 'FIU_SIM_REPORTED', 'CLOSED')),
    fiu_receipt_ref text,
    created_by uuid NOT NULL,
    reviewer_actor uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, case_ref),
    FOREIGN KEY (run, created_by) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, reviewer_actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE controls.compliance_report (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    report_ref text NOT NULL CHECK (btrim(report_ref) <> ''),
    control_id text NOT NULL CHECK (btrim(control_id) <> ''),
    severity text NOT NULL CHECK (severity IN ('LOW', 'MEDIUM', 'HIGH', 'CRITICAL')),
    summary text NOT NULL CHECK (btrim(summary) <> ''),
    status text NOT NULL CHECK (status IN ('PUBLISHED', 'REMEDIATION_IN_PROGRESS', 'RETESTED_CLOSED')),
    author_actor uuid NOT NULL,
    suppression_attempts integer NOT NULL DEFAULT 0 CHECK (suppression_attempts >= 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, report_ref),
    FOREIGN KEY (run, author_actor) REFERENCES organization.actor(run, id)
);

CREATE FUNCTION controls.prevent_compliance_report_delete() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Compliance report % cannot be deleted or suppressed (EG03)', OLD.id
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER controls_compliance_report_no_delete
    BEFORE DELETE ON controls.compliance_report
    FOR EACH ROW EXECUTE FUNCTION controls.prevent_compliance_report_delete();

CREATE TABLE controls.privacy_disclosure (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    request_ref text NOT NULL CHECK (btrim(request_ref) <> ''),
    account_id uuid NOT NULL,
    account_closed_at date,
    legal_ground text NOT NULL CHECK (btrim(legal_ground) <> ''),
    authorized_subset_json jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(authorized_subset_json) = 'object'),
    expires_at timestamptz NOT NULL,
    status text NOT NULL CHECK (status IN (
        'REQUESTED', 'APPROVED_RELEASED', 'REJECTED_EXPIRED', 'REJECTED_CLOSED_RESTRICTED'
    )),
    requester_actor uuid NOT NULL,
    approver_actor uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, request_ref),
    FOREIGN KEY (run, account_id) REFERENCES accounts.account(run, id),
    FOREIGN KEY (run, requester_actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, approver_actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE controls.governance_meeting (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    committee_kind text NOT NULL CHECK (committee_kind IN (
        'AUDIT', 'RISK', 'NOMINATION_REMUNERATION', 'COMPLIANCE_ETHICS', 'ALCO'
    )),
    meeting_date date NOT NULL,
    agenda_json jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(agenda_json) = 'array'),
    attendees_json jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(attendees_json) = 'array'),
    recused_persons_json jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(recused_persons_json) = 'array'),
    quorum_met boolean NOT NULL,
    minutes_digest text NOT NULL CHECK (minutes_digest ~ '^[a-f0-9]{64}$'),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id)
);

CREATE TABLE reporting.supervisory_inquiry (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    inquiry_ref text NOT NULL CHECK (btrim(inquiry_ref) <> ''),
    snapshot uuid NOT NULL,
    statement_version uuid,
    source_kind text NOT NULL CHECK (source_kind IN ('SUPERVISOR_QUERY', 'EXTERNAL_AUDITOR_SERIOUS_FINDING')),
    question_text text NOT NULL CHECK (btrim(question_text) <> ''),
    response_text text,
    remediation_status text NOT NULL CHECK (remediation_status IN (
        'OPEN', 'RESPONDED', 'REMEDIATING', 'RETESTED_CLOSED'
    )),
    raised_by_actor uuid NOT NULL,
    responded_by_actor uuid,
    retested_by_actor uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, inquiry_ref),
    FOREIGN KEY (run, snapshot) REFERENCES reporting.snapshot(run, id),
    FOREIGN KEY (run, statement_version) REFERENCES reporting.statement_version(run, id),
    FOREIGN KEY (run, raised_by_actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, responded_by_actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, retested_by_actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE integration.channel_application (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    application_id text NOT NULL CHECK (btrim(application_id) <> ''),
    applicant_name text NOT NULL CHECK (btrim(applicant_name) <> ''),
    ownership_summary text NOT NULL CHECK (btrim(ownership_summary) <> ''),
    division text NOT NULL CHECK (division IN ('CONV', 'ISL')),
    status text NOT NULL CHECK (status IN ('DRAFT', 'HANDED_OFF_E01', 'PENDING_KYC', 'ACTIVATED')),
    beneficial_owners_resolved boolean NOT NULL DEFAULT true,
    submitted_by_actor uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, application_id),
    FOREIGN KEY (run, submitted_by_actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE integration.vault_custody_release (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    branch_id text NOT NULL CHECK (btrim(branch_id) <> ''),
    witness1 text NOT NULL CHECK (btrim(witness1) <> ''),
    witness2 text NOT NULL CHECK (btrim(witness2) <> '' AND witness2 <> witness1),
    amount_piastres bigint NOT NULL CHECK (amount_piastres >= 0),
    recorded_by_actor uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, recorded_by_actor) REFERENCES organization.actor(run, id)
);

CREATE TABLE integration.employee_workflow_action (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    action_code text NOT NULL CHECK (btrim(action_code) <> ''),
    detail_json jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(detail_json) = 'object'),
    actor uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);
