-- D1. The earlier test profiles stop before these dependencies exist.
-- Validate existing rows as well as new writes. Never attach with NOT VALID.
ALTER TABLE integration.request_result
    ADD FOREIGN KEY (run, principal) REFERENCES organization.actor(run, id);

ALTER TABLE payments.instruction_revision ADD UNIQUE (run, instruction, id, revision);
ALTER TABLE organization.approval
    ADD FOREIGN KEY (run, instruction, revision, revision_no)
    REFERENCES payments.instruction_revision(run, instruction, id, revision);
ALTER TABLE organization.approval_round
    ADD FOREIGN KEY (run, revision) REFERENCES payments.instruction_revision(run, id);
ALTER TABLE accounts.position ADD FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id);
ALTER TABLE accounts.hold
    ADD FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    ADD FOREIGN KEY (run, instruction) REFERENCES payments.instruction(run, id);

ALTER TABLE payments.cash_unit ADD UNIQUE (run, id, branch, book);
ALTER TABLE ledger.gl_account ADD FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id);
ALTER TABLE ledger.period ADD FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id);
ALTER TABLE ledger.journal
    ADD FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    ADD FOREIGN KEY (run, revision) REFERENCES payments.instruction_revision(run, id);
ALTER TABLE ledger.reciprocal_pair
    ADD FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    ADD FOREIGN KEY (run, instruction) REFERENCES payments.instruction(run, id);
ALTER TABLE ledger.evidence_item ADD FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id);
ALTER TABLE ledger.line
    ADD FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    ADD FOREIGN KEY (run, branch) REFERENCES organization.branch(run, id),
    ADD FOREIGN KEY (run, servicing_branch) REFERENCES organization.branch(run, id),
    ADD FOREIGN KEY (run, account, book) REFERENCES accounts.account(run, id, book),
    ADD FOREIGN KEY (run, cash_unit, branch, book) REFERENCES payments.cash_unit(run, id, branch, book);
ALTER TABLE ledger.line_detail
    ADD FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id),
    ADD FOREIGN KEY (run, case_id) REFERENCES controls.case_record(run, id),
    ADD FOREIGN KEY (run, instruction) REFERENCES payments.instruction(run, id);
ALTER TABLE ledger.close_step ADD FOREIGN KEY (run, actor) REFERENCES organization.actor(run, id);

-- Keep the polymorphic grant scope and enforce the account target with a
-- generated projection. A non-account grant has no account reference.
ALTER TABLE organization.role_grant
    ADD COLUMN scoped_account uuid GENERATED ALWAYS AS
        (CASE WHEN scope_kind = 'ACCOUNT' THEN object_ref END) STORED,
    ADD FOREIGN KEY (run, scoped_account) REFERENCES accounts.account(run, id);
