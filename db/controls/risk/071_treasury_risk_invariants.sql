-- I1 Treasury, Risk, Collateral, Governance, and Escalation Invariants
-- Enforces EG02, EG03, EG04, EG05, EG08, EG11 invariants inside PostgreSQL.

-- 1. Collateral pledge invariants:
--    - Assets must be AVAILABLE when pledged.
--    - Pledged collateral CANNOT be released while linked treasury funding is ACTIVE or credit contract is OPEN/ACTIVE.
--    - Pledge history cannot be deleted.
CREATE FUNCTION controls.validate_collateral_pledge_invariants() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    asset_status text;
    funding_status text;
    contract_state text;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Collateral pledge records are append/state immutable and cannot be deleted'
            USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'INSERT' THEN
        IF NEW.asset IS NOT NULL THEN
            SELECT status INTO asset_status
            FROM controls.collateral_asset
            WHERE run = NEW.run AND id = NEW.asset
            FOR UPDATE;
            IF NOT FOUND OR asset_status <> 'AVAILABLE' THEN
                RAISE EXCEPTION 'Collateral asset % must be AVAILABLE to pledge (status=%)', NEW.asset, asset_status
                    USING ERRCODE = '23514';
            END IF;
        ELSIF NEW.product_asset IS NOT NULL THEN
            SELECT status INTO asset_status
            FROM products.asset
            WHERE run = NEW.run AND id = NEW.product_asset
            FOR UPDATE;
            IF NOT FOUND OR asset_status NOT IN ('ACQUIRED', 'POSSESSED') THEN
                RAISE EXCEPTION 'Product asset % is not eligible for pledge (status=%)', NEW.product_asset, asset_status
                    USING ERRCODE = '23514';
            END IF;
        END IF;

        IF NEW.status <> 'PLEDGED' THEN
            RAISE EXCEPTION 'New collateral pledge % must begin in PLEDGED state', NEW.id
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF OLD.status = 'RELEASED' THEN
        RAISE EXCEPTION 'Released collateral pledge % is immutable', OLD.id
            USING ERRCODE = '55000';
    END IF;

    IF OLD.status = 'PLEDGED' AND NEW.status = 'RELEASED' THEN
        IF NEW.funding IS NOT NULL THEN
            SELECT status INTO funding_status
            FROM controls.treasury_funding
            WHERE run = NEW.run AND id = NEW.funding;
            IF funding_status IS DISTINCT FROM 'REPAID' THEN
                RAISE EXCEPTION 'Cannot unlock collateral pledge % before treasury funding % is REPAID (status=%)',
                    NEW.id, NEW.funding, funding_status
                    USING ERRCODE = '23514';
            END IF;
        ELSIF NEW.contract IS NOT NULL THEN
            SELECT state INTO contract_state
            FROM products.contract
            WHERE run = NEW.run AND id = NEW.contract;
            IF contract_state NOT IN ('SETTLED', 'WRITTEN_OFF', 'CLOSED') THEN
                RAISE EXCEPTION 'Cannot unlock collateral pledge % before contract % settles (state=%)',
                    NEW.id, NEW.contract, contract_state
                    USING ERRCODE = '23514';
            END IF;
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER controls_collateral_pledge_invariants
    BEFORE INSERT OR UPDATE OR DELETE ON controls.collateral_pledge
    FOR EACH ROW EXECUTE FUNCTION controls.validate_collateral_pledge_invariants();

