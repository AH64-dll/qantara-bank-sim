-- Serialize signatories even before the first decision exists. The revision
-- terms are immutable across logins and independent of the authorization day.
CREATE TABLE organization.approval_round (
    run uuid NOT NULL REFERENCES integration.run(id),
    revision uuid NOT NULL,
    terms jsonb NOT NULL,
    terminal boolean NOT NULL DEFAULT false,
    PRIMARY KEY (run, revision)
);
