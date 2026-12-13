CREATE SCHEMA IF NOT EXISTS organization;

CREATE TABLE organization.person (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    alias text NOT NULL CHECK (btrim(alias) <> ''),
    status text NOT NULL CHECK (status IN ('ACTIVE', 'SUSPENDED', 'DEPARTED')),
    synthetic_ref text NOT NULL CHECK (btrim(synthetic_ref) <> ''),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, synthetic_ref)
);

CREATE TABLE organization.actor (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    subject text NOT NULL CHECK (btrim(subject) <> ''),
    person uuid,
    kind text NOT NULL CHECK (kind IN ('HUMAN', 'SERVICE', 'SYSTEM', 'SIMULATION_WORKER')),
    status text NOT NULL CHECK (status IN ('ACTIVE', 'REVOKED', 'SUSPENDED')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, subject),
    FOREIGN KEY (run, person) REFERENCES organization.person(run, id),
    CHECK (kind <> 'HUMAN' OR person IS NOT NULL)
);

CREATE INDEX idx_actor_person
    ON organization.actor (run, person)
    WHERE person IS NOT NULL;

CREATE TABLE organization.branch (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    code text NOT NULL CHECK (btrim(code) <> ''),
    region text NOT NULL CHECK (btrim(region) <> ''),
    parent uuid,
    status text NOT NULL CHECK (status IN ('ACTIVE', 'SUSPENDED', 'CLOSED')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, code),
    FOREIGN KEY (run, parent) REFERENCES organization.branch(run, id),
    CHECK (parent IS NULL OR parent <> id)
);

CREATE FUNCTION organization.check_branch_no_cycle() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    found_cycle boolean;
BEGIN
    IF NEW.parent IS NULL THEN
        RETURN NEW;
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('branch:' || NEW.run::text, 0));
    WITH RECURSIVE ancestors(id, parent) AS (
        SELECT b.id, b.parent
        FROM organization.branch b
        WHERE b.run = NEW.run AND b.id = NEW.parent
        UNION
        SELECT b.id, b.parent
        FROM organization.branch b
        JOIN ancestors a ON b.run = NEW.run AND b.id = a.parent
        WHERE a.id <> NEW.id
    )
    SELECT EXISTS (SELECT 1 FROM ancestors WHERE id = NEW.id) INTO found_cycle;
    IF found_cycle THEN
        RAISE EXCEPTION 'Branch hierarchy cycle detected for branch %', NEW.id
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_branch_no_cycle
    BEFORE INSERT OR UPDATE OF parent ON organization.branch
    FOR EACH ROW EXECUTE FUNCTION organization.check_branch_no_cycle();

CREATE TABLE organization.company (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    registry_ref text NOT NULL CHECK (btrim(registry_ref) <> ''),
    name text NOT NULL CHECK (btrim(name) <> ''),
    status text NOT NULL CHECK (status IN ('ACTIVE', 'SUSPENDED', 'CLOSED')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, registry_ref)
);

CREATE TABLE organization.ownership (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    company uuid NOT NULL,
    owner uuid,
    parent uuid,
    share numeric(24,12) NOT NULL CHECK (share > 0 AND share <= 1),
    effective date NOT NULL,
    until date,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, company) REFERENCES organization.company(run, id),
    FOREIGN KEY (run, owner) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, parent) REFERENCES organization.company(run, id),
    CHECK ((owner IS NOT NULL)::int + (parent IS NOT NULL)::int = 1),
    CHECK (parent IS NULL OR parent <> company),
    CHECK (until IS NULL OR until >= effective)
);

CREATE INDEX idx_ownership_company ON organization.ownership (run, company, effective);
CREATE INDEX idx_ownership_owner ON organization.ownership (run, owner) WHERE owner IS NOT NULL;
CREATE INDEX idx_ownership_parent ON organization.ownership (run, parent) WHERE parent IS NOT NULL;

CREATE FUNCTION organization.check_ownership_invariants() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    found_cycle boolean;
    max_total numeric(24,12);