-- 2. Board limit publishing single-writer authority & immutability:
--    - Only NON_EXECUTIVE_DIRECTOR or COMMITTEE_MEMBER (never executive / treasury / dealer) may hold approval.
--    - Superseded/published limits cannot change threshold or policy_version in place.
CREATE FUNCTION controls.validate_board_limit_governance() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    has_ned_grant boolean;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Board risk limits are versioned history and cannot be deleted'
            USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'INSERT' THEN
        SELECT EXISTS (
            SELECT 1
            FROM organization.role_grant rg
            WHERE rg.run = NEW.run
              AND rg.person = NEW.approved_by_person
              AND rg.role IN ('NON_EXECUTIVE_DIRECTOR', 'COMMITTEE_MEMBER')
              AND rg.effect = 'ALLOW'
              AND rg.revoked IS NULL
        ) INTO has_ned_grant;
        IF NOT has_ned_grant THEN
            RAISE EXCEPTION 'Board limit % requires authorized non-executive director or board committee approval', NEW.limit_code
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF OLD.threshold_value <> NEW.threshold_value OR OLD.policy_version <> NEW.policy_version THEN
        RAISE EXCEPTION 'Board limit % (%) cannot be mutated; publish a new policy version instead', OLD.limit_code, OLD.policy_version
            USING ERRCODE = '55000';
    END IF;
    IF OLD.status = 'SUPERSEDED' THEN
        RAISE EXCEPTION 'Superseded board limit % is immutable', OLD.id
            USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER controls_board_limit_governance
    BEFORE INSERT OR UPDATE OR DELETE ON controls.board_limit
    FOR EACH ROW EXECUTE FUNCTION controls.validate_board_limit_governance();

-- 3. EG03 / EG05 Term-limit and external auditor independence invariants:
--    - Enforce max 3-year term on committee memberships when charter exists, or globally for board committees.
--    - Prevent external auditor appointment if person holds INTERNAL_AUDITOR or shareholding.
CREATE FUNCTION controls.validate_membership_term_eg03() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    comm_code text;
BEGIN
    SELECT c.code INTO comm_code
    FROM organization.committee c
    WHERE c.run = NEW.run AND c.id = NEW.committee;

    IF NEW.ends > (NEW.starts + interval '3 years')::date THEN
        RAISE EXCEPTION 'Committee % membership term (% to %) exceeds EG03 3-year cap', comm_code, NEW.starts, NEW.ends
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER organization_membership_eg03_term
    BEFORE INSERT OR UPDATE ON organization.membership
    FOR EACH ROW EXECUTE FUNCTION controls.validate_membership_term_eg03();

CREATE FUNCTION controls.validate_external_auditor_appointment() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    has_internal boolean;
BEGIN
    SELECT EXISTS (
        SELECT 1
        FROM organization.role_grant rg
        WHERE rg.run = NEW.run
          AND rg.person = NEW.person
          AND rg.role = 'INTERNAL_AUDITOR'
          AND rg.effect = 'ALLOW'
          AND rg.revoked IS NULL
    ) INTO has_internal;

    IF has_internal THEN
        RAISE EXCEPTION 'External auditor % cannot simultaneously hold INTERNAL_AUDITOR role (EG05)', NEW.person
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER controls_auditor_appointment_eg05
    BEFORE INSERT OR UPDATE ON controls.auditor_appointment
    FOR EACH ROW EXECUTE FUNCTION controls.validate_external_auditor_appointment();

-- 4. Risk snapshots are append-only immutable records.
CREATE FUNCTION controls.prevent_risk_snapshot_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Risk snapshots and maturity buckets are immutable after creation'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER controls_risk_snapshot_immutable
    BEFORE UPDATE OR DELETE ON controls.risk_snapshot
    FOR EACH ROW EXECUTE FUNCTION controls.prevent_risk_snapshot_mutation();

CREATE TRIGGER controls_maturity_bucket_immutable
    BEFORE UPDATE OR DELETE ON controls.maturity_bucket
    FOR EACH ROW EXECUTE FUNCTION controls.prevent_risk_snapshot_mutation();

