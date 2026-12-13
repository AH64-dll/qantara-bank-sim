-- ORG-1 / EG03 EG05 EG07 EG09: Canonical roles, active authority parties,
-- overlapping-interval conflict checks across grants/memberships/mandates,
-- and person-scoped serialization of concurrent authority mutations.

CREATE FUNCTION organization.is_canonical_role(r text) RETURNS boolean
LANGUAGE sql IMMUTABLE AS $$
    SELECT r IN (
        'REGISTRAR',
        'BOARD_SECRETARY',
        'DIRECTOR',
        'NON_EXECUTIVE_DIRECTOR',
        'COMMITTEE_MEMBER',
        'CEO',
        'BUSINESS_HEAD',
        'HR_OFFICER',
        'REGIONAL_MANAGER',
        'RELATIONSHIP_OFFICER',
        'SERVICE_OFFICER',
        'IDENTITY_REVIEWER',
        'PRODUCT_MANAGER',
        'LOAN_OFFICER',
        'UNDERWRITER',
        'CREDIT_AUTHORITY',
        'COLLECTIONS_OFFICER',
        'TELLER',
        'HEAD_TELLER',
        'VAULT_CUSTODIAN',
        'BRANCH_MANAGER',
        'PAYMENT_OPERATOR',
        'SETTLEMENT_REVIEWER',
        'CARD_OFFICER',
        'DISPUTE_OFFICER',
        'SUPPORT_OFFICER',
        'CUSTOMER_RIGHTS_OFFICER',
        'TREASURY_DEALER',
        'TREASURY_REVIEWER',
        'FINANCE_ACCOUNTANT',
        'CONTROLLER',
        'RISK_ANALYST',
        'HEAD_OF_RISK',
        'COMPLIANCE_OFFICER',
        'HEAD_OF_COMPLIANCE',
        'AML_INVESTIGATOR',
        'AML_REPORTING_OFFICER',
        'LEGAL_REVIEWER',
        'PRIVACY_REVIEWER',
        'INTERNAL_AUDITOR',
        'EXTERNAL_AUDITOR',
        'ACCESS_ADMIN',
        'SERVICE_OPERATOR',
        'INDIVIDUAL_CUSTOMER',
        'COMPANY_ADMIN',
        'COMPANY_PREPARER',
        'COMPANY_SIGNATORY',
        'SUPERVISOR',
        'SIMULATED_PEER',
        'SIMULATION_CONTROLLER'
    );
$$;

CREATE FUNCTION organization.is_privileged_non_payment_role(r text) RETURNS boolean
LANGUAGE sql IMMUTABLE AS $$
    SELECT r IN (
        'ACCESS_ADMIN',
        'SERVICE_OPERATOR',
        'SIMULATION_CONTROLLER',
        'SUPERVISOR',
        'SIMULATED_PEER',
        'INTERNAL_AUDITOR',
        'EXTERNAL_AUDITOR'
    );
$$;

CREATE FUNCTION organization.is_operational_execution_role(r text) RETURNS boolean
LANGUAGE sql IMMUTABLE AS $$
    SELECT r IN (
        'TELLER',
        'HEAD_TELLER',
        'VAULT_CUSTODIAN',
        'BRANCH_MANAGER',
        'PAYMENT_OPERATOR',
        'SETTLEMENT_REVIEWER',
        'CARD_OFFICER',
        'DISPUTE_OFFICER',
        'RELATIONSHIP_OFFICER',
        'SERVICE_OFFICER',
        'TREASURY_DEALER',
        'TREASURY_REVIEWER',
        'LOAN_OFFICER',
        'UNDERWRITER',
        'CREDIT_AUTHORITY',
        'COLLECTIONS_OFFICER',
        'FINANCE_ACCOUNTANT',
        'CONTROLLER',
        'COMPANY_ADMIN',
        'COMPANY_PREPARER',
        'COMPANY_SIGNATORY',
        'INDIVIDUAL_CUSTOMER'
    );