BEGIN
    -- Serialize graph edits across different companies in the same run.
    PERFORM pg_advisory_xact_lock(hashtextextended('ownership:' || NEW.run::text, 0));
    -- Lock target company row to serialize concurrent ownership changes.
    PERFORM 1 FROM organization.company
    WHERE run = NEW.run AND id = NEW.company
    FOR UPDATE;

    IF NEW.parent IS NOT NULL THEN
        WITH RECURSIVE upstream(parent_id, active) AS (
            SELECT NEW.parent, daterange(NEW.effective, NEW.until, '[]')
            UNION
            SELECT o.parent, u.active * daterange(o.effective, o.until, '[]')
            FROM organization.ownership o
            JOIN upstream u ON o.run = NEW.run AND o.company = u.parent_id
            WHERE o.parent IS NOT NULL AND o.id <> NEW.id
              AND u.active && daterange(o.effective, o.until, '[]')
        )
        SELECT EXISTS (SELECT 1 FROM upstream WHERE parent_id = NEW.company) INTO found_cycle;
        IF found_cycle THEN
            RAISE EXCEPTION 'Corporate ownership cycle detected for company %', NEW.company
                USING ERRCODE = '23514';
        END IF;
    END IF;

    -- Validate total active share does not exceed 1.0 on any boundary date in the overlapping window.
    WITH candidates AS (
        SELECT o.effective AS check_date
        FROM organization.ownership o
        WHERE o.run = NEW.run
          AND o.company = NEW.company
          AND o.id <> NEW.id
          AND o.effective >= NEW.effective
          AND (NEW.until IS NULL OR o.effective <= NEW.until)
        UNION
        SELECT NEW.effective AS check_date
    ),
    totals AS (
        SELECT c.check_date,
               NEW.share + COALESCE((
                   SELECT SUM(o.share)
                   FROM organization.ownership o
                   WHERE o.run = NEW.run
                     AND o.company = NEW.company
                     AND o.id <> NEW.id
                     AND o.effective <= c.check_date
                     AND (o.until IS NULL OR o.until >= c.check_date)
               ), 0) AS total_share
        FROM candidates c
    )
    SELECT MAX(total_share) INTO max_total FROM totals;

    IF max_total > 1.000000000000 THEN
        RAISE EXCEPTION 'Total ownership share % exceeds 1.0 for company %', max_total, NEW.company
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_ownership_invariants
    BEFORE INSERT OR UPDATE ON organization.ownership
    FOR EACH ROW EXECUTE FUNCTION organization.check_ownership_invariants();

CREATE TABLE organization.role_grant (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    person uuid NOT NULL,
    role text NOT NULL CHECK (btrim(role) <> ''),
    action text NOT NULL CHECK (btrim(action) <> ''),
    purpose text NOT NULL CHECK (btrim(purpose) <> ''),
    policy text NOT NULL CHECK (btrim(policy) <> ''),
    effect text NOT NULL DEFAULT 'ALLOW' CHECK (effect IN ('ALLOW', 'DENY')),
    scope_kind text NOT NULL CHECK (scope_kind IN (
        'BRANCH', 'BOOK', 'BRANCH_BOOK', 'ACCOUNT', 'COMPANY', 'CASE', 'COMMITTEE', 'INSTITUTION', 'SELF'
    )),
    branch uuid,
    book text CHECK (book IS NULL OR book IN ('CONV', 'ISL')),
    object_ref uuid,
    ceiling bigint CHECK (ceiling IS NULL OR ceiling >= 0),
    daily_cap bigint CHECK (daily_cap IS NULL OR daily_cap >= 0),
    can_delegate boolean NOT NULL DEFAULT false,
    delegation_ceiling bigint CHECK (delegation_ceiling IS NULL OR delegation_ceiling >= 0),
    delegated_from uuid,
    effective timestamptz NOT NULL,
    until timestamptz,
    revoked timestamptz,
    issuer uuid NOT NULL,
    reviewer uuid NOT NULL,
    correlation uuid NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    FOREIGN KEY (run, delegated_from) REFERENCES organization.role_grant(run, id),
    FOREIGN KEY (run, issuer) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, reviewer) REFERENCES organization.person(run, id),
    CHECK (until IS NULL OR until > effective),
    CHECK (issuer <> reviewer),
    CHECK (person <> reviewer),
    CHECK (person <> issuer),
    CHECK (delegated_from IS NULL OR delegated_from <> id),
    CHECK (delegation_ceiling IS NULL OR ceiling IS NULL OR delegation_ceiling <= ceiling),
    CHECK (
        (scope_kind = 'BRANCH' AND branch IS NOT NULL AND book IS NULL AND object_ref IS NULL) OR
        (scope_kind = 'BOOK' AND branch IS NULL AND book IS NOT NULL AND object_ref IS NULL) OR
        (scope_kind = 'BRANCH_BOOK' AND branch IS NOT NULL AND book IS NOT NULL AND object_ref IS NULL) OR
        (scope_kind IN ('ACCOUNT', 'COMPANY', 'CASE', 'COMMITTEE', 'SELF') AND object_ref IS NOT NULL) OR
        (scope_kind = 'INSTITUTION' AND branch IS NULL AND book IS NULL AND object_ref IS NULL)
    )
);

