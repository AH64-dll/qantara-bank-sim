-- P2 Products: Database-enforced dual-book contract invariants, Murabaha
-- acquisition->possession->sale ordering & single-sale protection, append-only
-- allocations/accruals/amendments, and serialized EG04 exposure cap checks.
-- Owned by Product lead (db/products/contracts/).

CREATE FUNCTION products.reject_fact_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Product fact record in %.% is append-only/immutable', TG_TABLE_SCHEMA, TG_TABLE_NAME
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER trg_ownership_event_immutable
    BEFORE UPDATE OR DELETE ON products.ownership_event
    FOR EACH ROW EXECUTE FUNCTION products.reject_fact_mutation();

CREATE TRIGGER trg_allocation_immutable
    BEFORE UPDATE OR DELETE ON products.allocation
    FOR EACH ROW EXECUTE FUNCTION products.reject_fact_mutation();

CREATE TRIGGER trg_accrual_log_immutable
    BEFORE UPDATE OR DELETE ON products.accrual_log
    FOR EACH ROW EXECUTE FUNCTION products.reject_fact_mutation();

CREATE TRIGGER trg_contract_amendment_immutable
    BEFORE UPDATE OR DELETE ON products.contract_amendment
    FOR EACH ROW EXECUTE FUNCTION products.reject_fact_mutation();

CREATE FUNCTION products.validate_contract_write() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    tpl_status text;
    tpl_from date;
    tpl_to date;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Product contract cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF TG_OP = 'INSERT' THEN
        SELECT status, valid_from, valid_to
        INTO tpl_status, tpl_from, tpl_to
        FROM products.template_version
        WHERE run = NEW.run AND id = NEW.template AND book = NEW.book
        FOR SHARE;

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Template % not found in book %', NEW.template, NEW.book USING ERRCODE = '23503';
        END IF;

        IF tpl_status <> 'EFFECTIVE' THEN
            RAISE EXCEPTION 'New contract requires EFFECTIVE template (status=%)', tpl_status
                USING ERRCODE = '23514';
        END IF;

        IF NEW.starts < tpl_from OR (tpl_to IS NOT NULL AND NEW.starts > tpl_to) THEN
            RAISE EXCEPTION 'Contract start date % is outside template validity [%..%]',
                NEW.starts, tpl_from, tpl_to
                USING ERRCODE = '23514';
        END IF;

        RETURN NEW;
    END IF;

    IF NEW.contract_ref <> OLD.contract_ref
       OR NEW.template <> OLD.template
       OR NEW.account <> OLD.account
       OR NEW.book <> OLD.book
       OR NEW.branch <> OLD.branch
       OR NEW.product_code <> OLD.product_code
       OR NEW.starts <> OLD.starts
       OR NEW.terms_digest <> OLD.terms_digest
       OR NEW.created_by <> OLD.created_by
       OR NEW.obligor_person IS DISTINCT FROM OLD.obligor_person
       OR NEW.obligor_company IS DISTINCT FROM OLD.obligor_company
       OR NEW.is_insider_exception <> OLD.is_insider_exception
       OR NEW.exception_resolution_digest IS DISTINCT FROM OLD.exception_resolution_digest
       OR NEW.exception_case_id IS DISTINCT FROM OLD.exception_case_id
       OR NEW.exception_approver IS DISTINCT FROM OLD.exception_approver THEN
        RAISE EXCEPTION 'Product contract immutable identity/terms cannot be altered' USING ERRCODE = '55000';
    END IF;

    -- Islamic Murabaha (IS01) agreed sale price and zero-interest rule are strictly immutable (no rate shock repricing).
    IF OLD.product_code = 'IS01' THEN
        IF NEW.rate IS NOT NULL THEN
            RAISE EXCEPTION 'Conventional interest rate is prohibited on Islamic Murabaha contract %', OLD.id
                USING ERRCODE = '23514';
        END IF;
        IF NEW.principal <> OLD.principal THEN
            RAISE EXCEPTION 'Agreed Murabaha sale price is immutable after execution (contract %)', OLD.id
                USING ERRCODE = '55000';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_contract_validate_write
    BEFORE INSERT OR UPDATE OR DELETE ON products.contract
    FOR EACH ROW EXECUTE FUNCTION products.validate_contract_write();

CREATE FUNCTION products.validate_asset_write() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Product asset cannot be deleted' USING ERRCODE = '55000';
    END IF;

    IF NEW.tag <> OLD.tag
       OR NEW.book <> OLD.book
       OR NEW.branch <> OLD.branch
       OR NEW.cost <> OLD.cost
       OR NEW.supplier_ref <> OLD.supplier_ref THEN
        RAISE EXCEPTION 'Product asset immutable identity/cost/branch/supplier cannot be altered' USING ERRCODE = '55000';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_asset_validate_write
    BEFORE UPDATE OR DELETE ON products.asset
    FOR EACH ROW EXECUTE FUNCTION products.validate_asset_write();