$$;

CREATE FUNCTION organization.roles_conflict(r1 text, r2 text) RETURNS boolean
LANGUAGE sql IMMUTABLE AS $$
    SELECT (r1 = 'INTERNAL_AUDITOR' AND r2 = 'EXTERNAL_AUDITOR')
        OR (r1 = 'EXTERNAL_AUDITOR' AND r2 = 'INTERNAL_AUDITOR')
        OR (organization.is_privileged_non_payment_role(r1) AND organization.is_operational_execution_role(r2))
        OR (organization.is_operational_execution_role(r1) AND organization.is_privileged_non_payment_role(r2));
$$;

CREATE FUNCTION organization.is_privileged_prohibited_action(action text, purpose text) RETURNS boolean
LANGUAGE sql IMMUTABLE AS $$
    SELECT upper(btrim(COALESCE(purpose, ''))) IN (
               'CORPORATE_PAYMENTS',
               'CUSTOMER_PAYMENTS',
               'PAYMENT_OPERATIONS',
               'WIRE_PAYMENTS',
               'BRANCH_CASH_OPERATIONS',
               'BRANCH_OPS'
           )
        OR upper(btrim(COALESCE(action, ''))) IN (
               'SUBMIT_PAYROLL',
               'EDIT_PAYROLL',
               'APPROVE_PAYROLL',
               'SUBMIT_TRANSFER',
               'APPROVE_TRANSFER',
               'SUBMIT_WIRE',
               'APPROVE_WIRE',
               'CREATE_PAYMENT',
               'APPROVE_PAYMENT',
               'REQUEST_REVERSAL',
               'APPROVE_REVERSAL',
               'CANCEL_INSTRUCTION',
               'PLACE_HOLD',
               'CAPTURE_HOLD',
               'RELEASE_HOLD',
               'POST_JOURNAL',
               'APPROVE_ADJUSTMENT',
               'RELEASE_VAULT',
               'OPERATE_TILL',
               'OPEN_TILL',
               'CLOSE_TILL',
               'OPEN_CASH_UNIT',
               'CLOSE_CASH_UNIT',
               'OPENING_CASH',
               'CASH_DEPOSIT',
               'CASH_WITHDRAWAL',
               'DISBURSE_CASH',
               'RECORD_CASH_COUNT',
               'REVIEW_CASH_COUNT',
               'AUTHORIZE_CASH_EXCEPTION'
           )
        OR upper(btrim(COALESCE(action, ''))) LIKE 'APPROVE\_%' ESCAPE '\'
        OR upper(btrim(COALESCE(action, ''))) LIKE 'SUBMIT\_%' ESCAPE '\'
        OR upper(btrim(COALESCE(action, ''))) LIKE 'DISBURSE\_%' ESCAPE '\'
        OR upper(btrim(COALESCE(action, ''))) LIKE 'OPERATE\_%' ESCAPE '\'
        OR upper(btrim(COALESCE(action, ''))) LIKE '%\_HOLD' ESCAPE '\'
        OR upper(btrim(COALESCE(action, ''))) LIKE '%TILL%'
        OR upper(btrim(COALESCE(action, ''))) LIKE '%CASH%'
        OR upper(btrim(COALESCE(action, ''))) LIKE '%VAULT%'
        OR upper(btrim(COALESCE(action, ''))) LIKE '%WIRE%'
        OR upper(btrim(COALESCE(action, ''))) LIKE '%PAYROLL%'
        OR upper(btrim(COALESCE(action, ''))) LIKE '%PAYMENT%'
        OR upper(btrim(COALESCE(action, ''))) LIKE '%TRANSFER%'
        OR upper(btrim(COALESCE(action, ''))) LIKE '%JOURNAL%'
        OR upper(btrim(COALESCE(action, ''))) LIKE '%REVERSAL%';
$$;

ALTER TABLE organization.role_grant
    ADD CONSTRAINT chk_role_grant_canonical_role
    CHECK (organization.is_canonical_role(role));

