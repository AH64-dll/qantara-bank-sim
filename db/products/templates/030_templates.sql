-- D1 Accounts / Products: Scoped, approved, immutable product template versions and independent reviews.
-- Owned by Accounts (db/products/templates/). Depends on F1 integration.run and F3 organization.{actor,person}.
-- Controls: EG04, EG07, EG09, EG12 (proposed simulation rules under ORG-1).

CREATE SCHEMA IF NOT EXISTS products;

CREATE TABLE products.template_version (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    code text NOT NULL CHECK (btrim(code) <> ''),
    revision integer NOT NULL CHECK (revision > 0),
    book text NOT NULL CHECK (book IN ('CONV', 'ISL')),
    terms jsonb NOT NULL CHECK (jsonb_typeof(terms) = 'object'),
    rule text NOT NULL CHECK (btrim(rule) <> ''),
    valid_from date NOT NULL,
    valid_to date,
    status text NOT NULL CHECK (status IN ('DRAFT', 'APPROVED', 'EFFECTIVE', 'WITHDRAWN', 'RETIRED', 'REJECTED')),
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, code, book, revision),
    UNIQUE (run, id, book),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    CHECK (valid_to IS NULL OR valid_to >= valid_from)
);

CREATE INDEX idx_template_version_code_book_status
    ON products.template_version (run, code, book, status);
CREATE INDEX idx_template_version_validity
    ON products.template_version (run, status, valid_from, valid_to);

CREATE TABLE products.review (
    run uuid NOT NULL REFERENCES integration.run(id),
    id uuid NOT NULL,
    template uuid NOT NULL,
    function_code text NOT NULL CHECK (function_code IN ('RISK', 'FINANCE', 'SHARIA', 'APPROVAL')),
    reviewer uuid NOT NULL,
    decision text NOT NULL CHECK (decision IN ('APPROVE', 'REJECT')),
    expires timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    actor uuid NOT NULL,
    correlation uuid NOT NULL,
    PRIMARY KEY (run, id),
    UNIQUE (run, template, function_code, reviewer),
    FOREIGN KEY (run, template) REFERENCES products.template_version(run, id),
    FOREIGN KEY (run, reviewer) REFERENCES organization.person(run, id),
    FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id)
);

CREATE INDEX idx_products_review_template_function
    ON products.review (run, template, function_code);

CREATE FUNCTION products.validate_template_version_mutation() RETURNS trigger
LANGUAGE plpgsql AS $fn$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Product template version % cannot be deleted', OLD.id
            USING ERRCODE = '55000';
    END IF;

    IF NEW.run <> OLD.run
       OR NEW.id <> OLD.id
       OR NEW.code <> OLD.code
       OR NEW.revision <> OLD.revision
       OR NEW.book <> OLD.book
       OR NEW.actor <> OLD.actor
       OR NEW.correlation <> OLD.correlation
       OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'Template identity and creation actor/correlation evidence are immutable'
            USING ERRCODE = '55000';
    END IF;

    IF OLD.status IN ('RETIRED', 'REJECTED') THEN
        RAISE EXCEPTION 'Terminal template version % in status % cannot be modified', OLD.id, OLD.status
            USING ERRCODE = '55000';
    END IF;

    IF OLD.status <> 'DRAFT' THEN
        IF NEW.terms IS DISTINCT FROM OLD.terms
           OR NEW.rule <> OLD.rule
           OR NEW.valid_from <> OLD.valid_from
           OR NEW.valid_to IS DISTINCT FROM OLD.valid_to THEN
            RAISE EXCEPTION 'Approved or effective template version % terms, rule and validity window are immutable', OLD.id
                USING ERRCODE = '55000';
        END IF;
    END IF;

    IF OLD.status = 'DRAFT' AND NEW.status NOT IN ('DRAFT', 'APPROVED', 'EFFECTIVE', 'REJECTED') THEN
        RAISE EXCEPTION 'Invalid template status transition from DRAFT to %', NEW.status
            USING ERRCODE = '23514';
    ELSIF OLD.status = 'APPROVED' AND NEW.status NOT IN ('EFFECTIVE', 'WITHDRAWN', 'RETIRED') THEN
        RAISE EXCEPTION 'Invalid template status transition from APPROVED to %', NEW.status
            USING ERRCODE = '23514';
    ELSIF OLD.status = 'EFFECTIVE' AND NEW.status NOT IN ('WITHDRAWN', 'RETIRED') THEN
        RAISE EXCEPTION 'Invalid template status transition from EFFECTIVE to %', NEW.status
            USING ERRCODE = '23514';
    ELSIF OLD.status = 'WITHDRAWN' AND NEW.status <> 'RETIRED' THEN
        RAISE EXCEPTION 'Invalid template status transition from WITHDRAWN to %', NEW.status
            USING ERRCODE = '23514';
    END IF;

    IF NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'Template version must increment monotonically on update'
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_template_version_validate_mutation
    BEFORE UPDATE OR DELETE ON products.template_version
    FOR EACH ROW EXECUTE FUNCTION products.validate_template_version_mutation();

