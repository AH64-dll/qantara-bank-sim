package bank.accounts;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.access.AccessPolicy;
import bank.access.AccessService;
import bank.access.AuditEventRecord;
import bank.access.GrantEffect;
import bank.access.RoleGrantSpec;
import bank.access.ScopeKind;
import bank.accounting.Book;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class TemplateGovernanceJdbcTest {

    @Test
    void approvedTemplatesAreImmutableAndEnforceIndependentReviewsAndEg12ShariaRules() throws Exception {
        AccessService access = AccountsTestSupport.newAccessService();
        TemplateService templates = new TemplateService(access);
        AccountService accounts = new AccountService(access, templates, new PartyService(access));

        try (Connection conn = AccountsTestSupport.openConnection()) {
            AccountsTestSupport.TestEnv env = AccountsTestSupport.bootstrapRun(conn, access);

            // 1. Draft -> independent RISK + FINANCE reviews -> activate CONV AC01 template.
            UUID convTemplateId = UUID.randomUUID();
            UUID createCorr = UUID.randomUUID();
            TemplateTerms convTerms = TemplateTerms.currentAccount(
                    OwnerType.INDIVIDUAL,
                    false,
                    Set.of(env.branchA()),
                    "disc.ac01.conv.en",
                    "disc.ac01.conv.ar",
                    List.of("BRANCH", "WEB"));

            TemplateVersionRecord draft = templates.createDraftTemplate(
                    conn, env.runId(), convTemplateId, AccountPolicy.PRODUCT_INDIVIDUAL_CURRENT, 1,
                    Book.CONV, convTerms, "J02-J04:v1",
                    LocalDate.of(2026, 3, 1), LocalDate.of(2026, 12, 31),
                    env.prodMgrActor(), AccountsTestSupport.BASE_INSTANT, createCorr);
            assertEquals(TemplateStatus.DRAFT, draft.status());
            assertEquals(env.prodMgrActor(), draft.actorId());
            assertEquals(createCorr, draft.correlationId());

            // Creator cannot self-review even from a second login mapped to the same person!
            UUID selfReviewCorr = UUID.randomUUID();
            AccountsTestSupport.grantInstitution(
                    access, conn, env.runId(), env.prodMgrPerson(), "PRODUCT_MANAGER",
                    AccountPolicy.ACTION_REVIEW_TEMPLATE, AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                    env.issuerPerson(), env.reviewerPerson(), UUID.randomUUID());
            conn.commit();

            AccessDeniedException selfReviewEx = assertThrows(AccessDeniedException.class, () ->
                    templates.recordReview(conn, env.runId(), UUID.randomUUID(), convTemplateId,
                            ReviewFunction.RISK, ReviewDecision.APPROVE, null,
                            env.prodMgrSecondActor(), AccountsTestSupport.BASE_INSTANT, selfReviewCorr));
            assertEquals(AccessDenialCode.SELF_APPROVAL, selfReviewEx.code());
            conn.rollback();

            // Verify autonomous denial audit persisted despite rollback.
            List<AuditEventRecord> selfReviewAudits = access.audit().listByCorrelation(conn, env.runId(), selfReviewCorr);
            assertTrue(selfReviewAudits.stream().anyMatch(e -> "DENY".equals(e.outcome())
                    && AccessDenialCode.SELF_APPROVAL.name().equals(e.reasonCode())));

            // Cannot activate without RISK and FINANCE reviews.
            AccountException missingReviewEx = assertThrows(AccountException.class, () ->
                    templates.activateTemplate(conn, env.runId(), convTemplateId, draft.version(),
                            env.approverActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.REVIEW_MISSING, missingReviewEx.code());
            conn.rollback();

            // Direct SQL must not bypass the same independent review requirement.
            for (String sql : List.of(
                    """
                    INSERT INTO products.template_version
                        (run,id,code,revision,book,terms,rule,valid_from,status,actor,correlation)
                    SELECT run,gen_random_uuid(),code,revision+1,book,terms,rule,valid_from,'APPROVED',actor,correlation
                    FROM products.template_version WHERE run=? AND id=?
                    """,
                    "UPDATE products.template_version SET status='EFFECTIVE', version=version+1 WHERE run=? AND id=?")) {
                try (var direct = conn.prepareStatement(sql)) {
                    direct.setObject(1, env.runId());
                    direct.setObject(2, convTemplateId);
                    assertEquals("23514", assertThrows(SQLException.class, direct::executeUpdate).getSQLState());
                }
                conn.rollback();
            }

            // Record distinct RISK and FINANCE approvals and activate.
            templates.recordReview(conn, env.runId(), UUID.randomUUID(), convTemplateId,
                    ReviewFunction.RISK, ReviewDecision.APPROVE, null,
                    env.riskActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            templates.recordReview(conn, env.runId(), UUID.randomUUID(), convTemplateId,
                    ReviewFunction.FINANCE, ReviewDecision.APPROVE, null,
                    env.financeActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());

            var reviewed = conn.setSavepoint();
            try (var edit = conn.prepareStatement("""
                    UPDATE products.template_version SET terms='{}', version=version+1
                    WHERE run=? AND id=?
                    """)) {
                edit.setObject(1, env.runId());
                edit.setObject(2, convTemplateId);
                assertEquals("55000", assertThrows(SQLException.class, edit::executeUpdate).getSQLState());
            }
            conn.rollback(reviewed);
            TemplateVersionRecord effective = templates.activateTemplate(
                    conn, env.runId(), convTemplateId, draft.version(),
                    env.approverActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            conn.commit();

            assertEquals(TemplateStatus.EFFECTIVE, effective.status());
            assertEquals(2L, effective.version());
            // Original creation actor and correlation evidence remain preserved!
            assertEquals(env.prodMgrActor(), effective.actorId());
            assertEquals(createCorr, effective.correlationId());

            // 2. Database enforces immutability of approved terms, rule, validity window, and creation actor/correlation.
            SQLException mutateTermsEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE products.template_version
                        SET terms = '{"tampered":true}'::jsonb, version = version + 1
                        WHERE run = ? AND id = ?
                        """)) {
                    ps.setObject(1, env.runId());
                    ps.setObject(2, convTemplateId);
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", mutateTermsEx.getSQLState());
            conn.rollback();

            SQLException mutateEvidenceEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE products.template_version
                        SET correlation = ?, version = version + 1
                        WHERE run = ? AND id = ?
                        """)) {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setObject(2, env.runId());
                    ps.setObject(3, convTemplateId);
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", mutateEvidenceEx.getSQLState());
            conn.rollback();

            SQLException deleteReviewEx = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM products.review WHERE run = ? AND template = ?")) {
                    ps.setObject(1, env.runId());
                    ps.setObject(2, convTemplateId);
                    ps.executeUpdate();
                }
            });
            assertEquals("55000", deleteReviewEx.getSQLState());
            conn.rollback();

            // 3. ISL template requires independent unexpired SHARIA review (EG12) and forbids overdraft.
            TemplateTerms invalidIslTerms = new TemplateTerms(
                    OwnerType.INDIVIDUAL, "EGP", true, Set.of(), true, 0L, 0L, "en", "ar", List.of("BRANCH"));
            AccountException islOverdraftEx = assertThrows(AccountException.class, () ->
                    templates.createDraftTemplate(conn, env.runId(), UUID.randomUUID(),
                            AccountPolicy.PRODUCT_INDIVIDUAL_CURRENT, 1, Book.ISL, invalidIslTerms, "J02-J04:v1",
                            LocalDate.of(2026, 3, 1), null,
                            env.prodMgrActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.INVALID_REQUEST, islOverdraftEx.code());
            conn.rollback();

            Instant shariaExpiry = AccountsTestSupport.BASE_INSTANT.plusSeconds(3600);
            TemplateVersionRecord islTemplate = AccountsTestSupport.createApprovedCurrentTemplate(
                    templates, conn, env, AccountPolicy.PRODUCT_INDIVIDUAL_CURRENT, 1,
                    Book.ISL, OwnerType.INDIVIDUAL, Set.of(env.branchA()),
                    LocalDate.of(2026, 3, 1), LocalDate.of(2026, 12, 31), shariaExpiry);
            conn.commit();

            // Open an ISL account BEFORE Sharia review expires -> succeeds.
            UUID customer1 = accounts.parties().createPerson(
                    conn, env.runId(), UUID.randomUUID(), "Customer One", "SYN-CUST-1-" + env.runId(),
                    env.branchA(), env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            OpenedAccount openedIsl = accounts.openIndividualAccount(
                    conn, env.runId(), UUID.randomUUID(), "ISL-ACC-001", env.branchA(), Book.ISL,
                    islTemplate.id(), customer1, AccountsTestSupport.BUSINESS_DATE,
                    env.officerActor(), env.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            conn.commit();
            assertEquals(AccountStatus.ACTIVE, openedIsl.account().status());

            // Attempt to open a NEW ISL account AFTER Sharia review expires -> rejected!
            AccountException expiredShariaEx = assertThrows(AccountException.class, () ->
                    accounts.openIndividualAccount(
                            conn, env.runId(), UUID.randomUUID(), "ISL-ACC-002", env.branchA(), Book.ISL,
                            islTemplate.id(), customer1, AccountsTestSupport.BUSINESS_DATE,
                            env.officerActor(), env.verifierActor(), shariaExpiry.plusSeconds(1), UUID.randomUUID()));
            assertEquals(AccountErrorCode.REVIEW_EXPIRED, expiredShariaEx.code());
            conn.rollback();

            // 4. Withdraw template -> blocks new accounts, preserves existing account, blocks retirement until closed.
            TemplateVersionRecord withdrawn = templates.withdrawTemplate(
                    conn, env.runId(), islTemplate.id(), islTemplate.version(),
                    env.approverActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            conn.commit();
            assertEquals(TemplateStatus.WITHDRAWN, withdrawn.status());

            AccountException withdrawnEx = assertThrows(AccountException.class, () ->
                    accounts.openIndividualAccount(
                            conn, env.runId(), UUID.randomUUID(), "ISL-ACC-003", env.branchA(), Book.ISL,
                            islTemplate.id(), customer1, AccountsTestSupport.BUSINESS_DATE,
                            env.officerActor(), env.verifierActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.TEMPLATE_NOT_APPROVED, withdrawnEx.code());
            conn.rollback();

            AccountException retireInUseEx = assertThrows(AccountException.class, () ->
                    templates.retireTemplate(conn, env.runId(), islTemplate.id(), withdrawn.version(),
                            env.approverActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccountErrorCode.TEMPLATE_IN_USE, retireInUseEx.code());
            conn.rollback();

            // Close existing account, then retirement succeeds!
            accounts.closeAccount(conn, env.runId(), openedIsl.account().id(), openedIsl.account().version(),
                    AccountsTestSupport.BUSINESS_DATE, "Customer requested close",
                    env.officerActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            TemplateVersionRecord retired = templates.retireTemplate(
                    conn, env.runId(), islTemplate.id(), withdrawn.version(),
                    env.approverActor(), AccountsTestSupport.BASE_INSTANT, UUID.randomUUID());
            conn.commit();
            assertEquals(TemplateStatus.RETIRED, retired.status());
        }
    }

    @Test
    void bookScopedGrantCannotCreateTemplateInOtherBook() throws Exception {
        AccessService access = AccountsTestSupport.newAccessService();
        TemplateService templates = new TemplateService(access);

        try (Connection conn = AccountsTestSupport.openConnection()) {
            AccountsTestSupport.TestEnv env = AccountsTestSupport.bootstrapRun(conn, access);
            UUID convOnlyPerson = access.organization().createPerson(
                    conn, env.runId(), UUID.randomUUID(), "CONV Only PM", "ACTIVE", "SYN-CONV-PM-" + env.runId());
            UUID convOnlyActor = access.organization().createActor(
                    conn, env.runId(), UUID.randomUUID(), "conv-pm-" + env.runId(),
                    convOnlyPerson, bank.access.ActorKind.HUMAN, "ACTIVE");
            access.issueRoleGrant(conn, new RoleGrantSpec(
                    env.runId(), UUID.randomUUID(), convOnlyPerson, "PRODUCT_MANAGER",
                    AccountPolicy.ACTION_CREATE_TEMPLATE, AccountPolicy.PURPOSE_PRODUCT_GOVERNANCE,
                    AccessPolicy.POLICY_ORG_1, GrantEffect.ALLOW, ScopeKind.BOOK,
                    null, bank.access.Book.CONV, null, null, null, false, null,
                    AccountsTestSupport.BASE_INSTANT.minusSeconds(60), null,
                    env.issuerPerson(), env.reviewerPerson(), UUID.randomUUID(), null));
            conn.commit();

            TemplateTerms terms = TemplateTerms.currentAccount(
                    OwnerType.INDIVIDUAL, true, null, "en", "ar", List.of("BRANCH"));
            AccessDeniedException denied = assertThrows(AccessDeniedException.class, () ->
                    templates.createDraftTemplate(conn, env.runId(), UUID.randomUUID(),
                            AccountPolicy.PRODUCT_INDIVIDUAL_CURRENT, 2, Book.ISL, terms, "J02-J04:v1",
                            LocalDate.of(2026, 3, 1), null,
                            convOnlyActor, AccountsTestSupport.BASE_INSTANT, UUID.randomUUID()));
            assertEquals(AccessDenialCode.SCOPE_MISMATCH, denied.code());
            conn.rollback();
        }
    }
}