CREATE FUNCTION products.validate_ownership_event_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    asset_status text;
    acq_eff timestamptz;
    pos_eff timestamptz;
    prior_sale_exists boolean;
BEGIN
    SELECT status INTO asset_status
    FROM products.asset
    WHERE run = NEW.run AND id = NEW.asset
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Asset % not found in run %', NEW.asset, NEW.run
            USING ERRCODE = '23503';
    END IF;

    SELECT EXISTS (
        SELECT 1 FROM products.ownership_event
        WHERE run = NEW.run AND asset = NEW.asset AND kind = 'SALE'
    ) INTO prior_sale_exists;

    IF NEW.kind = 'ACQUISITION' THEN
        IF asset_status = 'SOLD' OR prior_sale_exists THEN
            RAISE EXCEPTION 'Asset % has already been sold and cannot record a new ACQUISITION', NEW.asset
                USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.kind = 'POSSESSION' THEN
        IF asset_status <> 'ACQUIRED' THEN
            RAISE EXCEPTION 'Asset % must be ACQUIRED before POSSESSION (status=%)', NEW.asset, asset_status
                USING ERRCODE = '23514';
        END IF;

        SELECT effective INTO acq_eff
        FROM products.ownership_event
        WHERE run = NEW.run AND asset = NEW.asset AND cycle = NEW.cycle AND kind = 'ACQUISITION';

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Asset % cycle % cannot record POSSESSION before ACQUISITION', NEW.asset, NEW.cycle
                USING ERRCODE = '23514';
        END IF;
        IF NEW.effective < acq_eff THEN
            RAISE EXCEPTION 'Possession effective time cannot precede acquisition time' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.kind = 'SALE' THEN
        IF prior_sale_exists OR asset_status = 'SOLD' THEN
            RAISE EXCEPTION 'Asset % has already been sold; duplicate SALE across any cycle is prohibited', NEW.asset
                USING ERRCODE = '23514';
        END IF;

        IF asset_status <> 'POSSESSED' THEN
            RAISE EXCEPTION 'Asset % must be POSSESSED before SALE (status=%)', NEW.asset, asset_status
                USING ERRCODE = '23514';
        END IF;

        SELECT effective INTO acq_eff
        FROM products.ownership_event
        WHERE run = NEW.run AND asset = NEW.asset AND cycle = NEW.cycle AND kind = 'ACQUISITION';

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Asset % cycle % cannot be sold before ACQUISITION', NEW.asset, NEW.cycle
                USING ERRCODE = '23514';
        END IF;

        SELECT effective INTO pos_eff
        FROM products.ownership_event
        WHERE run = NEW.run AND asset = NEW.asset AND cycle = NEW.cycle AND kind = 'POSSESSION';

        IF NOT FOUND THEN
            RAISE EXCEPTION 'Asset % cycle % cannot be sold before POSSESSION evidence', NEW.asset, NEW.cycle
                USING ERRCODE = '23514';
        END IF;

        IF NEW.effective < pos_eff THEN
            RAISE EXCEPTION 'Sale effective time cannot precede possession time' USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_ownership_event_sequence
    BEFORE INSERT ON products.ownership_event
    FOR EACH ROW EXECUTE FUNCTION products.validate_ownership_event_insert();

CREATE FUNCTION controls.validate_exposure_reservation_write() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    group_cap bigint;
    active_sum numeric;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Exposure reservation cannot be deleted' USING ERRCODE = '55000';
    END IF;

    -- Serialize concurrent facility approvals on the exposure group row.
    SELECT cap INTO group_cap
    FROM controls.exposure_group_limit
    WHERE run = NEW.run AND group_ref = NEW.group_ref
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Exposure group limit % not configured in run %', NEW.group_ref, NEW.run
            USING ERRCODE = '23503';
    END IF;

    IF NEW.status = 'ACTIVE' THEN
        SELECT COALESCE(SUM(amount::numeric), 0) INTO active_sum
        FROM controls.exposure_reservation
        WHERE run = NEW.run AND group_ref = NEW.group_ref AND status = 'ACTIVE' AND id <> NEW.id;

        IF active_sum + NEW.amount::numeric > group_cap::numeric THEN
            RAISE EXCEPTION 'Exposure group % cap % exceeded (active=% + requested=%)',
                NEW.group_ref, group_cap, active_sum, NEW.amount
                USING ERRCODE = '23514';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_exposure_reservation_cap
    BEFORE INSERT OR UPDATE OR DELETE ON controls.exposure_reservation
    FOR EACH ROW EXECUTE FUNCTION controls.validate_exposure_reservation_write();
