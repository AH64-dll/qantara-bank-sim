package bank.access;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class GrantBudgetTest {
    @Test
    void oneGrantSharesCapacityAcrossBooksUntilCairoMidnight() throws Exception {
        var access = new AccessService(AccessTestSupport.connectionSupplier());
        var org = access.organization();
        var start = Instant.parse("2026-03-01T08:00:00Z");
        var end = start.plusSeconds(172800);
        try (var tx = AccessTestSupport.openConnection()) {
            tx.setAutoCommit(false);
            UUID run = AccessTestSupport.createRun(tx, "cross-book-cap");
            UUID company = org.createCompany(tx, run, UUID.randomUUID(), "CR-CAP", "Synthetic", "ACTIVE");
            UUID maker = org.createPerson(tx, run, UUID.randomUUID(), "Maker", "ACTIVE", "maker");
            UUID reviewer = org.createPerson(tx, run, UUID.randomUUID(), "Verifier", "ACTIVE", "reviewer");
            UUID signer = org.createPerson(tx, run, UUID.randomUUID(), "Signer", "ACTIVE", "signer");
            UUID actor = org.createActor(tx, run, UUID.randomUUID(), "signer", signer, ActorKind.HUMAN, "ACTIVE");
            UUID conventional = UUID.randomUUID(), islamic = UUID.randomUUID();
            access.issueRoleGrant(tx, new RoleGrantSpec(run, UUID.randomUUID(), signer,
                    "COMPANY_SIGNATORY", "APPROVE_TRANSFER", "CORPORATE_PAYMENTS", "ORG-1",
                    GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null, 300_000L, 500_000L,
                    false, null, start, end, maker, reviewer, UUID.randomUUID(), null));
            for (Book book : Book.values()) {
                access.issueMandate(tx, new MandateSpec(run, UUID.randomUUID(), company, signer,
                        book == Book.CONV ? conventional : islamic, book, "APPROVE_TRANSFER", "ORG-1",
                        1L, 300_000L, 1, 1_000_000L, start, end, reviewer, UUID.randomUUID()));
            }
            tx.commit();
            var midnight = Instant.parse("2026-03-01T22:00:00Z");
            for (int i = 0; i < 3; i++) {
                var command = new ApprovalCommand(run, actor, UUID.randomUUID(), UUID.randomUUID(), 1, 1,
                        maker, company, i == 0 ? conventional : islamic, i == 0 ? Book.CONV : Book.ISL,
                        "APPROVE_TRANSFER", "CORPORATE_PAYMENTS", "ORG-1", 300_000L,
                        ApprovalDecision.APPROVE, midnight.plusSeconds(i - 2), start, UUID.randomUUID());
                if (i == 1) {
                    assertEquals(AccessDenialCode.DAILY_CAP_EXCEEDED,
                            assertThrows(AccessDeniedException.class, () -> access.recordApproval(tx, command)).code());
                    tx.rollback();
                } else {
                    assertTrue(access.recordApproval(tx, command).quorumMet());
                    tx.commit();
                }
            }
            try (var ps = tx.prepareStatement("""
                    SELECT count(*), sum(consumed) FROM controls.limit_bucket
                    WHERE run=? AND scope=? AND rule='GRANT_DAILY_CAP:APPROVE_TRANSFER'
                    """)) {
                ps.setObject(1, run);
                ps.setString(2, "GRANT:" + signer + ":ALL");
                try (var rows = ps.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(2, rows.getInt(1));
                    assertEquals(600_000L, rows.getLong(2));
                }
            }
        }
    }
}