ALTER TABLE organization.membership
    ADD CONSTRAINT chk_membership_canonical_role
    CHECK (organization.is_canonical_role(role));

CREATE FUNCTION organization.check_role_grant_authority_integrity() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    party_id uuid;
    party_status text;
    missing_party boolean := false;
    cand_start timestamptz;
    cand_end timestamptz;
    has_conflict boolean;
BEGIN
    -- Allow pure revocation updates without re-checking issuer/reviewer/grantee activity.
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

    IF NOT organization.is_canonical_role(NEW.role) THEN
        RAISE EXCEPTION 'Unknown or non-canonical role: %', NEW.role
            USING ERRCODE = '23514';
    END IF;

    -- Lock involved persons in deterministic ascending UUID order to serialize authority mutations.
    FOR party_id IN
        SELECT u FROM unnest(ARRAY[NEW.person, NEW.issuer, NEW.reviewer]) AS u
        GROUP BY u
        ORDER BY u ASC
    LOOP
        IF party_id = NEW.person THEN
            SELECT p.status INTO party_status
            FROM organization.person p
            WHERE p.run = NEW.run AND p.id = party_id
            FOR NO KEY UPDATE;
        ELSE
            SELECT p.status INTO party_status
            FROM organization.person p
            WHERE p.run = NEW.run AND p.id = party_id
            FOR SHARE;
        END IF;
        IF NOT FOUND THEN
            missing_party := true;
        ELSIF party_status <> 'ACTIVE' THEN
            RAISE EXCEPTION 'Role grant party % is not ACTIVE (status=%)', party_id, party_status
                USING ERRCODE = '23514';
        END IF;
    END LOOP;

    IF missing_party THEN
        RETURN NEW;
    END IF;

    IF NEW.effect <> 'ALLOW' OR NEW.revoked IS NOT NULL THEN
        RETURN NEW;
    END IF;

    IF organization.is_privileged_non_payment_role(NEW.role)
       AND organization.is_privileged_prohibited_action(NEW.action, NEW.purpose) THEN
        RAISE EXCEPTION 'Privileged role % cannot hold action % for purpose %', NEW.role, NEW.action, NEW.purpose
            USING ERRCODE = '23514';
    END IF;

    cand_start := NEW.effective;
    cand_end := COALESCE(NEW.until, 'infinity'::timestamptz);

    -- Check overlapping live ALLOW role_grant chains (including later starts).
    WITH RECURSIVE chain(root_id, cur_id, delegated_from, node_live, node_effective, node_until, depth) AS (
        SELECT g.id, g.id, g.delegated_from,
               (g.effect = 'ALLOW' AND g.revoked IS NULL),
               g.effective,
               COALESCE(g.until, 'infinity'::timestamptz),
               0
        FROM organization.role_grant g
        WHERE g.run = NEW.run AND g.person = NEW.person AND g.id <> NEW.id
        UNION ALL
        SELECT c.root_id, parent.id, parent.delegated_from,
               (c.node_live AND parent.effect = 'ALLOW' AND parent.revoked IS NULL),
               parent.effective,
               COALESCE(parent.until, 'infinity'::timestamptz),
               c.depth + 1
        FROM chain c
        JOIN organization.role_grant parent
          ON parent.run = NEW.run AND parent.id = c.delegated_from
        WHERE c.delegated_from IS NOT NULL AND c.depth < 64
    ),
    summary AS (
        SELECT root_id,
               BOOL_AND(node_live) AS all_live,
               MAX(node_effective) AS eff_start,
               MIN(node_until) AS eff_end
        FROM chain
        GROUP BY root_id
    )
    SELECT EXISTS (
        SELECT 1
        FROM organization.role_grant g
        JOIN summary s ON s.root_id = g.id
        WHERE g.run = NEW.run AND g.person = NEW.person
          AND s.all_live
          AND s.eff_start < s.eff_end
          AND s.eff_start < cand_end
          AND cand_start < s.eff_end
          AND (
              organization.roles_conflict(NEW.role, g.role)
              OR (organization.is_privileged_non_payment_role(g.role)
                  AND organization.is_privileged_prohibited_action(NEW.action, NEW.purpose))
              OR (organization.is_privileged_non_payment_role(NEW.role)
                  AND organization.is_privileged_prohibited_action(g.action, g.purpose))
          )
    ) INTO has_conflict;

    IF has_conflict THEN
        RAISE EXCEPTION 'Role grant % conflicts with overlapping role grant for person %', NEW.id, NEW.person
            USING ERRCODE = '23514';
    END IF;

    -- Check overlapping ACTIVE committee memberships.
    SELECT EXISTS (
        SELECT 1
        FROM organization.membership m
        WHERE m.run = NEW.run AND m.person = NEW.person AND m.status = 'ACTIVE'
          AND (m.starts::timestamp AT TIME ZONE 'Africa/Cairo') < cand_end
          AND ((m.ends + 1)::timestamp AT TIME ZONE 'Africa/Cairo') > cand_start
          AND (
              organization.roles_conflict(NEW.role, m.role)
              OR (organization.is_privileged_non_payment_role(m.role)
                  AND organization.is_privileged_prohibited_action(NEW.action, NEW.purpose))
          )
    ) INTO has_conflict;

    IF has_conflict THEN
        RAISE EXCEPTION 'Role grant % conflicts with overlapping committee membership for person %', NEW.id, NEW.person
            USING ERRCODE = '23514';
    END IF;

    -- Privileged non-payment roles cannot overlap an unrevoked signatory mandate.
    IF organization.is_privileged_non_payment_role(NEW.role) THEN
        SELECT EXISTS (
            SELECT 1
            FROM organization.mandate m
            WHERE m.run = NEW.run AND m.person = NEW.person AND m.revoked IS NULL
              AND m.effective < cand_end
              AND COALESCE(m.until, 'infinity'::timestamptz) > cand_start
        ) INTO has_conflict;

        IF has_conflict THEN
            RAISE EXCEPTION 'Privileged role grant % conflicts with overlapping mandate for person %', NEW.id, NEW.person
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_role_grant_authority_integrity
    BEFORE INSERT OR UPDATE ON organization.role_grant
    FOR EACH ROW EXECUTE FUNCTION organization.check_role_grant_authority_integrity();