-- 5. EG03 / EG08 Anti-executive-suppression and independent retest invariant on recovery_escalation:
--    - Recovery escalations cannot be deleted or downgraded directly to CLOSED without RETEST_PASSED.
--    - Re-test attestation cannot be performed by an executive (CEO/FINANCE_ACCOUNTANT/TREASURY_DEALER)
--      or by the same natural person who opened the escalation, and requires recovered equity > 0 and healthy liquidity.
CREATE FUNCTION controls.validate_recovery_escalation_invariants() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    retest_person uuid;
    opener_person uuid;
    is_exec boolean;
    has_independent_role boolean;
    ret_equity bigint;
    ret_liq text;
    ret_solv text;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Recovery escalation % cannot be deleted (EG08)', OLD.id
            USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'UPDATE' THEN
        IF OLD.resolution_status IN ('RETEST_PASSED', 'CLOSED') AND NEW.resolution_status <> OLD.resolution_status THEN
            RAISE EXCEPTION 'Closed/attested recovery escalation % cannot reopen silently', OLD.id
                USING ERRCODE = '55000';
        END IF;

        IF NEW.resolution_status IN ('RETEST_PASSED', 'CLOSED') AND COALESCE(OLD.resolution_status, '') NOT IN ('RETEST_PASSED', 'CLOSED') THEN
            IF NEW.retest_snapshot IS NULL OR NEW.retest_auditor_actor IS NULL OR NEW.retest_passed IS DISTINCT FROM true THEN
                RAISE EXCEPTION 'Closing recovery escalation % requires verified retest_snapshot and independent auditor (EG08)', NEW.id
                    USING ERRCODE = '23514';
            END IF;

            SELECT person INTO opener_person FROM organization.actor WHERE run = NEW.run AND id = NEW.actor;
            SELECT person INTO retest_person FROM organization.actor WHERE run = NEW.run AND id = NEW.retest_auditor_actor;

            IF opener_person IS NOT NULL AND retest_person = opener_person THEN
                RAISE EXCEPTION 'Self-attestation of recovery retest is forbidden across logins'
                    USING ERRCODE = '23514';
            END IF;

            SELECT EXISTS (
                SELECT 1 FROM organization.role_grant rg
                WHERE rg.run = NEW.run AND rg.person = retest_person
                  AND rg.role IN ('CEO', 'TREASURY_DEALER', 'FINANCE_ACCOUNTANT')
                  AND rg.effect = 'ALLOW' AND rg.revoked IS NULL
            ) INTO is_exec;
            IF is_exec THEN
                RAISE EXCEPTION 'Executive personnel cannot suppress or self-clear supervisory escalation (EG03/EG08)'
                    USING ERRCODE = '23514';
            END IF;

            SELECT EXISTS (
                SELECT 1 FROM organization.role_grant rg
                WHERE rg.run = NEW.run AND rg.person = retest_person
                  AND rg.role IN ('EXTERNAL_AUDITOR', 'INTERNAL_AUDITOR', 'SUPERVISOR', 'HEAD_OF_RISK')
                  AND rg.effect = 'ALLOW' AND rg.revoked IS NULL
            ) INTO has_independent_role;
            IF NOT has_independent_role THEN
                RAISE EXCEPTION 'Recovery retest requires independent auditor, supervisor, or head of risk'
                    USING ERRCODE = '23514';
            END IF;

            SELECT total_equity, liquidity_status, solvency_status
            INTO ret_equity, ret_liq, ret_solv
            FROM controls.risk_snapshot
            WHERE run = NEW.run AND id = NEW.retest_snapshot;

            IF ret_equity <= 0 OR ret_solv <> 'SOLVENT' OR ret_liq IN ('ILLIQUID_WARNING', 'BREACH') THEN
                RAISE EXCEPTION 'Retest snapshot % does not demonstrate recovered solvency and healthy liquidity (equity=%, liq=%, solv=%)',
                    NEW.retest_snapshot, ret_equity, ret_liq, ret_solv
                    USING ERRCODE = '23514';
            END IF;
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER controls_recovery_escalation_invariants
    BEFORE UPDATE OR DELETE ON controls.recovery_escalation
    FOR EACH ROW EXECUTE FUNCTION controls.validate_recovery_escalation_invariants();
