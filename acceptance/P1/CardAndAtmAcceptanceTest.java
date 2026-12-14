package bank.payments.rails;

import static org.junit.jupiter.api.Assertions.*;

import bank.access.AccessService;
import bank.access.ScopeKind;
import bank.accounting.AccountPosition;
import bank.accounting.Book;
import bank.accounting.PositionService;
import bank.accounting.RebuildReport;
import bank.accounting.Side;
import bank.payments.rails.P1TestSupport.P1Fixture;
import bank.payments.rails.RailsModels.AtmSessionView;
import bank.payments.rails.RailsModels.CardAuthorizationView;
import bank.payments.rails.RailsModels.CardInstrument;
import bank.payments.rails.RailsModels.CardKind;
import bank.payments.rails.RailsModels.CardOperationResult;
import bank.payments.rails.RailsModels.CardStatus;
import bank.payments.rails.RailsModels.RailsContext;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * P1 Acceptance Tests: CD01 Virtual & Physical Debit Cards (J05) and CS02 ATM Service (J01/J02).
 */
public final class CardAndAtmAcceptanceTest {

    @Test
    void ticketP1CardFixtureAuthorize100Capture70Release30Refund20NetDebit50InBothBooks() throws Exception {
        AccessService access = P1TestSupport.newAccessService();
        CardService cards = new CardService(access);

        try (Connection conn = P1TestSupport.openConnection()) {
            P1Fixture fx = P1TestSupport.seedBaseRun(conn, access);

            for (Book book : new Book[]{Book.CONV, Book.ISL}) {
                UUID accountId = book == Book.CONV ? fx.convAccountId() : fx.islAccountId();
                RailsContext ctx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                        "req-cd01-" + book, "ORG-1", P1TestSupport.DAY_1_MORNING.plusSeconds(60));

                CardInstrument card = cards.issueCard(conn, ctx, accountId, CardKind.VIRTUAL_DEBIT,
                        "SIM-CARD-P1-" + book.name() + "-0001", LocalDate.of(2028, 12, 31), 50_000L);
                assertEquals(CardStatus.ISSUED, card.status());
                card = cards.activateCard(conn, ctx, card.id());
                assertEquals(CardStatus.ACTIVE, card.status());

                // Authorize 100 EGP (10,000 piastres)
                CardAuthorizationView auth = cards.authorize(conn, ctx, card.id(),
                        "AUTH-100-" + book.name(), "SIM-MERCHANT-1", 10_000L,
                        P1TestSupport.DAY_1_MORNING.plusSeconds(7200));
                AccountPosition afterAuth = PositionService.getPosition(conn, fx.runId(), accountId).orElseThrow();
                assertEquals(100_000L, afterAuth.booked());
                assertEquals(10_000L, afterAuth.reserved());
                assertEquals(90_000L, afterAuth.available());

                // Capture 70 EGP (7,000 piastres) without releasing yet, then explicitly release 30 EGP (3,000)
                CardOperationResult cap = cards.capture(conn, ctx, auth.id(), "CAP-70", 7_000L, false);
                assertFalse(cap.idempotentReplay());
                assertEquals(7_000L, cap.authorization().capturedPiastres());
                assertEquals(3_000L, cap.authorization().remainingHoldPiastres());

                // Adversarial: duplicate capture with same ref replays idempotently; conflicting amount rejected
                CardOperationResult capReplay = cards.capture(conn, ctx, auth.id(), "CAP-70", 7_000L, false);
                assertTrue(capReplay.idempotentReplay());
                assertEquals(cap.journalId(), capReplay.journalId());
                RailsException keyReused = assertThrows(RailsException.class,
                        () -> cards.capture(conn, ctx, auth.id(), "CAP-70", 6_500L, false));
                assertEquals(RailsErrorCode.KEY_REUSED, keyReused.code());

                // Release remaining 30 EGP (3,000 piastres)
                CardOperationResult rel = cards.releaseUnused(conn, ctx, auth.id(), "REL-30", 3_000L);
                assertEquals(3_000L, rel.authorization().releasedPiastres());
                assertEquals(0L, rel.authorization().remainingHoldPiastres());

                // Settle 70 EGP (2110 -> 1100)
                CardOperationResult settled = cards.settleCapture(conn, ctx, auth.id(), "STL-70", 7_000L, null);
                assertEquals(7_000L, settled.authorization().settledPiastres());
                assertEquals(0L, PeerRailService.glBalance(conn, fx.runId(), book, "2110", Side.C, null));

                // Refund 20 EGP (2,000 piastres) -> net debit 50 EGP (5,000 piastres)
                CardOperationResult ref = cards.refund(conn, ctx, auth.id(), "REF-20", 2_000L, null);
                assertEquals(2_000L, ref.authorization().refundedPiastres());

                AccountPosition endPos = PositionService.getPosition(conn, fx.runId(), accountId).orElseThrow();
                assertEquals(95_000L, endPos.booked(), "Net debit must be 50 EGP (5,000 piastres) from 1,000 EGP");
                assertEquals(0L, endPos.reserved());
                assertEquals(95_000L, endPos.available());

                // Adversarial: refund exceeding remaining net captured (5,000) is rejected
                RailsException overRefund = assertThrows(RailsException.class,
                        () -> cards.refund(conn, ctx, auth.id(), "REF-OVER", 5_001L, null));
                assertEquals(RailsErrorCode.REFUND_EXCEEDS_CAPTURED, overRefund.code());
            }

            RebuildReport rebuild = PositionService.verifyPositions(conn, fx.runId());
            assertTrue(rebuild.isClean(), "Rebuilt positions must match live positions");
            conn.commit();
        }
    }

    @Test
    void productsMdCd01FixtureAvailabilityProgressionFreezeAndExpiredHold() throws Exception {
        AccessService access = P1TestSupport.newAccessService();
        CardService cards = new CardService(access);

        try (Connection conn = P1TestSupport.openConnection()) {
            P1Fixture fx = P1TestSupport.seedBaseRun(conn, access);
            RailsContext ctx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-cd01-prod", "ORG-1", P1TestSupport.DAY_1_MORNING.plusSeconds(120));

            // Non-routable token check (EG01): reject real-looking PAN
            RailsException badToken = assertThrows(RailsException.class,
                    () -> cards.issueCard(conn, ctx, fx.convAccountId(), CardKind.PHYSICAL_DEBIT,
                            "4111111111111111", LocalDate.of(2028, 12, 31), 50_000L));
            assertEquals(RailsErrorCode.INVALID_TOKEN, badToken.code());

            CardInstrument card = cards.issueCard(conn, ctx, fx.convAccountId(), CardKind.PHYSICAL_DEBIT,
                    "SIM-CARD-CD01-PROD01", LocalDate.of(2028, 12, 31), 50_000L);
            card = cards.activateCard(conn, ctx, card.id());

            // PRODUCTS.md CD01: Start 1,000 EGP (100,000). Authorize 300 (30,000) -> avail 700 (70,000)
            CardAuthorizationView auth1 = cards.authorize(conn, ctx, card.id(), "AUTH-300", "SIM-M-2",
                    30_000L, P1TestSupport.DAY_1_MORNING.plusSeconds(3600));
            assertEquals(70_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().available());

            // Freeze card now: blocks NEW authorizations, while preserving valid prior obligation auth1!
            card = cards.freezeCard(conn, ctx, card.id());
            assertEquals(CardStatus.FROZEN, card.status());
            CardInstrument frozenCard = card;
            RailsException blockedNew = assertThrows(RailsException.class,
                    () -> cards.authorize(conn, ctx, frozenCard.id(), "AUTH-BLOCKED", "SIM-M-3",
                            1_000L, P1TestSupport.DAY_1_MORNING.plusSeconds(3600)));
            assertEquals(RailsErrorCode.CARD_NOT_ACTIVE, blockedNew.code());

            // Capture 220 EGP (22,000) as final (releaseRemainder=true) on the frozen card's prior auth -> avail 780 (78,000)
            cards.capture(conn, ctx, auth1.id(), "CAP-220", 22_000L, true);
            assertEquals(78_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().available());

            // Settle 220 & refund 20 (2,000) -> avail 800 (80,000)
            cards.settleCapture(conn, ctx, auth1.id(), "STL-220", 22_000L, null);
            CardOperationResult refund1 = cards.refund(conn, ctx, auth1.id(), "REF-DUP-20", 2_000L, null);
            assertFalse(refund1.idempotentReplay());
            assertEquals(80_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().available());

            // Duplicate refund ID leaves balance at 800 (80,000)
            CardOperationResult refundDup = cards.refund(conn, ctx, auth1.id(), "REF-DUP-20", 2_000L, null);
            assertTrue(refundDup.idempotentReplay());
            assertEquals(80_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().available());

            // Unfreeze and test expired hold adversarial check
            cards.activateCard(conn, ctx, card.id());
            Instant shortExpiry = P1TestSupport.DAY_1_MORNING.plusSeconds(300);
            CardAuthorizationView expAuth = cards.authorize(conn, ctx, card.id(), "AUTH-EXP", "SIM-M-4",
                    5_000L, shortExpiry);
            RailsContext afterExpiryCtx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-after-exp", "ORG-1", shortExpiry.plusSeconds(10));
            RailsException expiredCap = assertThrows(RailsException.class,
                    () -> cards.capture(conn, afterExpiryCtx, expAuth.id(), "CAP-LATE", 5_000L, true));
            assertEquals(RailsErrorCode.HOLD_EXPIRED, expiredCap.code());

            // Expiring frees unused remainder back to 80,000
            cards.expireAuthorizationHold(conn, afterExpiryCtx, expAuth.id(), "EXP-1");
            assertEquals(80_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().available());

            conn.commit();
        }
    }

    @Test
    void atmServiceLoadDispenseAndAmbiguousDispenseResolution() throws Exception {
        AccessService access = P1TestSupport.newAccessService();
        AtmService atm = new AtmService(access);

        try (Connection conn = P1TestSupport.openConnection()) {
            P1Fixture fx = P1TestSupport.seedBaseRun(conn, access);
            RailsContext opsCtx = new RailsContext(fx.runId(), fx.opsActorId(), UUID.randomUUID(),
                    "req-atm-1", "ORG-1", P1TestSupport.DAY_1_MORNING.plusSeconds(200));

            // Load 1,000 EGP (100,000 piastres) from vault -> transit -> ATM via J01
            atm.loadAtmFromVault(conn, opsCtx, fx.vaultConvId(), fx.atmConvId(), "SHIP-001", 100_000L);
            assertEquals(100_000L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "1030", Side.D, null));
            assertEquals(0L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "1040", Side.D, null));

            // Balance check
            AccountPosition bal = atm.checkBalance(conn, opsCtx, fx.convAccountId());
            assertEquals(100_000L, bal.available());

            // Normal ATM withdrawal of 200 EGP (20,000 piastres)
            AtmSessionView s1 = atm.reserveDispense(conn, opsCtx, fx.atmConvId(), fx.convAccountId(),
                    "ATM-TRM-001", 20_000L, P1TestSupport.DAY_1_MORNING.plusSeconds(3600));
            assertEquals(80_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().available());
            s1 = atm.confirmDispense(conn, opsCtx, s1.id());
            assertEquals("DISPENSED", s1.state());
            assertEquals(80_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());
            assertEquals(80_000L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "1030", Side.D, null));

            // Ambiguous dispense (100 EGP = 10,000 piastres) -> opens discrepancy case
            AtmSessionView amb1 = atm.reserveDispense(conn, opsCtx, fx.atmConvId(), fx.convAccountId(),
                    "ATM-TRM-AMB-1", 10_000L, P1TestSupport.DAY_1_MORNING.plusSeconds(3600));
            amb1 = atm.markAmbiguousDispense(conn, opsCtx, amb1.id(), fx.resolverActorId(), null);
            assertEquals("AMBIGUOUS_PENDING", amb1.state());
            assertNotNull(amb1.discrepancyCaseId());

            // Self-resolution by same initiator must be denied (SELF_APPROVAL)
            AtmSessionView amb1Ref = amb1;
            String termDigest1 = RailsAuthorization.sha256Hex("terminal-log-not-dispensed-1");
            RailsException selfResolve = assertThrows(RailsException.class,
                    () -> atm.resolveAmbiguousDispense(conn, opsCtx, amb1Ref.id(), "LOG-001", termDigest1, false));
            assertEquals(RailsErrorCode.SELF_APPROVAL, selfResolve.code());

            // Independent resolver confirms NOT dispensed -> hold released, booked stays 80,000
            RailsContext resCtx = new RailsContext(fx.runId(), fx.resolverActorId(), UUID.randomUUID(),
                    "req-atm-res1", "ORG-1", P1TestSupport.DAY_1_MORNING.plusSeconds(400));
            amb1 = atm.resolveAmbiguousDispense(conn, resCtx, amb1.id(), "LOG-001", termDigest1, false);
            assertEquals("RESOLVED_RELEASED", amb1.state());
            assertEquals(80_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().available());

            // Second ambiguous dispense (50 EGP = 5,000) -> independent resolver confirms DISPENSED -> posts 2010 -> 1030 once
            AtmSessionView amb2 = atm.reserveDispense(conn, opsCtx, fx.atmConvId(), fx.convAccountId(),
                    "ATM-TRM-AMB-2", 5_000L, P1TestSupport.DAY_1_MORNING.plusSeconds(3600));
            amb2 = atm.markAmbiguousDispense(conn, opsCtx, amb2.id(), fx.resolverActorId(), null);
            String termDigest2 = RailsAuthorization.sha256Hex("terminal-log-dispensed-2");
            amb2 = atm.resolveAmbiguousDispense(conn, resCtx, amb2.id(), "LOG-002", termDigest2, true);
            assertEquals("RESOLVED_DISPENSED", amb2.state());
            assertEquals(75_000L, PositionService.getPosition(conn, fx.runId(), fx.convAccountId()).orElseThrow().booked());
            assertEquals(75_000L, PeerRailService.glBalance(conn, fx.runId(), Book.CONV, "1030", Side.D, null));

            assertTrue(PositionService.verifyPositions(conn, fx.runId()).isClean());
            conn.commit();
        }
    }
}