CREATE FUNCTION organization.check_membership_authority_integrity() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    grantee_status text;
    cand_start timestamptz;
    cand_end timestamptz;
    has_conflict boolean;
BEGIN
    IF TG_OP = 'UPDATE'
       AND NEW.status <> 'ACTIVE'
       AND NEW.committee = OLD.committee
       AND NEW.person = OLD.person
       AND NEW.role = OLD.role
       AND NEW.starts = OLD.starts
       AND NEW.ends = OLD.ends THEN
        RETURN NEW;
    END IF;

    IF NOT organization.is_canonical_role(NEW.role) THEN
        RAISE EXCEPTION 'Unknown or non-canonical membership role: %', NEW.role
            USING ERRCODE = '23514';
    END IF;

    SELECT p.status INTO grantee_status
    FROM organization.person p
    WHERE p.run = NEW.run AND p.id = NEW.person
    FOR NO KEY UPDATE;

    IF NOT FOUND THEN
        RETURN NEW;
    END IF;

    IF grantee_status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Committee member person % is not ACTIVE (status=%)', NEW.person, grantee_status
            USING ERRCODE = '23514';
    END IF;

    IF NEW.status <> 'ACTIVE' THEN
        RETURN NEW;
    END IF;

    cand_start := (NEW.starts::timestamp AT TIME ZONE 'Africa/Cairo');
    cand_end := ((NEW.ends + 1)::timestamp AT TIME ZONE 'Africa/Cairo');

    WITH RECURSIVE chain(root_id, cur_id, delegated_from, node_live, node_effective, node_until, depth) AS (
        SELECT g.id, g.id, g.delegated_from,
               (g.effect = 'ALLOW' AND g.revoked IS NULL),
               g.effective,
               COALESCE(g.until, 'infinity'::timestamptz),
               0
        FROM organization.role_grant g
        WHERE g.run = NEW.run AND g.person = NEW.person
        UNION ALL
        SELECT c.root_id, parent.id, parent.delegated_from,
               (c.node_live AND parent.effect = 'ALLOW' AND parent.revoked IS NULL),
               parent.effective,
               COALESCE(parent.until, 'infinity'::timestamptz),
               c.depth + 1
        FROM chain c
        JOIN organization.role_grant parent
          ON parent.run = NEW.run AND parent.id = c.delegated_from
        WHERE c.delegated_from IS NOT NULL AND c.depth < 64
    ),
    summary AS (
        SELECT root_id,
               BOOL_AND(node_live) AS all_live,
               MAX(node_effective) AS eff_start,
               MIN(node_until) AS eff_end
        FROM chain
        GROUP BY root_id
    )
    SELECT EXISTS (
        SELECT 1
        FROM organization.role_grant g
        JOIN summary s ON s.root_id = g.id
        WHERE g.run = NEW.run AND g.person = NEW.person
          AND s.all_live
          AND s.eff_start < s.eff_end
          AND s.eff_start < cand_end
          AND cand_start < s.eff_end
          AND (
              organization.roles_conflict(NEW.role, g.role)
              OR (organization.is_privileged_non_payment_role(NEW.role)
                  AND organization.is_privileged_prohibited_action(g.action, g.purpose))
          )
    ) INTO has_conflict;

    IF has_conflict THEN
        RAISE EXCEPTION 'Membership % conflicts with overlapping role grant for person %', NEW.id, NEW.person
            USING ERRCODE = '23514';
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM organization.membership m
        WHERE m.run = NEW.run AND m.person = NEW.person AND m.id <> NEW.id AND m.status = 'ACTIVE'
          AND (m.starts::timestamp AT TIME ZONE 'Africa/Cairo') < cand_end
          AND ((m.ends + 1)::timestamp AT TIME ZONE 'Africa/Cairo') > cand_start
          AND organization.roles_conflict(NEW.role, m.role)
    ) INTO has_conflict;

    IF has_conflict THEN
        RAISE EXCEPTION 'Membership % conflicts with overlapping committee membership for person %', NEW.id, NEW.person
            USING ERRCODE = '23514';
    END IF;

    IF organization.is_privileged_non_payment_role(NEW.role) THEN
        SELECT EXISTS (
            SELECT 1
            FROM organization.mandate m
            WHERE m.run = NEW.run AND m.person = NEW.person AND m.revoked IS NULL
              AND m.effective < cand_end
              AND COALESCE(m.until, 'infinity'::timestamptz) > cand_start
        ) INTO has_conflict;

        IF has_conflict THEN
            RAISE EXCEPTION 'Privileged membership % conflicts with overlapping mandate for person %', NEW.id, NEW.person
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_membership_authority_integrity
    BEFORE INSERT OR UPDATE ON organization.membership
    FOR EACH ROW EXECUTE FUNCTION organization.check_membership_authority_integrity();