CREATE FUNCTION products.validate_review_insert() RETURNS trigger
LANGUAGE plpgsql AS $fn$
DECLARE
    tmpl_status text;
    tmpl_actor uuid;
    creator_person uuid;
    actor_person uuid;
    actor_status text;
    reviewer_status text;
BEGIN
    SELECT status, actor INTO tmpl_status, tmpl_actor
    FROM products.template_version
    WHERE run = NEW.run AND id = NEW.template
    FOR SHARE;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Template % not found in run %', NEW.template, NEW.run
            USING ERRCODE = '23503';
    END IF;

    IF tmpl_status <> 'DRAFT' THEN
        RAISE EXCEPTION 'Reviews can only be recorded on DRAFT template % (current status: %)', NEW.template, tmpl_status
            USING ERRCODE = '55000';
    END IF;

    SELECT a.person, a.status INTO actor_person, actor_status
    FROM organization.actor a
    WHERE a.run = NEW.run AND a.id = NEW.actor;

    IF NOT FOUND OR actor_person IS DISTINCT FROM NEW.reviewer THEN
        RAISE EXCEPTION 'Review actor % does not map to reviewer person % in run %', NEW.actor, NEW.reviewer, NEW.run
            USING ERRCODE = '23514';
    END IF;

    IF actor_status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Review actor % is not ACTIVE', NEW.actor
            USING ERRCODE = '23514';
    END IF;

    SELECT p.status INTO reviewer_status
    FROM organization.person p
    WHERE p.run = NEW.run AND p.id = NEW.reviewer;

    IF reviewer_status <> 'ACTIVE' THEN
        RAISE EXCEPTION 'Reviewer person % is not ACTIVE', NEW.reviewer
            USING ERRCODE = '23514';
    END IF;

    SELECT a.person INTO creator_person
    FROM organization.actor a
    WHERE a.run = NEW.run AND a.id = tmpl_actor;

    IF creator_person IS NOT NULL AND creator_person = NEW.reviewer THEN
        RAISE EXCEPTION 'Template creator cannot self-review template %', NEW.template
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$fn$;

CREATE TRIGGER trg_products_review_before_insert
    BEFORE INSERT ON products.review
    FOR EACH ROW EXECUTE FUNCTION products.validate_review_insert();

CREATE FUNCTION products.reject_review_mutation() RETURNS trigger
LANGUAGE plpgsql AS $fn$
BEGIN
    RAISE EXCEPTION 'products.review is append-only'
        USING ERRCODE = '55000';
END;
$fn$;

CREATE TRIGGER trg_products_review_append_only
    BEFORE UPDATE OR DELETE ON products.review
    FOR EACH ROW EXECUTE FUNCTION products.reject_review_mutation();