CREATE INDEX idx_role_grant_person_role_eff
    ON organization.role_grant (run, person, role, effective);
CREATE INDEX idx_role_grant_person_action
    ON organization.role_grant (run, person, action, purpose, policy)
    WHERE revoked IS NULL;
CREATE INDEX idx_role_grant_delegated_from
    ON organization.role_grant (run, delegated_from)
    WHERE delegated_from IS NOT NULL;

CREATE FUNCTION organization.check_role_grant_delegation() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    parent_row organization.role_grant%ROWTYPE;
    parent_eff_ceiling bigint;
    found_cycle boolean;
BEGIN
    IF NEW.delegated_from IS NULL THEN
        RETURN NEW;
    END IF;

    -- Allow revoking a delegated grant even after its parent has already been revoked.
    IF TG_OP = 'UPDATE'
       AND NEW.revoked IS NOT NULL
       AND NEW.person = OLD.person
       AND NEW.role = OLD.role
       AND NEW.action = OLD.action
       AND NEW.purpose = OLD.purpose
       AND NEW.policy = OLD.policy
       AND NEW.effect = OLD.effect
       AND NEW.scope_kind = OLD.scope_kind
       AND NEW.branch IS NOT DISTINCT FROM OLD.branch
       AND NEW.book IS NOT DISTINCT FROM OLD.book
       AND NEW.object_ref IS NOT DISTINCT FROM OLD.object_ref
       AND NEW.ceiling IS NOT DISTINCT FROM OLD.ceiling
       AND NEW.daily_cap IS NOT DISTINCT FROM OLD.daily_cap
       AND NEW.delegated_from IS NOT DISTINCT FROM OLD.delegated_from
       AND NEW.effective = OLD.effective
       AND NEW.until IS NOT DISTINCT FROM OLD.until
       AND NEW.issuer = OLD.issuer
       AND NEW.reviewer = OLD.reviewer THEN
        RETURN NEW;
    END IF;

    SELECT * INTO parent_row
    FROM organization.role_grant
    WHERE run = NEW.run AND id = NEW.delegated_from;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Parent grant % not found in run %', NEW.delegated_from, NEW.run
            USING ERRCODE = '23503';
    END IF;

    IF parent_row.effect <> 'ALLOW' OR NOT parent_row.can_delegate THEN
        RAISE EXCEPTION 'Parent grant % does not allow delegation', NEW.delegated_from
            USING ERRCODE = '23514';
    END IF;

    IF parent_row.revoked IS NOT NULL THEN
        RAISE EXCEPTION 'Parent grant % is revoked', NEW.delegated_from
            USING ERRCODE = '23514';
    END IF;

    IF NEW.effect <> 'ALLOW' THEN
        RAISE EXCEPTION 'Delegated grant must have ALLOW effect'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.issuer <> parent_row.person THEN
        RAISE EXCEPTION 'Delegated grant issuer must match parent grant holder'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.action <> parent_row.action
       OR NEW.purpose <> parent_row.purpose
       OR NEW.policy <> parent_row.policy THEN
        RAISE EXCEPTION 'Delegated grant must match parent action, purpose and policy'
            USING ERRCODE = '23514';
    END IF;

    IF NEW.effective < parent_row.effective THEN
        RAISE EXCEPTION 'Delegated grant cannot start before parent grant'
            USING ERRCODE = '23514';
    END IF;

    IF parent_row.until IS NOT NULL AND (NEW.until IS NULL OR NEW.until > parent_row.until) THEN
        RAISE EXCEPTION 'Delegated grant cannot outlive parent grant'
            USING ERRCODE = '23514';
    END IF;

    -- Restrict delegation to narrower or equal scope.
    IF parent_row.scope_kind <> 'INSTITUTION' AND NEW.scope_kind = 'INSTITUTION' THEN
        RAISE EXCEPTION 'Delegated grant cannot widen scope to INSTITUTION'
            USING ERRCODE = '23514';
    END IF;
    IF parent_row.branch IS NOT NULL AND (NEW.branch IS NULL OR NEW.branch <> parent_row.branch) THEN
        RAISE EXCEPTION 'Delegated grant must preserve parent branch scope'
            USING ERRCODE = '23514';
    END IF;
    IF parent_row.book IS NOT NULL AND (NEW.book IS NULL OR NEW.book <> parent_row.book) THEN
        RAISE EXCEPTION 'Delegated grant must preserve parent book scope'
            USING ERRCODE = '23514';
    END IF;
    IF parent_row.object_ref IS NOT NULL AND (
        NEW.object_ref IS NULL OR NEW.object_ref <> parent_row.object_ref OR NEW.scope_kind <> parent_row.scope_kind
    ) THEN
        RAISE EXCEPTION 'Delegated grant must preserve parent object scope'
            USING ERRCODE = '23514';
    END IF;

    parent_eff_ceiling := COALESCE(parent_row.delegation_ceiling, parent_row.ceiling);
    IF parent_eff_ceiling IS NOT NULL AND (NEW.ceiling IS NULL OR NEW.ceiling > parent_eff_ceiling) THEN
        RAISE EXCEPTION 'Delegated grant ceiling exceeds parent delegation ceiling'
            USING ERRCODE = '23514';
    END IF;
    IF parent_row.daily_cap IS NOT NULL AND (NEW.daily_cap IS NULL OR NEW.daily_cap > parent_row.daily_cap) THEN
        RAISE EXCEPTION 'Delegated grant daily cap exceeds parent daily cap'
            USING ERRCODE = '23514';
    END IF;

    WITH RECURSIVE chain(id, parent_id, depth) AS (
        SELECT g.id, g.delegated_from, 1
        FROM organization.role_grant g
        WHERE g.run = NEW.run AND g.id = NEW.delegated_from
        UNION ALL
        SELECT g.id, g.delegated_from, c.depth + 1
        FROM organization.role_grant g
        JOIN chain c ON g.run = NEW.run AND g.id = c.parent_id
        WHERE c.depth < 64 AND c.id <> NEW.id
    )
    SELECT EXISTS (SELECT 1 FROM chain WHERE id = NEW.id OR (depth = 64 AND parent_id IS NOT NULL)) INTO found_cycle;
    IF found_cycle THEN
        RAISE EXCEPTION 'Delegation cycle detected for grant %', NEW.id
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_role_grant_delegation
    BEFORE INSERT OR UPDATE ON organization.role_grant
    FOR EACH ROW EXECUTE FUNCTION organization.check_role_grant_delegation();

