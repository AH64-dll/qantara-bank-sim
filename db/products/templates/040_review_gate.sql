-- ORG-1 / EG12. Enforce structural review evidence even for fixture imports.
-- TemplateService evaluates expiry against the simulated decision instant.
CREATE FUNCTION products.require_review_evidence() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'DRAFT' THEN
            RAISE EXCEPTION 'New product template must start as DRAFT' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF OLD.status = 'DRAFT'
       AND (NEW.terms, NEW.rule, NEW.valid_from, NEW.valid_to)
           IS DISTINCT FROM (OLD.terms, OLD.rule, OLD.valid_from, OLD.valid_to)
       AND EXISTS (SELECT FROM products.review WHERE run = OLD.run AND template = OLD.id) THEN
        RAISE EXCEPTION 'Reviewed terms require a new template revision' USING ERRCODE = '55000';
    END IF;

    IF NEW.status IN ('APPROVED', 'EFFECTIVE') THEN
        IF EXISTS (SELECT FROM products.review
                   WHERE run = NEW.run AND template = NEW.id AND decision = 'REJECT')
           OR NOT EXISTS (
               WITH approvals AS (
                   SELECT reviewer, function_code FROM products.review
                   WHERE run = NEW.run AND template = NEW.id AND decision = 'APPROVE'
               )
               SELECT FROM approvals risk
               JOIN approvals finance ON finance.function_code = 'FINANCE'
                   AND finance.reviewer <> risk.reviewer
               WHERE risk.function_code = 'RISK'
                 AND (NEW.book = 'CONV' OR EXISTS (
                     SELECT FROM approvals sharia WHERE sharia.function_code = 'SHARIA'
                       AND sharia.reviewer NOT IN (risk.reviewer, finance.reviewer)
                 ))
           ) THEN
            RAISE EXCEPTION 'Missing independent product approvals or rejected review' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_template_review_evidence
    BEFORE INSERT OR UPDATE ON products.template_version
    FOR EACH ROW EXECUTE FUNCTION products.require_review_evidence();