CREATE FUNCTION organization.check_mandate_authority_integrity() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    party_id uuid;
    party_status text;
    missing_party boolean := false;
    cand_start timestamptz;
    cand_end timestamptz;
    has_conflict boolean;
BEGIN
    IF TG_OP = 'UPDATE'
       AND NEW.revoked IS NOT NULL
       AND NEW.company = OLD.company
       AND NEW.person = OLD.person
       AND NEW.account = OLD.account
       AND NEW.book = OLD.book
       AND NEW.action = OLD.action
       AND NEW.policy = OLD.policy
       AND NEW.min_amount = OLD.min_amount
       AND NEW.ceiling = OLD.ceiling
       AND NEW.quorum = OLD.quorum
       AND NEW.daily_cap IS NOT DISTINCT FROM OLD.daily_cap
       AND NEW.effective = OLD.effective
       AND NEW.until IS NOT DISTINCT FROM OLD.until
       AND NEW.verified_by = OLD.verified_by THEN
        RETURN NEW;
    END IF;

    FOR party_id IN
        SELECT u FROM unnest(ARRAY[NEW.person, NEW.verified_by]) AS u
        GROUP BY u
        ORDER BY u ASC
    LOOP
        IF party_id = NEW.person THEN
            SELECT p.status INTO party_status
            FROM organization.person p
            WHERE p.run = NEW.run AND p.id = party_id
            FOR NO KEY UPDATE;
        ELSE
            SELECT p.status INTO party_status
            FROM organization.person p
            WHERE p.run = NEW.run AND p.id = party_id
            FOR SHARE;
        END IF;
        IF NOT FOUND THEN
            missing_party := true;
        ELSIF party_status <> 'ACTIVE' THEN
            RAISE EXCEPTION 'Mandate party % is not ACTIVE (status=%)', party_id, party_status
                USING ERRCODE = '23514';
        END IF;
    END LOOP;

    IF missing_party OR NEW.revoked IS NOT NULL THEN
        RETURN NEW;
    END IF;

    cand_start := NEW.effective;
    cand_end := COALESCE(NEW.until, 'infinity'::timestamptz);

    WITH RECURSIVE chain(root_id, cur_id, delegated_from, node_live, node_effective, node_until, depth) AS (
        SELECT g.id, g.id, g.delegated_from,
               (g.effect = 'ALLOW' AND g.revoked IS NULL),
               g.effective,
               COALESCE(g.until, 'infinity'::timestamptz),
               0
        FROM organization.role_grant g
        WHERE g.run = NEW.run AND g.person = NEW.person
        UNION ALL
        SELECT c.root_id, parent.id, parent.delegated_from,
               (c.node_live AND parent.effect = 'ALLOW' AND parent.revoked IS NULL),
               parent.effective,
               COALESCE(parent.until, 'infinity'::timestamptz),
               c.depth + 1
        FROM chain c
        JOIN organization.role_grant parent
          ON parent.run = NEW.run AND parent.id = c.delegated_from
        WHERE c.delegated_from IS NOT NULL AND c.depth < 64
    ),
    summary AS (
        SELECT root_id,
               BOOL_AND(node_live) AS all_live,
               MAX(node_effective) AS eff_start,
               MIN(node_until) AS eff_end
        FROM chain
        GROUP BY root_id
    )
    SELECT EXISTS (
        SELECT 1
        FROM organization.role_grant g
        JOIN summary s ON s.root_id = g.id
        WHERE g.run = NEW.run AND g.person = NEW.person
          AND s.all_live
          AND s.eff_start < s.eff_end
          AND s.eff_start < cand_end
          AND cand_start < s.eff_end
          AND organization.is_privileged_non_payment_role(g.role)
    ) INTO has_conflict;

    IF has_conflict THEN
        RAISE EXCEPTION 'Mandate % conflicts with overlapping privileged role grant for person %', NEW.id, NEW.person
            USING ERRCODE = '23514';
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM organization.membership m
        WHERE m.run = NEW.run AND m.person = NEW.person AND m.status = 'ACTIVE'
          AND (m.starts::timestamp AT TIME ZONE 'Africa/Cairo') < cand_end
          AND ((m.ends + 1)::timestamp AT TIME ZONE 'Africa/Cairo') > cand_start
          AND organization.is_privileged_non_payment_role(m.role)
    ) INTO has_conflict;

    IF has_conflict THEN
        RAISE EXCEPTION 'Mandate % conflicts with overlapping privileged membership for person %', NEW.id, NEW.person
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_mandate_authority_integrity
    BEFORE INSERT OR UPDATE ON organization.mandate
    FOR EACH ROW EXECUTE FUNCTION organization.check_mandate_authority_integrity();