CREATE TABLE organization.mandate (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    company uuid NOT NULL,
    person uuid NOT NULL,
    account uuid NOT NULL,
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    action text NOT NULL CHECK (btrim(action) <> ''),
    policy text NOT NULL DEFAULT 'ORG-1' CHECK (btrim(policy) <> ''),
    min_amount bigint NOT NULL DEFAULT 1 CHECK (min_amount > 0),
    ceiling bigint NOT NULL CHECK (ceiling >= min_amount),
    quorum integer NOT NULL CHECK (quorum > 0),
    daily_cap bigint CHECK (daily_cap IS NULL OR daily_cap > 0),
    effective timestamptz NOT NULL,
    until timestamptz,
    revoked timestamptz,
    verified_by uuid NOT NULL,
    correlation uuid NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, company) REFERENCES organization.company(run, id),
    FOREIGN KEY (run, person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, verified_by) REFERENCES organization.person(run, id),
    CHECK (until IS NULL OR until > effective),
    CHECK (verified_by <> person)
);

CREATE INDEX idx_mandate_company_account_action
    ON organization.mandate (run, company, account, action);

CREATE TABLE organization.approval (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    instruction uuid NOT NULL,
    revision uuid NOT NULL,
    revision_no integer NOT NULL CHECK (revision_no > 0),
    person uuid NOT NULL,
    actor uuid NOT NULL,
    maker_person uuid NOT NULL,
    mandate uuid,
    role_grant uuid,
    decision text NOT NULL CHECK (decision IN ('APPROVE', 'REJECT')),
    policy text NOT NULL CHECK (btrim(policy) <> ''),
    decided timestamptz NOT NULL,
    correlation uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, revision, person),
    FOREIGN KEY (run, person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    FOREIGN KEY (run, maker_person) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, mandate) REFERENCES organization.mandate(run, id),
    FOREIGN KEY (run, role_grant) REFERENCES organization.role_grant(run, id),
    CHECK (person <> maker_person),
    CHECK (mandate IS NOT NULL OR role_grant IS NOT NULL)
);

CREATE INDEX idx_approval_instruction
    ON organization.approval (run, instruction, revision_no);

CREATE FUNCTION organization.check_approval_actor() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    actor_person uuid;
    actor_status text;
    person_status text;
BEGIN
    SELECT a.person, a.status INTO actor_person, actor_status
    FROM organization.actor a
    WHERE a.run = NEW.run AND a.id = NEW.actor;

    IF NOT FOUND OR actor_person IS DISTINCT FROM NEW.person THEN
        RAISE EXCEPTION 'Approval actor % does not map to person % in run %', NEW.actor, NEW.person, NEW.run
            USING ERRCODE = '23514';
    END IF;

    IF actor_status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Approval actor % is not ACTIVE', NEW.actor
            USING ERRCODE = '23514';
    END IF;

    SELECT p.status INTO person_status
    FROM organization.person p
    WHERE p.run = NEW.run AND p.id = NEW.person;

    IF person_status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Approval person % is not ACTIVE', NEW.person
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_approval_actor
    BEFORE INSERT ON organization.approval
    FOR EACH ROW EXECUTE FUNCTION organization.check_approval_actor();

CREATE FUNCTION organization.reject_approval_mutation() RETURNS trigger
LANGUAGE plpgsql AS $fn$
BEGIN
    RAISE EXCEPTION 'organization.approval is append-only'
        USING ERRCODE = '23514';
END;
$fn$;

CREATE TRIGGER trg_approval_append_only
    BEFORE UPDATE OR DELETE ON organization.approval
    FOR EACH ROW EXECUTE FUNCTION organization.reject_approval_mutation();

CREATE TABLE organization.committee (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    code text NOT NULL CHECK (btrim(code) <> ''),
    mandate_version text NOT NULL CHECK (btrim(mandate_version) <> ''),
    quorum integer NOT NULL DEFAULT 1 CHECK (quorum > 0),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, code, mandate_version)
);

CREATE TABLE organization.membership (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    committee uuid NOT NULL,
    person uuid NOT NULL,
    role text NOT NULL CHECK (btrim(role) <> ''),
    starts date NOT NULL,
    ends date NOT NULL,
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'REVOKED', 'EXPIRED')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, committee) REFERENCES organization.committee(run, id),
    FOREIGN KEY (run, person) REFERENCES organization.person(run, id),
    CHECK (ends >= starts)
);

CREATE INDEX idx_membership_committee_starts
    ON organization.membership (run, committee, starts);

CREATE TABLE organization.meeting (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    committee uuid NOT NULL,
    convened timestamptz NOT NULL,
    minutes_digest text NOT NULL CHECK (minutes_digest ~ '^[a-f0-9]{64}$'),
    resolution text NOT NULL CHECK (btrim(resolution) <> ''),
    actor uuid,
    correlation uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    FOREIGN KEY (run, committee) REFERENCES organization.committee(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX idx_meeting_committee_convened
    ON organization.meeting (run, committee, convened);

CREATE TABLE organization.vote (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    meeting uuid NOT NULL,
    person uuid NOT NULL,
    capacity text NOT NULL CHECK (capacity IN (
        'VOTING_MEMBER', 'ATTENDEE', 'SECRETARY', 'EXTERNAL_AUDITOR', 'OBSERVER'
    )),
    conflict boolean NOT NULL DEFAULT false,
    decision text NOT NULL CHECK (decision IN ('FOR', 'AGAINST', 'ABSTAIN', 'RECUSED', 'ATTENDED')),
    correlation uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run, id),
    UNIQUE (run, meeting, person),
    FOREIGN KEY (run, meeting) REFERENCES organization.meeting(run, id),
    FOREIGN KEY (run, person) REFERENCES organization.person(run, id),
    CHECK (
        (capacity = 'VOTING_MEMBER' AND NOT conflict AND decision IN ('FOR', 'AGAINST', 'ABSTAIN')) OR
        (capacity = 'VOTING_MEMBER' AND conflict AND decision = 'RECUSED') OR
        (capacity <> 'VOTING_MEMBER' AND decision = 'ATTENDED')
    )
);
