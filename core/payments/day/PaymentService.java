package bank.payments.day;

import bank.access.AccessDecision;
import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.access.ApprovalCommand;
import bank.access.ApprovalDecision;
import bank.access.ApprovalOutcome;
import bank.access.ScopedPrincipal;
import bank.accounting.AccountPosition;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.HoldRecord;
import bank.accounting.HoldService;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.MoneyMath;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PositionService;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.PostingResult;
import bank.accounting.ReciprocalPairRecord;
import bank.accounting.Side;
import bank.contracts.ApprovalRequest;
import bank.contracts.ApprovalResponse;
import bank.contracts.Entry;
import bank.contracts.Instruction;
import bank.contracts.Money;
import bank.contracts.PayrollItem;
import bank.contracts.PayrollRequest;
import bank.contracts.PayrollResponse;
import bank.contracts.Position;
import bank.contracts.ReversalRequest;
import bank.contracts.Statement;
import bank.contracts.TransferRequest;
import bank.integration.CommandStore;
import bank.payments.day.PaymentAuthorization.AccountInfo;
import bank.payments.day.PaymentAuthorization.PartyOwner;
import bank.payments.day.PaymentModels.*;
import bank.payments.day.PaymentRepository.InstructionRow;
import bank.payments.day.PaymentRepository.PayrollItemRow;
import bank.payments.day.PaymentRepository.RevisionRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;

/**
 * Reusable D1 payments service orchestrating cash operations (J01/J02), payroll submission/edit/approval,
 * same-book (J02) and cross-book (J03) transfers, maker/checker reversals, account holds/captures,
 * cash counts/variances, and authorized reads.
 *
 * <p>All mutating commands execute atomically inside {@link CommandStore} transactions with live scoped
 * re-authorization on every attempt (including retries), business-intent deduplication, physical cash
 * locks, daily cap &amp; version rechecks, sole ledger writes via {@link LedgerService}, and same-transaction
 * {@code integration.outbox} event emission.
 */
public final class PaymentService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String GL_CURRENT_DEPOSIT = "2010";
    private static final String GL_DUE_FROM_OTHER_BOOK = "1120";
    private static final String GL_DUE_TO_OTHER_BOOK = "2120";
    private static final String GL_PAID_IN_CAPITAL = "3010";

    private final DataSource dataSource;
    private final AccessService accessService;
    private final CommandStore commandStore;
    private final PaymentAuthorization auth;
    private final PaymentRepository repo;

    public PaymentService(DataSource dataSource) {
        this(dataSource, new AccessService(dataSource::getConnection));
    }

    public PaymentService(DataSource dataSource, AccessService accessService) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.accessService = Objects.requireNonNull(accessService, "accessService");
        this.commandStore = new CommandStore(dataSource);
        this.auth = new PaymentAuthorization(accessService);
        this.repo = new PaymentRepository();
    }

    // =========================================================================
    // 1. Cash Units, J01 Opening Cash & Cash Counts
    // =========================================================================

    public CashUnitView openCashUnit(PaymentContext ctx, OpenCashUnitRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        ObjectNode input = MAPPER.createObjectNode()
                .put("branchId", req.branchId().toString())
                .put("kind", req.kind().name())
                .put("code", req.code())
                .put("book", req.book().name());
        if (req.custodianActorId() != null) {
            input.put("custodianActorId", req.custodianActorId().toString());
        }

        CommandStore.Result res = executeCommand(ctx, "payments.cash_unit.open", input,
                tx -> auth.requireGrant(tx, ctx,
                        PaymentAuthorization.ACTION_OPEN_CASH_UNIT,
                        PaymentAuthorization.PURPOSE_BRANCH_CASH,
                        "BRANCH", req.branchId(), req.branchId(), req.book(), null),
                tx -> {
                    Optional<CashUnitView> existing = repo.findCashUnitByCode(
                            tx, ctx.runId(), req.branchId(), req.code(), req.book());
                    CashUnitView unit;
                    if (existing.isPresent()) {
                        unit = existing.get();
                        if (unit.kind() != req.kind()
                                || !Objects.equals(unit.custodianActorId(), req.custodianActorId())) {
                            throw new PaymentException(
                                    PaymentErrorCode.INTENT_CONFLICT,
                                    ctx.correlationId(),
                                    "code",
                                    "Cash unit already exists with different attributes");
                        }
                    } else {
                        UUID id = deterministicId("cash_unit", ctx.runId(),
                                req.branchId() + ":" + req.code() + ":" + req.book().name());
                        unit = repo.insertCashUnit(tx, ctx.runId(), id, req.branchId(), req.kind(),
                                req.code(), req.book(), req.custodianActorId(), ctx.actorId(), ctx.correlationId());
                        ObjectNode ev = MAPPER.createObjectNode()
                                .put("branchId", unit.branchId().toString())
                                .put("code", unit.code())
                                .put("book", unit.book().name())
                                .put("kind", unit.kind().name())
                                .put("correlationId", ctx.correlationId().toString());
                        repo.emitOutboxEvent(tx, ctx.runId(), unit.id(), "cash_unit.opened.v1",
                                unit.version(), ev, ctx.asOf());
                    }
                    return new CommandStore.Result(201, toCashUnitJson(unit));
                });
        return fromCashUnitJson(res.body());
    }

    public CashUnitView getCashUnit(PaymentContext ctx, UUID cashUnitId) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(cashUnitId, "cashUnitId");
        return executeRead(ctx, "payments.cash_unit.get", tx -> {
            CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), cashUnitId, false).orElseThrow(() ->
                    new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(), "cashUnitId",
                            "Cash unit not found in run"));
            auth.requireGrant(tx, ctx,
                    PaymentAuthorization.ACTION_VIEW_CASH_UNIT,
                    PaymentAuthorization.PURPOSE_BRANCH_CASH,
                    "BRANCH", unit.branchId(), unit.branchId(), unit.book(), null);
            return unit;
        });
    }

    public CashUnitView getCashUnitByCode(PaymentContext ctx, UUID branchId, String code, Book book) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(book, "book");
        return executeRead(ctx, "payments.cash_unit.getByCode", tx -> {
            CashUnitView unit = repo.findCashUnitByCode(tx, ctx.runId(), branchId, code, book).orElseThrow(() ->
                    new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(), "code",
                            "Cash unit not found in run"));
            auth.requireGrant(tx, ctx,
                    PaymentAuthorization.ACTION_VIEW_CASH_UNIT,
                    PaymentAuthorization.PURPOSE_BRANCH_CASH,
                    "BRANCH", unit.branchId(), unit.branchId(), unit.book(), null);
            return unit;
        });
    }

    /**
     * J01 opening cash funding for a cash unit (till/vault/ATM -> GL 3010 paid-in capital).
     * Atomically locks the cash unit, posts via {@link LedgerService}, increments physical cash balance,
     * and records {@code payment.posted.v1} in {@code integration.outbox}.
     */
    public CashOperationResult fundOpeningCash(PaymentContext ctx, OpeningCashRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        long amount = parsePositiveMoney(req.amount(), ctx.correlationId(), "amount");
        validateId(req.clientInstructionId(), ctx.correlationId(), "clientInstructionId");

        ObjectNode input = MAPPER.createObjectNode()
                .put("clientInstructionId", req.clientInstructionId())
                .put("cashUnitId", req.cashUnitId().toString())
                .put("amount", amount)
                .put("currency", MoneyMath.CURRENCY_EGP)
                .put("allocationKey", req.allocationKey());
        String creationHash = CommandStore.digest(input);

        AtomicReference<AccessDecision> decisionRef = new AtomicReference<>();
        CommandStore.Result res = executeCommand(ctx, "payments.cash.opening", input,
                tx -> {
                    CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), req.cashUnitId(), false).orElseThrow(() ->
                            new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(), "cashUnitId",
                                    "Cash unit not found in run"));
                    AccessDecision dec = auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_OPENING_CASH,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "BRANCH", unit.branchId(), unit.branchId(), unit.book(), amount);
                    decisionRef.set(dec);
                },
                tx -> {
                    ScopedPrincipal principal = auth.requireActiveHumanPrincipal(tx, ctx,
                            PaymentAuthorization.ACTION_OPENING_CASH,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "CASH_UNIT", req.cashUnitId());
                    UUID initiatingParty = principal.personId();

                    repo.acquireIntentLock(tx, ctx.runId(), initiatingParty,
                            InstructionKind.OPENING_CASH, req.clientInstructionId());
                    Optional<InstructionRow> existing = repo.findInstructionByIntent(
                            tx, ctx.runId(), initiatingParty, InstructionKind.OPENING_CASH, req.clientInstructionId());
                    if (existing.isPresent()) {
                        return replayCashOperation(tx, ctx, existing.get(), creationHash, null);
                    }

                    PeriodRecord period = requireOpenPeriod(tx, ctx);
                    CashUnitView unit = lockOpenCashUnit(tx, ctx, req.cashUnitId(), principal,
                            PaymentAuthorization.ACTION_OPENING_CASH);
                    auth.reserveRoleGrantDailyCapIfPresent(tx, ctx, decisionRef.get(),
                            PaymentAuthorization.ACTION_OPENING_CASH,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            amount);

                    UUID instructionId = UUID.randomUUID();
                    UUID revisionId = UUID.randomUUID();
                    repo.insertInstruction(tx, ctx.runId(), instructionId, InstructionKind.OPENING_CASH,
                            initiatingParty, "PERSON", req.clientInstructionId(), creationHash,
                            ctx.actorId(), InstructionState.DRAFT, null, ctx.actorId(), ctx.correlationId());
                    repo.insertRevision(tx, ctx.runId(), revisionId, instructionId, 1,
                            null, null, unit.id(), unit.branchId(), null,
                            amount, creationHash, ctx.policy(), "OPENING_CASH:" + req.allocationKey(),
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());

                    UUID evidenceId = LedgerService.createEvidence(
                            tx, ctx.runId(), "OPENING_ALLOCATION", req.allocationKey(), 1,
                            MoneyMath.sha256Hex("opening|" + ctx.runId() + "|" + unit.id() + "|" + amount),
                            "payments.day", ctx.actorId(), ctx.correlationId());

                    String effect = "opening:" + instructionId + ":r1";
                    PostingRequest postReq = new PostingRequest(
                            ctx.runId(), effect, JournalKind.ORDINARY, "J01:v1",
                            period.id(), revisionId, null, period.businessDate(), ctx.asOf(),
                            instructionId.toString(), MoneyMath.CURRENCY_EGP,
                            ctx.actorId(), ctx.correlationId(),
                            List.of(
                                    PostingLine.forCashUnit(unit.kind().glCode(), unit.book(),
                                            unit.branchId(), unit.id(), Side.D, amount),
                                    PostingLine.forGl(GL_PAID_IN_CAPITAL, unit.book(),
                                            unit.branchId(), Side.C, amount, LineDetailRef.evidence(evidenceId))
                            ));
                    PostingResult posted = postLedger(tx, postReq);
                    long newBalance = MoneyMath.addExact(unit.balancePiastres(), amount, "cashUnit.balance");
                    CashUnitView updatedUnit = repo.updateCashUnitBalance(
                            tx, ctx.runId(), unit.id(), newBalance, ctx.actorId(), ctx.correlationId());
                    InstructionRow updatedInst = repo.updateInstruction(tx, ctx.runId(), instructionId,
                            InstructionState.POSTED, 1, posted.journalId(), ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), instructionId, 1,
                            null, InstructionState.POSTED, "OPENING_CASH_POSTED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    repo.emitPaymentPostedOutbox(tx, ctx.runId(), instructionId, updatedInst.version(),
                            ctx.correlationId(), posted.journalId(), ctx.asOf(), period.businessDate());

                    CashOperationResult out = new CashOperationResult(
                            instructionId, 1, InstructionState.POSTED, posted.journalId(),
                            updatedUnit.id(), updatedUnit.balancePiastres(), null, null, true);
                    return new CommandStore.Result(201, toCashOpJson(out));
                });
        return fromCashOpJson(res.body());
    }

    /**
     * J02 cash deposit into an active customer account with physical cash lock on the cash unit.
     */
    public CashOperationResult depositCash(PaymentContext ctx, CashDepositRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        long amount = parsePositiveMoney(req.amount(), ctx.correlationId(), "amount");
        validateId(req.clientInstructionId(), ctx.correlationId(), "clientInstructionId");

        ObjectNode input = MAPPER.createObjectNode()
                .put("clientInstructionId", req.clientInstructionId())
                .put("cashUnitId", req.cashUnitId().toString())
                .put("accountReference", req.accountReference())
                .put("amount", amount)
                .put("currency", MoneyMath.CURRENCY_EGP);
        String creationHash = CommandStore.digest(input);

        AtomicReference<AccessDecision> decisionRef = new AtomicReference<>();
        CommandStore.Result res = executeCommand(ctx, "payments.cash.deposit", input,
                tx -> {
                    CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), req.cashUnitId(), false).orElseThrow(() ->
                            new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(), "cashUnitId",
                                    "Cash unit not found in run"));
                    AccountInfo acct = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.accountReference(), ctx.correlationId(), "accountReference");
                    AccessDecision dec = auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_CASH_DEPOSIT,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "BRANCH", unit.branchId(), unit.branchId(), acct.book(), amount);
                    decisionRef.set(dec);
                },
                tx -> {
                    ScopedPrincipal principal = auth.requireActiveHumanPrincipal(tx, ctx,
                            PaymentAuthorization.ACTION_CASH_DEPOSIT,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "CASH_UNIT", req.cashUnitId());
                    AccountInfo acct = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.accountReference(), ctx.correlationId(), "accountReference");
                    PartyOwner owner = auth.requireActiveOwner(
                            tx, ctx.runId(), acct.id(), ctx.asOf(), ctx.correlationId(), "accountReference");

                    repo.acquireIntentLock(tx, ctx.runId(), owner.partyId(),
                            InstructionKind.CASH_DEPOSIT, req.clientInstructionId());
                    Optional<InstructionRow> existing = repo.findInstructionByIntent(
                            tx, ctx.runId(), owner.partyId(), InstructionKind.CASH_DEPOSIT, req.clientInstructionId());
                    if (existing.isPresent()) {
                        return replayCashOperation(tx, ctx, existing.get(), creationHash, acct.reference());
                    }

                    PeriodRecord period = requireOpenPeriod(tx, ctx);
                    CashUnitView unit = lockOpenCashUnit(tx, ctx, req.cashUnitId(), principal,
                            PaymentAuthorization.ACTION_CASH_DEPOSIT);
                    if (unit.book() != acct.book()) {
                        throw new PaymentException(PaymentErrorCode.BOOK_MISMATCH, ctx.correlationId(), "cashUnitId",
                                "Cash unit book does not match account book");
                    }
                    auth.reserveRoleGrantDailyCapIfPresent(tx, ctx, decisionRef.get(),
                            PaymentAuthorization.ACTION_CASH_DEPOSIT,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            amount);
                    acct = lockAccountsForShare(tx, ctx.runId(), List.of(acct.id()), ctx.correlationId(), true, true)
                            .get(acct.id());

                    UUID instructionId = UUID.randomUUID();
                    UUID revisionId = UUID.randomUUID();
                    repo.insertInstruction(tx, ctx.runId(), instructionId, InstructionKind.CASH_DEPOSIT,
                            owner.partyId(), owner.partyKind(), req.clientInstructionId(), creationHash,
                            ctx.actorId(), InstructionState.DRAFT, null, ctx.actorId(), ctx.correlationId());
                    repo.insertRevision(tx, ctx.runId(), revisionId, instructionId, 1,
                            null, acct.id(), unit.id(), unit.branchId(), null,
                            amount, creationHash, ctx.policy(), "CASH_DEPOSIT",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());

                    String effect = "deposit:" + instructionId + ":r1";
                    PostingRequest postReq = new PostingRequest(
                            ctx.runId(), effect, JournalKind.ORDINARY, "J02:v1",
                            period.id(), revisionId, null, period.businessDate(), ctx.asOf(),
                            instructionId.toString(), MoneyMath.CURRENCY_EGP,
                            ctx.actorId(), ctx.correlationId(),
                            List.of(
                                    PostingLine.forCashUnit(unit.kind().glCode(), unit.book(),
                                            unit.branchId(), unit.id(), Side.D, amount),
                                    new PostingLine(GL_CURRENT_DEPOSIT, acct.book(),
                                            acct.branchId(), unit.branchId(), acct.id(), null,
                                            Side.C, amount, List.of())
                            ));
                    PostingResult posted = postLedger(tx, postReq);
                    long newBalance = MoneyMath.addExact(unit.balancePiastres(), amount, "cashUnit.balance");
                    CashUnitView updatedUnit = repo.updateCashUnitBalance(
                            tx, ctx.runId(), unit.id(), newBalance, ctx.actorId(), ctx.correlationId());
                    AccountPosition pos = PositionService.getPosition(tx, ctx.runId(), acct.id()).orElseThrow();
                    InstructionRow updatedInst = repo.updateInstruction(tx, ctx.runId(), instructionId,
                            InstructionState.POSTED, 1, posted.journalId(), ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), instructionId, 1,
                            null, InstructionState.POSTED, "CASH_DEPOSIT_POSTED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    repo.emitPaymentPostedOutbox(tx, ctx.runId(), instructionId, updatedInst.version(),
                            ctx.correlationId(), posted.journalId(), ctx.asOf(), period.businessDate());

                    CashOperationResult out = new CashOperationResult(
                            instructionId, 1, InstructionState.POSTED, posted.journalId(),
                            updatedUnit.id(), updatedUnit.balancePiastres(), acct.reference(), pos.booked(), true);
                    return new CommandStore.Result(201, toCashOpJson(out));
                });
        return fromCashOpJson(res.body());
    }

    /**
     * J02 cash withdrawal from an active customer account with physical cash lock on the cash unit.
     * Enforces both physical till/ATM cash sufficiency and customer available funds atomically.
     */
    public CashOperationResult withdrawCash(PaymentContext ctx, CashWithdrawalRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        long amount = parsePositiveMoney(req.amount(), ctx.correlationId(), "amount");
        validateId(req.clientInstructionId(), ctx.correlationId(), "clientInstructionId");

        ObjectNode input = MAPPER.createObjectNode()
                .put("clientInstructionId", req.clientInstructionId())
                .put("cashUnitId", req.cashUnitId().toString())
                .put("accountReference", req.accountReference())
                .put("amount", amount)
                .put("currency", MoneyMath.CURRENCY_EGP);
        String creationHash = CommandStore.digest(input);

        AtomicReference<AccessDecision> decisionRef = new AtomicReference<>();
        CommandStore.Result res = executeCommand(ctx, "payments.cash.withdrawal", input,
                tx -> {
                    CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), req.cashUnitId(), false).orElseThrow(() ->
                            new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(), "cashUnitId",
                                    "Cash unit not found in run"));
                    AccountInfo acct = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.accountReference(), ctx.correlationId(), "accountReference");
                    AccessDecision dec = auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_CASH_WITHDRAWAL,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "BRANCH", unit.branchId(), unit.branchId(), acct.book(), amount);
                    decisionRef.set(dec);
                },
                tx -> {
                    ScopedPrincipal principal = auth.requireActiveHumanPrincipal(tx, ctx,
                            PaymentAuthorization.ACTION_CASH_WITHDRAWAL,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "CASH_UNIT", req.cashUnitId());
                    AccountInfo acct = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.accountReference(), ctx.correlationId(), "accountReference");
                    PartyOwner owner = auth.requireActiveOwner(
                            tx, ctx.runId(), acct.id(), ctx.asOf(), ctx.correlationId(), "accountReference");

                    repo.acquireIntentLock(tx, ctx.runId(), owner.partyId(),
                            InstructionKind.CASH_WITHDRAWAL, req.clientInstructionId());
                    Optional<InstructionRow> existing = repo.findInstructionByIntent(
                            tx, ctx.runId(), owner.partyId(), InstructionKind.CASH_WITHDRAWAL, req.clientInstructionId());
                    if (existing.isPresent()) {
                        return replayCashOperation(tx, ctx, existing.get(), creationHash, acct.reference());
                    }

                    PeriodRecord period = requireOpenPeriod(tx, ctx);
                    CashUnitView unit = lockOpenCashUnit(tx, ctx, req.cashUnitId(), principal,
                            PaymentAuthorization.ACTION_CASH_WITHDRAWAL);
                    if (unit.book() != acct.book()) {
                        throw new PaymentException(PaymentErrorCode.BOOK_MISMATCH, ctx.correlationId(), "cashUnitId",
                                "Cash unit book does not match account book");
                    }
                    if (unit.balancePiastres() < amount) {
                        throw new PaymentException(PaymentErrorCode.INSUFFICIENT_CASH, ctx.correlationId(),
                                "cashUnitId", "Insufficient physical cash in cash unit");
                    }
                    auth.reserveRoleGrantDailyCapIfPresent(tx, ctx, decisionRef.get(),
                            PaymentAuthorization.ACTION_CASH_WITHDRAWAL,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            amount);
                    acct = lockAccountsForShare(tx, ctx.runId(), List.of(acct.id()), ctx.correlationId(), true, true)
                            .get(acct.id());

                    UUID instructionId = UUID.randomUUID();
                    UUID revisionId = UUID.randomUUID();
                    repo.insertInstruction(tx, ctx.runId(), instructionId, InstructionKind.CASH_WITHDRAWAL,
                            owner.partyId(), owner.partyKind(), req.clientInstructionId(), creationHash,
                            ctx.actorId(), InstructionState.DRAFT, null, ctx.actorId(), ctx.correlationId());
                    repo.insertRevision(tx, ctx.runId(), revisionId, instructionId, 1,
                            acct.id(), null, unit.id(), unit.branchId(), null,
                            amount, creationHash, ctx.policy(), "CASH_WITHDRAWAL",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());

                    String effect = "withdrawal:" + instructionId + ":r1";
                    PostingRequest postReq = new PostingRequest(
                            ctx.runId(), effect, JournalKind.ORDINARY, "J02:v1",
                            period.id(), revisionId, null, period.businessDate(), ctx.asOf(),
                            instructionId.toString(), MoneyMath.CURRENCY_EGP,
                            ctx.actorId(), ctx.correlationId(),
                            List.of(
                                    new PostingLine(GL_CURRENT_DEPOSIT, acct.book(),
                                            acct.branchId(), unit.branchId(), acct.id(), null,
                                            Side.D, amount, List.of()),
                                    PostingLine.forCashUnit(unit.kind().glCode(), unit.book(),
                                            unit.branchId(), unit.id(), Side.C, amount)
                            ));
                    PostingResult posted = postLedger(tx, postReq);
                    long newBalance = MoneyMath.subtractExact(unit.balancePiastres(), amount, "cashUnit.balance");
                    CashUnitView updatedUnit = repo.updateCashUnitBalance(
                            tx, ctx.runId(), unit.id(), newBalance, ctx.actorId(), ctx.correlationId());
                    AccountPosition pos = PositionService.getPosition(tx, ctx.runId(), acct.id()).orElseThrow();
                    InstructionRow updatedInst = repo.updateInstruction(tx, ctx.runId(), instructionId,
                            InstructionState.POSTED, 1, posted.journalId(), ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), instructionId, 1,
                            null, InstructionState.POSTED, "CASH_WITHDRAWAL_POSTED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    repo.emitPaymentPostedOutbox(tx, ctx.runId(), instructionId, updatedInst.version(),
                            ctx.correlationId(), posted.journalId(), ctx.asOf(), period.businessDate());

                    CashOperationResult out = new CashOperationResult(
                            instructionId, 1, InstructionState.POSTED, posted.journalId(),
                            updatedUnit.id(), updatedUnit.balancePiastres(), acct.reference(), pos.booked(), true);
                    return new CommandStore.Result(201, toCashOpJson(out));
                });
        return fromCashOpJson(res.body());
    }

    /**
     * Records an independent physical cash count (CHART.md J12: counting alone posts nothing).
     * When counted != expected, opens a discrepancy case in {@code controls.case_record} and marks the count
     * {@code VARIANCE_OPEN} so close workflows can block clean close pending independent review.
     */
    public CashCountView recordCashCount(PaymentContext ctx, CashCountRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        ObjectNode input = MAPPER.createObjectNode()
                .put("cashUnitId", req.cashUnitId().toString())
                .put("businessDate", req.businessDate().toString())
                .put("attempt", req.attempt())
                .put("countedPiastres", req.countedPiastres());

        CommandStore.Result res = executeCommand(ctx, "payments.cash_count.record", input,
                tx -> {
                    CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), req.cashUnitId(), false).orElseThrow(() ->
                            new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(), "cashUnitId",
                                    "Cash unit not found in run"));
                    auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_RECORD_CASH_COUNT,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "BRANCH", unit.branchId(), unit.branchId(), unit.book(), null);
                },
                tx -> {
                    // Count the balance only while the requested date is open.
                    // A cached retry returns before this gate, even after rollover.
                    try (var period = tx.prepareStatement("""
                            SELECT 1 FROM ledger.period
                            WHERE run=? AND business_date=? AND state='OPEN' FOR SHARE
                            """)) {
                        period.setObject(1, ctx.runId());
                        period.setObject(2, req.businessDate());
                        try (var rows = period.executeQuery()) {
                            if (!rows.next()) {
                                throw new PaymentException(PaymentErrorCode.PERIOD_CLOSED, ctx.correlationId(),
                                        "businessDate", "Cash count requires the open business date");
                            }
                        }
                    }
                    ScopedPrincipal counter = auth.requireActiveHumanPrincipal(tx, ctx,
                            PaymentAuthorization.ACTION_RECORD_CASH_COUNT,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "CASH_UNIT", req.cashUnitId());
                    CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), req.cashUnitId(), true).orElseThrow(() ->
                            new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(), "cashUnitId",
                                    "Cash unit not found in run"));
                    long expected = unit.balancePiastres();
                    long variance = MoneyMath.subtractExact(req.countedPiastres(), expected, "cashCount.variance");
                    UUID countId = UUID.randomUUID();
                    UUID caseId = null;
                    String status = "MATCHED";
                    if (variance != 0L) {
                        status = "VARIANCE_OPEN";
                        caseId = UUID.randomUUID();
                        accessService.organization().openCase(
                                tx, ctx.runId(), caseId, "CASH_VARIANCE", unit.id(),
                                ctx.actorId(), PaymentAuthorization.PURPOSE_BRANCH_CASH,
                                "OPEN", ctx.asOf(), null, ctx.correlationId());
                    }
                    CashCountView view = repo.insertCashCount(tx, ctx.runId(), countId, unit.id(),
                            req.businessDate(), req.attempt(), expected, req.countedPiastres(), variance,
                            counter.personId(), caseId, status, ctx.actorId(), ctx.correlationId());
                    ObjectNode ev = MAPPER.createObjectNode()
                            .put("cashCountId", view.id().toString())
                            .put("cashUnitId", unit.id().toString())
                            .put("businessDate", req.businessDate().toString())
                            .put("expectedPiastres", expected)
                            .put("countedPiastres", req.countedPiastres())
                            .put("variancePiastres", variance)
                            .put("status", status)
                            .put("correlationId", ctx.correlationId().toString());
                    if (caseId != null) {
                        ev.put("discrepancyCaseId", caseId.toString());
                    }
                    String eventKind = variance == 0L ? "cash_count.recorded.v1" : "cash_count.variance.v1";
                    repo.emitOutboxEvent(tx, ctx.runId(), countId, eventKind,
                            view.version(), ev, ctx.asOf());
                    return new CommandStore.Result(201, toCashCountJson(view));
                });
        return fromCashCountJson(res.body());
    }

    /**
     * Independent review of a recorded cash count / variance. Enforces counter != reviewer across all logins.
     */
    public CashCountView reviewCashCount(PaymentContext ctx, CashCountReviewRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        String note = req.note();
        if (note == null || note.codePointCount(0, note.length()) > 500
                || note.codePoints().allMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0xfeff)
                || note.codePoints().anyMatch(c -> c == 0 || Character.getType(c) == Character.SURROGATE)) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "note", "A review note of up to 500 characters is required");
        }
        ObjectNode input = MAPPER.createObjectNode()
                .put("cashCountId", req.cashCountId().toString())
                .put("note", note);

        CommandStore.Result res = executeCommand(ctx, "payments.cash_count.review", input,
                tx -> {
                    CashCountView count = repo.findCashCount(tx, ctx.runId(), req.cashCountId(), false)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "cashCountId", "Cash count not found in run"));
                    CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), count.cashUnitId(), false).orElseThrow();
                    auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_REVIEW_CASH_COUNT,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "BRANCH", unit.branchId(), unit.branchId(), unit.book(), null);
                    ScopedPrincipal reviewer = auth.requireActiveHumanPrincipal(tx, ctx,
                            PaymentAuthorization.ACTION_REVIEW_CASH_COUNT,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "CASH_COUNT", count.id());
                    if (reviewer.personId().equals(count.counterPersonId())) {
                        auth.denyAndThrow(tx, ctx, reviewer.actorId(), reviewer.personId(), null,
                                PaymentAuthorization.ACTION_REVIEW_CASH_COUNT,
                                "CASH_COUNT", count.id(), PaymentAuthorization.PURPOSE_BRANCH_CASH,
                                AccessDenialCode.SELF_APPROVAL, "reviewer",
                                "Cash counter cannot review own cash count across any login");
                    }
                },
                tx -> {
                    ScopedPrincipal reviewer = auth.requireActiveHumanPrincipal(tx, ctx,
                            PaymentAuthorization.ACTION_REVIEW_CASH_COUNT,
                            PaymentAuthorization.PURPOSE_BRANCH_CASH,
                            "CASH_COUNT", req.cashCountId());
                    CashCountView count = repo.findCashCount(tx, ctx.runId(), req.cashCountId(), true)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "cashCountId", "Cash count not found in run"));
                    if ("REVIEWED".equals(count.status())) {
                        throw new PaymentException(PaymentErrorCode.ILLEGAL_STATE, ctx.correlationId(),
                                "cashCountId", "Cash count is already reviewed");
                    }
                    CashCountView updated = repo.markCashCountReviewed(tx, ctx.runId(), count.id(),
                            reviewer.personId(), ctx.actorId(), ctx.correlationId(), ctx.asOf(), note);
                    ObjectNode ev = MAPPER.createObjectNode()
                            .put("cashCountId", updated.id().toString())
                            .put("cashUnitId", updated.cashUnitId().toString())
                            .put("reviewerPersonId", reviewer.personId().toString())
                            .put("status", updated.status())
                            .put("correlationId", ctx.correlationId().toString());
                    repo.emitOutboxEvent(tx, ctx.runId(), updated.id(), "cash_count.reviewed.v1",
                            updated.version(), ev, ctx.asOf());
                    return new CommandStore.Result(200, toCashCountJson(updated));
                });
        return fromCashCountJson(res.body());
    }

    public boolean hasOpenCashVariances(UUID runId, LocalDate businessDate) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(businessDate, "businessDate");
        try (Connection conn = dataSource.getConnection()) {
            return repo.hasOpenCashVariances(conn, runId, businessDate);
        } catch (SQLException ex) {
            throw PaymentException.fromSql(ex, UUID.randomUUID(), "hasOpenCashVariances");
        }
    }

    public boolean hasOpenCashVariances(Connection conn, UUID runId, LocalDate businessDate) throws SQLException {
        return repo.hasOpenCashVariances(conn, runId, businessDate);
    }

    /**
     * Independent check that a cash unit's operational physical balance matches the raw immutable ledger sum
     * on GL 1010/1020/1030 for that cash unit.
     */
    public boolean verifyCashUnitBalance(UUID runId, UUID cashUnitId) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(cashUnitId, "cashUnitId");
        try (Connection conn = dataSource.getConnection()) {
            CashUnitView unit = repo.findCashUnit(conn, runId, cashUnitId, false).orElseThrow(() ->
                    new PaymentException(PaymentErrorCode.NOT_FOUND, UUID.randomUUID(), "cashUnitId",
                            "Cash unit not found in run"));
            long ledgerBalance = repo.computeLedgerCashUnitBalance(conn, runId, cashUnitId);
            return unit.balancePiastres() == ledgerBalance;
        } catch (SQLException ex) {
            throw PaymentException.fromSql(ex, UUID.randomUUID(), "verifyCashUnitBalance");
        }
    }

    // =========================================================================
    // 2. Payroll: Submit, Edit Revision, Approve/Deny via F3 recordApproval, Cancel
    // =========================================================================

    public PayrollResponse submitPayroll(PaymentContext ctx, PayrollRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        validateId(req.clientInstructionId(), ctx.correlationId(), "clientInstructionId");
        if (req.debitAccountId() == null || req.debitAccountId().isBlank()) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "debitAccountId", "debitAccountId is required");
        }
        ValidatedPayrollItems validated = validatePayrollItems(req.items(), req.debitAccountId(), ctx.correlationId());
        ObjectNode input = payrollCanonicalInput(req.clientInstructionId(), req.debitAccountId(), validated);
        String creationHash = CommandStore.digest(input);

        CommandStore.Result res = executeCommand(ctx, "payments.payroll.submit", input,
                tx -> {
                    AccountInfo debit = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.debitAccountId(), ctx.correlationId(), "debitAccountId");
                    auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_SUBMIT_PAYROLL,
                            PaymentAuthorization.PURPOSE_CORPORATE_PAYMENTS,
                            "ACCOUNT", debit.id(), debit.branchId(), debit.book(), validated.total());
                },
                tx -> {
                    auth.requireActiveHumanPrincipal(tx, ctx,
                            PaymentAuthorization.ACTION_SUBMIT_PAYROLL,
                            PaymentAuthorization.PURPOSE_CORPORATE_PAYMENTS,
                            "PAYROLL", ctx.runId());
                    AccountInfo debit = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.debitAccountId(), ctx.correlationId(), "debitAccountId");
                    PartyOwner owner = auth.requireActiveOwner(
                            tx, ctx.runId(), debit.id(), ctx.asOf(), ctx.correlationId(), "debitAccountId");
                    if (!owner.isCompany()) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "debitAccountId", "Payroll debit account must be owned by a company");
                    }

                    repo.acquireIntentLock(tx, ctx.runId(), owner.partyId(),
                            InstructionKind.PAYROLL, req.clientInstructionId());
                    Optional<InstructionRow> existing = repo.findInstructionByIntent(
                            tx, ctx.runId(), owner.partyId(), InstructionKind.PAYROLL, req.clientInstructionId());
                    if (existing.isPresent()) {
                        InstructionRow inst = existing.get();
                        if (!inst.creationHash().equals(creationHash)) {
                            throw new PaymentException(PaymentErrorCode.INTENT_CONFLICT, ctx.correlationId(),
                                    "clientInstructionId",
                                    "clientInstructionId already exists with a different creation payload");
                        }
                        PayrollResponse replay = new PayrollResponse(
                                inst.id().toString(), inst.currentRevision(), inst.state().name(),
                                inst.state() == InstructionState.POSTED || inst.state() == InstructionState.PARTIAL);
                        return new CommandStore.Result(200, toPayrollResponseJson(replay));
                    }

                    List<ResolvedPayrollItem> resolvedItems = resolvePayrollItemAccounts(
                            tx, ctx.runId(), debit.id(), validated.items(), ctx.correlationId());

                    UUID instructionId = UUID.randomUUID();
                    UUID revisionId = UUID.randomUUID();
                    InstructionRow inst = repo.insertInstruction(tx, ctx.runId(), instructionId,
                            InstructionKind.PAYROLL, owner.partyId(), "COMPANY", req.clientInstructionId(),
                            creationHash, ctx.actorId(), InstructionState.PENDING_APPROVAL, null,
                            ctx.actorId(), ctx.correlationId());
                    repo.insertRevision(tx, ctx.runId(), revisionId, instructionId, 1,
                            debit.id(), null, null, debit.branchId(), null,
                            validated.total(), creationHash, ctx.policy(), "PAYROLL_SUBMITTED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    for (ResolvedPayrollItem item : resolvedItems) {
                        repo.insertPayrollItem(tx, ctx.runId(), UUID.randomUUID(), revisionId,
                                item.itemKey(), item.destination().id(), item.amount(),
                                ctx.actorId(), ctx.correlationId());
                    }
                    repo.appendTransition(tx, ctx.runId(), instructionId, 1,
                            null, InstructionState.PENDING_APPROVAL, "PAYROLL_SUBMITTED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());

                    ObjectNode ev = MAPPER.createObjectNode()
                            .put("kind", InstructionKind.PAYROLL.name())
                            .put("revision", 1)
                            .put("state", InstructionState.PENDING_APPROVAL.name())
                            .put("totalPiastres", validated.total())
                            .put("correlationId", ctx.correlationId().toString());
                    repo.emitOutboxEvent(tx, ctx.runId(), instructionId, "payment.submitted.v1",
                            inst.version(), ev, ctx.asOf());

                    PayrollResponse out = new PayrollResponse(
                            instructionId.toString(), 1L, InstructionState.PENDING_APPROVAL.name(), false);
                    return new CommandStore.Result(201, toPayrollResponseJson(out));
                });
        return fromPayrollResponseJson(res.body());
    }

    /**
     * Edits a pending payroll instruction by creating an immutable {@code revision + 1},
     * invalidating all approvals recorded against prior revisions. Rejects stale revisions and edits after posting.
     */
    public PayrollResponse editPayroll(PaymentContext ctx, EditPayrollRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        ValidatedPayrollItems validated = validatePayrollItems(req.items(), null, ctx.correlationId());

        ObjectNode input = MAPPER.createObjectNode()
                .put("instructionId", req.instructionId().toString())
                .put("expectedRevision", req.expectedRevision())
                .put("reason", req.reason() == null ? "" : req.reason());
        input.set("items", payrollItemsArray(validated));
        String revisionDigest = CommandStore.digest(input);

        CommandStore.Result res = executeCommand(ctx, "payments.payroll.edit", input,
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), req.instructionId(), false)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Payroll instruction not found in run"));
                    if (inst.kind() != InstructionKind.PAYROLL) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Instruction is not a PAYROLL instruction");
                    }
                    RevisionRow curRev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    AccountInfo debit = auth.requireActiveAccountById(
                            tx, ctx.runId(), curRev.sourceAccountId(), ctx.correlationId(), "debitAccountId");
                    auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_EDIT_PAYROLL,
                            PaymentAuthorization.PURPOSE_CORPORATE_PAYMENTS,
                            "ACCOUNT", debit.id(), debit.branchId(), debit.book(), validated.total());
                },
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), req.instructionId(), true)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Payroll instruction not found in run"));
                    if (inst.state() != InstructionState.PENDING_APPROVAL) {
                        throw new PaymentException(PaymentErrorCode.ILLEGAL_STATE, ctx.correlationId(),
                                "state", "Only PENDING_APPROVAL payroll instructions can be edited");
                    }
                    if (inst.currentRevision() != req.expectedRevision()) {
                        throw new PaymentException(PaymentErrorCode.STALE_REVISION, ctx.correlationId(),
                                "expectedRevision", "Payroll instruction revision is stale");
                    }
                    RevisionRow curRev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    AccountInfo debit = auth.requireActiveAccountById(
                            tx, ctx.runId(), curRev.sourceAccountId(), ctx.correlationId(), "debitAccountId");
                    List<ResolvedPayrollItem> resolvedItems = resolvePayrollItemAccounts(
                            tx, ctx.runId(), debit.id(), validated.items(), ctx.correlationId());

                    int nextRev = inst.currentRevision() + 1;
                    UUID nextRevId = UUID.randomUUID();
                    repo.insertRevision(tx, ctx.runId(), nextRevId, inst.id(), nextRev,
                            debit.id(), null, null, debit.branchId(), null,
                            validated.total(), revisionDigest, ctx.policy(),
                            req.reason() == null || req.reason().isBlank() ? "REVISION_EDITED" : req.reason(),
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    for (ResolvedPayrollItem item : resolvedItems) {
                        repo.insertPayrollItem(tx, ctx.runId(), UUID.randomUUID(), nextRevId,
                                item.itemKey(), item.destination().id(), item.amount(),
                                ctx.actorId(), ctx.correlationId());
                    }
                    InstructionRow updated = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                            InstructionState.PENDING_APPROVAL, nextRev, null, ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), inst.id(), nextRev,
                            InstructionState.PENDING_APPROVAL, InstructionState.PENDING_APPROVAL,
                            "REVISION_EDITED", ctx.asOf(), ctx.actorId(), ctx.correlationId());

                    ObjectNode ev = MAPPER.createObjectNode()
                            .put("revision", nextRev)
                            .put("state", InstructionState.PENDING_APPROVAL.name())
                            .put("totalPiastres", validated.total())
                            .put("correlationId", ctx.correlationId().toString());
                    repo.emitOutboxEvent(tx, ctx.runId(), inst.id(), "payment.revised.v1",
                            updated.version(), ev, ctx.asOf());

                    PayrollResponse out = new PayrollResponse(
                            inst.id().toString(), nextRev, InstructionState.PENDING_APPROVAL.name(), false);
                    return new CommandStore.Result(200, toPayrollResponseJson(out));
                });
        return fromPayrollResponseJson(res.body());
    }

    /**
     * Approves or rejects a pending payroll instruction revision via F3 {@link AccessService#recordApproval}.
     * Re-verifies live mandate authority even on {@link CommandStore} retries. When final quorum is met,
     * posts atomically via {@link LedgerService} and emits {@code payment.posted.v1} in the same transaction.
     */
    public ApprovalResponse approvePayroll(PaymentContext ctx, UUID instructionId, ApprovalRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(instructionId, "instructionId");
        Objects.requireNonNull(req, "req");
        int requestedRevision = validateRevisionNo(req.revision(), ctx.correlationId());
        ApprovalDecision decision = parseApprovalDecision(req.decision(), ctx.correlationId());

        ObjectNode input = MAPPER.createObjectNode()
                .put("instructionId", instructionId.toString())
                .put("revision", requestedRevision)
                .put("decision", decision.name());

        CommandStore.Result res = executeCommand(ctx, "payments.payroll.approve", input,
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), instructionId, false)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Payroll instruction not found in run"));
                    if (inst.kind() != InstructionKind.PAYROLL) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Instruction is not a PAYROLL instruction");
                    }
                    RevisionRow targetRev = repo.findRevision(tx, ctx.runId(), inst.id(), requestedRevision)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.STALE_REVISION,
                                    ctx.correlationId(), "revision", "Unknown instruction revision"));
                    AccountInfo debit = auth.findAccountById(tx, ctx.runId(), targetRev.sourceAccountId())
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "debitAccountId", "Debit account not found"));
                    UUID makerPersonId = auth.resolveActorPersonId(
                            tx, ctx.runId(), inst.makerActorId(), ctx.correlationId());
                    auth.preCheckMandateApproval(tx, ctx, targetRev.id(), makerPersonId,
                            inst.initiatingParty(), debit.id(), debit.book(),
                            PaymentAuthorization.ACTION_APPROVE_PAYROLL,
                            PaymentAuthorization.PURPOSE_CORPORATE_PAYMENTS,
                            targetRev.totalPiastres());
                },
                tx -> {
                    PeriodRecord period = requireOpenPeriod(tx, ctx);
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), instructionId, true)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Payroll instruction not found in run"));
                    if (inst.state() != InstructionState.PENDING_APPROVAL) {
                        throw new PaymentException(PaymentErrorCode.ILLEGAL_STATE, ctx.correlationId(),
                                "state", "Payroll instruction is not PENDING_APPROVAL (state=" + inst.state() + ")");
                    }
                    RevisionRow curRev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    AccountInfo debit = auth.requireActiveAccountById(
                            tx, ctx.runId(), curRev.sourceAccountId(), ctx.correlationId(), "debitAccountId");
                    UUID makerPersonId = auth.resolveActorPersonId(
                            tx, ctx.runId(), inst.makerActorId(), ctx.correlationId());

                    List<PayrollItemRow> items = repo.listPayrollItems(tx, ctx.runId(), curRev.id());
                    verifyPayrollManifestTotal(items, curRev.totalPiastres(), ctx.correlationId());

                    Instant dailyWindowStart = PaymentAuthorization.cairoBusinessDayStart(ctx.asOf().atZone(PaymentAuthorization.CAIRO_ZONE).toLocalDate());
                    ApprovalOutcome outcome = accessService.recordApproval(tx, new ApprovalCommand(
                            ctx.runId(), ctx.actorId(), inst.id(), curRev.id(),
                            requestedRevision, inst.currentRevision(), makerPersonId,
                            inst.initiatingParty(), debit.id(),
                            PaymentAuthorization.toAccessBook(debit.book()),
                            PaymentAuthorization.ACTION_APPROVE_PAYROLL,
                            PaymentAuthorization.PURPOSE_CORPORATE_PAYMENTS,
                            ctx.policy(), curRev.totalPiastres(), decision,
                            ctx.asOf(), dailyWindowStart, ctx.correlationId()));

                    if (decision == ApprovalDecision.REJECT) {
                        repo.markPendingPayrollItemsTerminal(tx, ctx.runId(), curRev.id(),
                                "REJECTED", ctx.actorId(), ctx.correlationId());
                        InstructionRow rejected = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                                InstructionState.REJECTED, inst.currentRevision(), null,
                                ctx.actorId(), ctx.correlationId());
                        repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                                InstructionState.PENDING_APPROVAL, InstructionState.REJECTED,
                                "APPROVAL_REJECTED", ctx.asOf(), ctx.actorId(), ctx.correlationId());
                        ObjectNode ev = MAPPER.createObjectNode()
                                .put("revision", inst.currentRevision())
                                .put("state", InstructionState.REJECTED.name())
                                .put("correlationId", ctx.correlationId().toString());
                        repo.emitOutboxEvent(tx, ctx.runId(), inst.id(), "payment.rejected.v1",
                                rejected.version(), ev, ctx.asOf());
                        return new CommandStore.Result(200, toApprovalResponseJson(new ApprovalResponse(
                                inst.id().toString(), inst.currentRevision(),
                                InstructionState.REJECTED.name(), false, List.of())));
                    }

                    if (!outcome.quorumMet()) {
                        InstructionRow pending = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                                InstructionState.PENDING_APPROVAL, inst.currentRevision(), null,
                                ctx.actorId(), ctx.correlationId());
                        repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                                InstructionState.PENDING_APPROVAL, InstructionState.PENDING_APPROVAL,
                                "APPROVAL_RECORDED:" + outcome.approvalsCount() + "/" + outcome.requiredQuorum(),
                                ctx.asOf(), ctx.actorId(), ctx.correlationId());
                        ObjectNode ev = MAPPER.createObjectNode()
                                .put("revision", inst.currentRevision())
                                .put("approvalsCount", outcome.approvalsCount())
                                .put("requiredQuorum", outcome.requiredQuorum())
                                .put("correlationId", ctx.correlationId().toString());
                        repo.emitOutboxEvent(tx, ctx.runId(), inst.id(), "payment.approval_recorded.v1",
                                pending.version(), ev, ctx.asOf());
                        return new CommandStore.Result(200, toApprovalResponseJson(new ApprovalResponse(
                                inst.id().toString(), inst.currentRevision(),
                                InstructionState.PENDING_APPROVAL.name(), false, List.of())));
                    }

                    // Final quorum met: post each payroll item atomically via LedgerService.
                    List<String> postingIds = new ArrayList<>();
                    int failedCount = 0;
                    RuntimeException firstFailure = null;

                    for (PayrollItemRow item : items) {
                        Savepoint sp = items.size() > 1 ? tx.setSavepoint("payroll_item_" + item.itemKey().hashCode()) : null;
                        try {
                            AccountInfo credit = auth.requireActiveAccountById(
                                    tx, ctx.runId(), item.destinationAccountId(), ctx.correlationId(), "creditAccountId");
                            Map<UUID, AccountInfo> lockedPair = lockAccountsForShare(
                                    tx, ctx.runId(), List.of(debit.id(), credit.id()), ctx.correlationId(), true, true);
                            String effect = "payroll:" + inst.id() + ":r" + curRev.revision() + ":" + item.itemKey();
                            PostedTransferLegs legs = postAccountToAccount(
                                    tx, ctx, period, inst.id(), curRev.id(), effect,
                                    lockedPair.get(debit.id()), lockedPair.get(credit.id()), item.amountPiastres());
                            repo.updatePayrollItemState(tx, ctx.runId(), item.id(), "POSTED", effect,
                                    legs.posting().journalId(), null, ctx.actorId(), ctx.correlationId());
                            postingIds.add(legs.posting().journalId().toString());
                            if (sp != null) {
                                tx.releaseSavepoint(sp);
                            }
                        } catch (PaymentException | AccountingException ex) {
                            if (sp == null) {
                                throw ex;
                            }
                            if (ex instanceof AccountingException aex
                                    && aex.errorCode() == AccountingException.ErrorCode.SERIALIZATION_FAILURE) {
                                throw ex;
                            }
                            tx.rollback(sp);
                            tx.releaseSavepoint(sp);
                            failedCount++;
                            if (firstFailure == null) {
                                firstFailure = ex;
                            }
                            String failCode = ex instanceof PaymentException pex
                                    ? pex.code().name()
                                    : ((AccountingException) ex).errorCode().name();
                            repo.updatePayrollItemState(tx, ctx.runId(), item.id(), "FAILED", null,
                                    null, failCode, ctx.actorId(), ctx.correlationId());
                        }
                    }

                    if (postingIds.isEmpty()) {
                        if (firstFailure != null) {
                            throw firstFailure;
                        }
                        throw new PaymentException(PaymentErrorCode.INSUFFICIENT_FUNDS, ctx.correlationId(),
                                "items", "No payroll items could be posted");
                    }

                    InstructionState finalState = failedCount == 0
                            ? InstructionState.POSTED
                            : InstructionState.PARTIAL;
                    UUID singleJournalId = postingIds.size() == 1 ? UUID.fromString(postingIds.get(0)) : null;
                    InstructionRow updated = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                            finalState, inst.currentRevision(), singleJournalId,
                            ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                            InstructionState.PENDING_APPROVAL, finalState,
                            failedCount == 0 ? "PAYROLL_POSTED" : "PAYROLL_PARTIALLY_POSTED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    repo.emitPaymentPostedOutbox(tx, ctx.runId(), inst.id(), updated.version(),
                            ctx.correlationId(), UUID.fromString(postingIds.get(0)), ctx.asOf(), period.businessDate());

                    return new CommandStore.Result(200, toApprovalResponseJson(new ApprovalResponse(
                            inst.id().toString(), inst.currentRevision(),
                            finalState.name(), true, List.copyOf(postingIds))));
                });
        return fromApprovalResponseJson(res.body());
    }

    /**
     * Cancels a DRAFT or PENDING_APPROVAL instruction before posting. Rejects already posted/terminal instructions.
     */
    public PayrollResponse cancelInstruction(PaymentContext ctx, CancelInstructionRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        ObjectNode input = MAPPER.createObjectNode()
                .put("instructionId", req.instructionId().toString())
                .put("expectedRevision", req.expectedRevision())
                .put("reason", req.reason());

        CommandStore.Result res = executeCommand(ctx, "payments.instruction.cancel", input,
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), req.instructionId(), false)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Instruction not found in run"));
                    RevisionRow curRev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    authorizeInstructionAction(tx, ctx, inst, curRev,
                            PaymentAuthorization.ACTION_CANCEL_INSTRUCTION, null);
                },
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), req.instructionId(), true)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Instruction not found in run"));
                    if (inst.state() != InstructionState.DRAFT && inst.state() != InstructionState.PENDING_APPROVAL) {
                        throw new PaymentException(PaymentErrorCode.ILLEGAL_STATE, ctx.correlationId(),
                                "state", "Cannot cancel instruction in state " + inst.state());
                    }
                    if (inst.currentRevision() != req.expectedRevision()) {
                        throw new PaymentException(PaymentErrorCode.STALE_REVISION, ctx.correlationId(),
                                "expectedRevision", "Instruction revision is stale");
                    }
                    if (inst.kind() == InstructionKind.PAYROLL) {
                        RevisionRow curRev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                                .orElseThrow();
                        repo.markPendingPayrollItemsTerminal(tx, ctx.runId(), curRev.id(),
                                "CANCELLED", ctx.actorId(), ctx.correlationId());
                    }
                    InstructionRow updated = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                            InstructionState.CANCELLED, inst.currentRevision(), null,
                            ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                            inst.state(), InstructionState.CANCELLED, "CANCELLED:" + req.reason(),
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    ObjectNode ev = MAPPER.createObjectNode()
                            .put("revision", inst.currentRevision())
                            .put("state", InstructionState.CANCELLED.name())
                            .put("reason", req.reason())
                            .put("correlationId", ctx.correlationId().toString());
                    repo.emitOutboxEvent(tx, ctx.runId(), inst.id(), "payment.cancelled.v1",
                            updated.version(), ev, ctx.asOf());

                    return new CommandStore.Result(200, toPayrollResponseJson(new PayrollResponse(
                            inst.id().toString(), inst.currentRevision(),
                            InstructionState.CANCELLED.name(), false)));
                });
        return fromPayrollResponseJson(res.body());
    }

    // =========================================================================
    // 3. Transfers: Same-Book (J02) and Cross-Book (J03)
    // =========================================================================

    public TransferResult submitTransfer(PaymentContext ctx, TransferRequest req) {
        return submitTransfer(ctx, req, false);
    }

    public TransferResult submitTransfer(PaymentContext ctx, TransferRequest req, boolean requireApproval) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        validateId(req.clientInstructionId(), ctx.correlationId(), "clientInstructionId");
        long amount = parsePositiveMoney(req.amount(), ctx.correlationId(), "amount");
        if (req.debitAccountId() == null || req.debitAccountId().isBlank()
                || req.creditAccountId() == null || req.creditAccountId().isBlank()) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "account", "debitAccountId and creditAccountId are required");
        }
        if (req.debitAccountId().equals(req.creditAccountId())) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "creditAccountId", "Debit and credit accounts must be distinct");
        }

        ObjectNode input = MAPPER.createObjectNode()
                .put("clientInstructionId", req.clientInstructionId())
                .put("debitAccountId", req.debitAccountId())
                .put("creditAccountId", req.creditAccountId())
                .put("amount", amount)
                .put("currency", MoneyMath.CURRENCY_EGP)
                .put("requireApproval", requireApproval);
        String creationHash = CommandStore.digest(input);

        AtomicReference<AccessDecision> decisionRef = new AtomicReference<>();
        CommandStore.Result res = executeCommand(ctx, "payments.transfer.submit", input,
                tx -> {
                    AccountInfo debit = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.debitAccountId(), ctx.correlationId(), "debitAccountId");
                    AccessDecision dec = auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_SUBMIT_TRANSFER,
                            PaymentAuthorization.PURPOSE_CUSTOMER_PAYMENTS,
                            "ACCOUNT", debit.id(), debit.branchId(), debit.book(), amount);
                    decisionRef.set(dec);
                },
                tx -> {
                    ScopedPrincipal principal = auth.requireActiveHumanPrincipal(tx, ctx,
                            PaymentAuthorization.ACTION_SUBMIT_TRANSFER,
                            PaymentAuthorization.PURPOSE_CUSTOMER_PAYMENTS,
                            "TRANSFER", ctx.runId());
                    AccountInfo debit = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.debitAccountId(), ctx.correlationId(), "debitAccountId");
                    AccountInfo credit = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.creditAccountId(), ctx.correlationId(), "creditAccountId");
                    if (debit.id().equals(credit.id())) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "creditAccountId", "Debit and credit accounts must be distinct");
                    }
                    PartyOwner owner = auth.requireActiveOwner(
                            tx, ctx.runId(), debit.id(), ctx.asOf(), ctx.correlationId(), "debitAccountId");

                    // Defense-in-depth: an INDIVIDUAL_CUSTOMER cannot debit another person's account.
                    Set<String> roles = auth.loadActiveRolesForPerson(tx, ctx.runId(), principal.personId(), ctx.asOf());
                    if (roles.contains("INDIVIDUAL_CUSTOMER") && owner.isPerson()
                            && !owner.partyId().equals(principal.personId())) {
                        auth.denyAndThrow(tx, ctx, principal.actorId(), principal.personId(), null,
                                PaymentAuthorization.ACTION_SUBMIT_TRANSFER,
                                "ACCOUNT", debit.id(), PaymentAuthorization.PURPOSE_CUSTOMER_PAYMENTS,
                                AccessDenialCode.SCOPE_MISMATCH, "debitAccountId",
                                "Customer cannot initiate transfer from an unowned account");
                    }

                    repo.acquireIntentLock(tx, ctx.runId(), owner.partyId(),
                            InstructionKind.TRANSFER, req.clientInstructionId());
                    Optional<InstructionRow> existing = repo.findInstructionByIntent(
                            tx, ctx.runId(), owner.partyId(), InstructionKind.TRANSFER, req.clientInstructionId());
                    if (existing.isPresent()) {
                        return replayTransfer(tx, ctx, existing.get(), creationHash, debit.book() != credit.book());
                    }

                    if (requireApproval && !owner.isCompany()) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "requireApproval", "Mandate-gated transfer approval applies to company-owned accounts");
                    }
                    boolean needsApproval = requireApproval || (owner.isCompany() && auth.hasActiveMandates(
                            tx, ctx.runId(), owner.partyId(), debit.id(), debit.book(),
                            PaymentAuthorization.ACTION_APPROVE_TRANSFER, ctx.policy(), ctx.asOf()));

                    UUID instructionId = UUID.randomUUID();
                    UUID revisionId = UUID.randomUUID();
                    boolean crossBook = debit.book() != credit.book();

                    if (needsApproval) {
                        InstructionRow inst = repo.insertInstruction(tx, ctx.runId(), instructionId,
                                InstructionKind.TRANSFER, owner.partyId(), owner.partyKind(),
                                req.clientInstructionId(), creationHash, ctx.actorId(),
                                InstructionState.PENDING_APPROVAL, null, ctx.actorId(), ctx.correlationId());
                        repo.insertRevision(tx, ctx.runId(), revisionId, instructionId, 1,
                                debit.id(), credit.id(), null, debit.branchId(), null,
                                amount, creationHash, ctx.policy(), "TRANSFER_SUBMITTED",
                                ctx.asOf(), ctx.actorId(), ctx.correlationId());
                        repo.appendTransition(tx, ctx.runId(), instructionId, 1,
                                null, InstructionState.PENDING_APPROVAL, "TRANSFER_PENDING_APPROVAL",
                                ctx.asOf(), ctx.actorId(), ctx.correlationId());
                        ObjectNode ev = MAPPER.createObjectNode()
                                .put("kind", InstructionKind.TRANSFER.name())
                                .put("revision", 1)
                                .put("state", InstructionState.PENDING_APPROVAL.name())
                                .put("totalPiastres", amount)
                                .put("crossBook", crossBook)
                                .put("correlationId", ctx.correlationId().toString());
                        repo.emitOutboxEvent(tx, ctx.runId(), instructionId, "payment.submitted.v1",
                                inst.version(), ev, ctx.asOf());

                        TransferResult out = new TransferResult(instructionId, 1,
                                InstructionState.PENDING_APPROVAL, false, null, null, crossBook);
                        return new CommandStore.Result(201, toTransferJson(out));
                    }

                    PeriodRecord period = requireOpenPeriod(tx, ctx);
                    auth.reserveRoleGrantDailyCapIfPresent(tx, ctx, decisionRef.get(),
                            PaymentAuthorization.ACTION_SUBMIT_TRANSFER,
                            PaymentAuthorization.PURPOSE_CUSTOMER_PAYMENTS,
                            amount);
                    Map<UUID, AccountInfo> lockedPair = lockAccountsForShare(
                            tx, ctx.runId(), List.of(debit.id(), credit.id()), ctx.correlationId(), true, true);
                    debit = lockedPair.get(debit.id());
                    credit = lockedPair.get(credit.id());

                    repo.insertInstruction(tx, ctx.runId(), instructionId, InstructionKind.TRANSFER,
                            owner.partyId(), owner.partyKind(), req.clientInstructionId(), creationHash,
                            ctx.actorId(), InstructionState.DRAFT, null, ctx.actorId(), ctx.correlationId());
                    repo.insertRevision(tx, ctx.runId(), revisionId, instructionId, 1,
                            debit.id(), credit.id(), null, debit.branchId(), null,
                            amount, creationHash, ctx.policy(), "TRANSFER_IMMEDIATE",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());

                    String effect = "transfer:" + instructionId + ":r1";
                    PostedTransferLegs legs = postAccountToAccount(
                            tx, ctx, period, instructionId, revisionId, effect, debit, credit, amount);

                    InstructionRow updated = repo.updateInstruction(tx, ctx.runId(), instructionId,
                            InstructionState.POSTED, 1, legs.posting().journalId(),
                            ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), instructionId, 1,
                            null, InstructionState.POSTED,
                            crossBook ? "CROSS_BOOK_TRANSFER_POSTED" : "TRANSFER_POSTED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    repo.emitPaymentPostedOutbox(tx, ctx.runId(), instructionId, updated.version(),
                            ctx.correlationId(), legs.posting().journalId(), ctx.asOf(), period.businessDate());

                    TransferResult out = new TransferResult(instructionId, 1, InstructionState.POSTED,
                            true, legs.posting().journalId(), legs.reciprocalPairId(), crossBook);
                    return new CommandStore.Result(201, toTransferJson(out));
                });
        return fromTransferJson(res.body());
    }

    public ApprovalResponse approveTransfer(PaymentContext ctx, UUID instructionId, ApprovalRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(instructionId, "instructionId");
        Objects.requireNonNull(req, "req");
        int requestedRevision = validateRevisionNo(req.revision(), ctx.correlationId());
        ApprovalDecision decision = parseApprovalDecision(req.decision(), ctx.correlationId());

        ObjectNode input = MAPPER.createObjectNode()
                .put("instructionId", instructionId.toString())
                .put("revision", requestedRevision)
                .put("decision", decision.name());

        CommandStore.Result res = executeCommand(ctx, "payments.transfer.approve", input,
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), instructionId, false)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Transfer instruction not found in run"));
                    if (inst.kind() != InstructionKind.TRANSFER) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Instruction is not a TRANSFER instruction");
                    }
                    RevisionRow targetRev = repo.findRevision(tx, ctx.runId(), inst.id(), requestedRevision)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.STALE_REVISION,
                                    ctx.correlationId(), "revision", "Unknown instruction revision"));
                    AccountInfo debit = auth.findAccountById(tx, ctx.runId(), targetRev.sourceAccountId())
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "debitAccountId", "Debit account not found"));
                    UUID makerPersonId = auth.resolveActorPersonId(
                            tx, ctx.runId(), inst.makerActorId(), ctx.correlationId());
                    auth.preCheckMandateApproval(tx, ctx, targetRev.id(), makerPersonId,
                            inst.initiatingParty(), debit.id(), debit.book(),
                            PaymentAuthorization.ACTION_APPROVE_TRANSFER,
                            PaymentAuthorization.PURPOSE_CORPORATE_PAYMENTS,
                            targetRev.totalPiastres());
                },
                tx -> {
                    PeriodRecord period = requireOpenPeriod(tx, ctx);
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), instructionId, true)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Transfer instruction not found in run"));
                    if (inst.state() != InstructionState.PENDING_APPROVAL) {
                        throw new PaymentException(PaymentErrorCode.ILLEGAL_STATE, ctx.correlationId(),
                                "state", "Transfer instruction is not PENDING_APPROVAL");
                    }
                    RevisionRow curRev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    AccountInfo debit = auth.requireActiveAccountById(
                            tx, ctx.runId(), curRev.sourceAccountId(), ctx.correlationId(), "debitAccountId");
                    AccountInfo credit = auth.requireActiveAccountById(
                            tx, ctx.runId(), curRev.targetAccountId(), ctx.correlationId(), "creditAccountId");
                    UUID makerPersonId = auth.resolveActorPersonId(
                            tx, ctx.runId(), inst.makerActorId(), ctx.correlationId());

                    Instant dailyWindowStart = PaymentAuthorization.cairoBusinessDayStart(ctx.asOf().atZone(PaymentAuthorization.CAIRO_ZONE).toLocalDate());
                    ApprovalOutcome outcome = accessService.recordApproval(tx, new ApprovalCommand(
                            ctx.runId(), ctx.actorId(), inst.id(), curRev.id(),
                            requestedRevision, inst.currentRevision(), makerPersonId,
                            inst.initiatingParty(), debit.id(),
                            PaymentAuthorization.toAccessBook(debit.book()),
                            PaymentAuthorization.ACTION_APPROVE_TRANSFER,
                            PaymentAuthorization.PURPOSE_CORPORATE_PAYMENTS,
                            ctx.policy(), curRev.totalPiastres(), decision,
                            ctx.asOf(), dailyWindowStart, ctx.correlationId()));

                    if (decision == ApprovalDecision.REJECT) {
                        InstructionRow rejected = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                                InstructionState.REJECTED, inst.currentRevision(), null,
                                ctx.actorId(), ctx.correlationId());
                        repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                                InstructionState.PENDING_APPROVAL, InstructionState.REJECTED,
                                "TRANSFER_REJECTED", ctx.asOf(), ctx.actorId(), ctx.correlationId());
                        ObjectNode ev = MAPPER.createObjectNode()
                                .put("revision", inst.currentRevision())
                                .put("state", InstructionState.REJECTED.name())
                                .put("correlationId", ctx.correlationId().toString());
                        repo.emitOutboxEvent(tx, ctx.runId(), inst.id(), "payment.rejected.v1",
                                rejected.version(), ev, ctx.asOf());
                        return new CommandStore.Result(200, toApprovalResponseJson(new ApprovalResponse(
                                inst.id().toString(), inst.currentRevision(),
                                InstructionState.REJECTED.name(), false, List.of())));
                    }

                    if (!outcome.quorumMet()) {
                        InstructionRow pending = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                                InstructionState.PENDING_APPROVAL, inst.currentRevision(), null,
                                ctx.actorId(), ctx.correlationId());
                        repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                                InstructionState.PENDING_APPROVAL, InstructionState.PENDING_APPROVAL,
                                "APPROVAL_RECORDED:" + outcome.approvalsCount() + "/" + outcome.requiredQuorum(),
                                ctx.asOf(), ctx.actorId(), ctx.correlationId());
                        ObjectNode ev = MAPPER.createObjectNode()
                                .put("revision", inst.currentRevision())
                                .put("approvalsCount", outcome.approvalsCount())
                                .put("requiredQuorum", outcome.requiredQuorum())
                                .put("correlationId", ctx.correlationId().toString());
                        repo.emitOutboxEvent(tx, ctx.runId(), inst.id(), "payment.approval_recorded.v1",
                                pending.version(), ev, ctx.asOf());
                        return new CommandStore.Result(200, toApprovalResponseJson(new ApprovalResponse(
                                inst.id().toString(), inst.currentRevision(),
                                InstructionState.PENDING_APPROVAL.name(), false, List.of())));
                    }

                    Map<UUID, AccountInfo> lockedPair = lockAccountsForShare(
                            tx, ctx.runId(), List.of(debit.id(), credit.id()), ctx.correlationId(), true, true);
                    String effect = "transfer:" + inst.id() + ":r" + curRev.revision();
                    PostedTransferLegs legs = postAccountToAccount(
                            tx, ctx, period, inst.id(), curRev.id(), effect,
                            lockedPair.get(debit.id()), lockedPair.get(credit.id()), curRev.totalPiastres());
                    InstructionRow updated = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                            InstructionState.POSTED, inst.currentRevision(), legs.posting().journalId(),
                            ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                            InstructionState.PENDING_APPROVAL, InstructionState.POSTED,
                            "TRANSFER_APPROVED_POSTED", ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    repo.emitPaymentPostedOutbox(tx, ctx.runId(), inst.id(), updated.version(),
                            ctx.correlationId(), legs.posting().journalId(), ctx.asOf(), period.businessDate());

                    return new CommandStore.Result(200, toApprovalResponseJson(new ApprovalResponse(
                            inst.id().toString(), inst.currentRevision(), InstructionState.POSTED.name(),
                            true, List.of(legs.posting().journalId().toString()))));
                });
        return fromApprovalResponseJson(res.body());
    }

    // =========================================================================
    // 4. Linked Reversals (Maker / Checker across logins)
    // =========================================================================

    public ReversalResult requestReversal(PaymentContext ctx, UUID originalInstructionId, ReversalRequest req) {
        return requestReversal(ctx, originalInstructionId, req, null);
    }

    public ReversalResult requestReversal(
            PaymentContext ctx, UUID originalInstructionId, ReversalRequest req, String payrollItemKey) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(originalInstructionId, "originalInstructionId");
        Objects.requireNonNull(req, "req");
        validateId(req.clientInstructionId(), ctx.correlationId(), "clientInstructionId");
        long amount = parsePositiveMoney(req.amount(), ctx.correlationId(), "amount");
        if (req.reason() == null || req.reason().isBlank()) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "reason", "Reversal reason is required");
        }

        ObjectNode input = MAPPER.createObjectNode()
                .put("originalInstructionId", originalInstructionId.toString())
                .put("clientInstructionId", req.clientInstructionId())
                .put("amount", amount)
                .put("currency", MoneyMath.CURRENCY_EGP)
                .put("reason", req.reason());
        if (payrollItemKey != null) {
            input.put("payrollItemKey", payrollItemKey);
        }
        String creationHash = CommandStore.digest(input);

        CommandStore.Result res = executeCommand(ctx, "payments.reversal.request", input,
                tx -> {
                    InstructionRow orig = repo.findInstruction(tx, ctx.runId(), originalInstructionId, false)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "originalInstructionId",
                                    "Original instruction not found in run"));
                    RevisionRow origRev = repo.findRevision(tx, ctx.runId(), orig.id(), orig.currentRevision())
                            .orElseThrow();
                    authorizeInstructionAction(tx, ctx, orig, origRev,
                            PaymentAuthorization.ACTION_REQUEST_REVERSAL, amount);
                },
                tx -> {
                    ScopedPrincipal maker = auth.requireActiveHumanPrincipal(tx, ctx,
                            PaymentAuthorization.ACTION_REQUEST_REVERSAL,
                            PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                            "INSTRUCTION", originalInstructionId);
                    auth.requireNotConflictingForPaymentAction(tx, ctx, maker,
                            PaymentAuthorization.ACTION_REQUEST_REVERSAL,
                            PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                            "INSTRUCTION", originalInstructionId);

                    InstructionRow orig = repo.findInstruction(tx, ctx.runId(), originalInstructionId, false)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "originalInstructionId",
                                    "Original instruction not found in run"));
                    if (orig.kind() == InstructionKind.REVERSAL || orig.kind() == InstructionKind.OPENING_CASH) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "originalInstructionId", "Instruction kind " + orig.kind() + " cannot be reversed");
                    }
                    if (orig.state() != InstructionState.POSTED && orig.state() != InstructionState.PARTIAL) {
                        throw new PaymentException(PaymentErrorCode.ILLEGAL_STATE, ctx.correlationId(),
                                "originalInstructionId", "Only POSTED or PARTIAL instructions can be reversed");
                    }

                    repo.acquireIntentLock(tx, ctx.runId(), orig.initiatingParty(),
                            InstructionKind.REVERSAL, req.clientInstructionId());
                    Optional<InstructionRow> existing = repo.findInstructionByIntent(
                            tx, ctx.runId(), orig.initiatingParty(), InstructionKind.REVERSAL, req.clientInstructionId());
                    if (existing.isPresent()) {
                        InstructionRow inst = existing.get();
                        if (!inst.creationHash().equals(creationHash)) {
                            throw new PaymentException(PaymentErrorCode.INTENT_CONFLICT, ctx.correlationId(),
                                    "clientInstructionId",
                                    "Reversal clientInstructionId already exists with a different payload");
                        }
                        RevisionRow rev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                                .orElseThrow();
                        ReversalResult replay = new ReversalResult(inst.id(), inst.parentInstructionId(),
                                rev.originalJournalId(), inst.currentRevision(), inst.state(),
                                inst.state() == InstructionState.POSTED);
                        return new CommandStore.Result(200, toReversalJson(replay));
                    }

                    RevisionRow origRev = repo.findRevision(tx, ctx.runId(), orig.id(), orig.currentRevision())
                            .orElseThrow();
                    UUID originalJournalId = resolveOriginalJournalForReversal(tx, ctx.runId(), orig, origRev,
                            payrollItemKey, ctx.correlationId());
                    Set<UUID> affectedAccounts = collectAffectedAccountsForJournal(tx, ctx.runId(), originalJournalId);
                    lockAccountsForShare(tx, ctx.runId(), affectedAccounts, ctx.correlationId(), false, true);
                    long remainingEligible = computeRemainingReversibleAmount(tx, ctx.runId(), originalJournalId);
                    if (amount > remainingEligible) {
                        throw new PaymentException(PaymentErrorCode.REVERSAL_EXCEEDED, ctx.correlationId(),
                                "amount", "Requested reversal exceeds remaining reversible amount");
                    }

                    try (var ps = tx.prepareStatement("""
                            SELECT p.amount, p.state FROM ledger.line_detail d
                            JOIN ledger.reciprocal_pair p ON p.run=d.run AND p.id=d.pair
                            WHERE d.run=? AND d.journal=? FOR SHARE OF p
                            """)) {
                        ps.setObject(1, ctx.runId());
                        ps.setObject(2, originalJournalId);
                        try (var rs = ps.executeQuery()) {
                            while (rs.next()) {
                                if (!"OPEN".equals(rs.getString("state"))) {
                                    throw new PaymentException(PaymentErrorCode.ILLEGAL_STATE, ctx.correlationId(),
                                            "originalInstructionId", "Reciprocal pair is already closed");
                                }
                                if (amount != rs.getLong("amount")) {
                                    throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                            "amount", "A reciprocal pair requires full reversal");
                                }
                            }
                        }
                    }

                    UUID reversalId = UUID.randomUUID();
                    UUID revId = UUID.randomUUID();
                    InstructionRow revInst = repo.insertInstruction(tx, ctx.runId(), reversalId,
                            InstructionKind.REVERSAL, orig.initiatingParty(), orig.initiatingPartyKind(),
                            req.clientInstructionId(), creationHash, ctx.actorId(),
                            InstructionState.PENDING_APPROVAL, orig.id(), ctx.actorId(), ctx.correlationId());
                    repo.insertRevision(tx, ctx.runId(), revId, reversalId, 1,
                            origRev.sourceAccountId(), origRev.targetAccountId(),
                            origRev.cashUnitId(), origRev.branchId(), originalJournalId,
                            amount, creationHash, ctx.policy(), req.reason(),
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), reversalId, 1,
                            null, InstructionState.PENDING_APPROVAL, "REVERSAL_REQUESTED:" + req.reason(),
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());

                    ObjectNode ev = MAPPER.createObjectNode()
                            .put("kind", InstructionKind.REVERSAL.name())
                            .put("parentInstructionId", orig.id().toString())
                            .put("originalJournalId", originalJournalId.toString())
                            .put("revision", 1)
                            .put("state", InstructionState.PENDING_APPROVAL.name())
                            .put("totalPiastres", amount)
                            .put("correlationId", ctx.correlationId().toString());
                    repo.emitOutboxEvent(tx, ctx.runId(), reversalId, "payment.submitted.v1",
                            revInst.version(), ev, ctx.asOf());

                    ReversalResult out = new ReversalResult(reversalId, orig.id(), originalJournalId,
                            1, InstructionState.PENDING_APPROVAL, false);
                    return new CommandStore.Result(201, toReversalJson(out));
                });
        return fromReversalJson(res.body());
    }

    /**
     * Approves or rejects a pending reversal request under maker/checker separation across all logins.
     * On APPROVE, posts linked compensating entries ({@link JournalKind#REVERSAL}) preserving original journal history,
     * synchronizes physical cash unit balances under lock when applicable, creates a linked opposite reciprocal pair
     * for cross-book transfers, and emits {@code payment.posted.v1} in the same transaction.
     */
    public ApprovalResponse decideReversal(PaymentContext ctx, UUID reversalInstructionId, ApprovalRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(reversalInstructionId, "reversalInstructionId");
        Objects.requireNonNull(req, "req");
        int requestedRevision = validateRevisionNo(req.revision(), ctx.correlationId());
        ApprovalDecision decision = parseApprovalDecision(req.decision(), ctx.correlationId());

        ObjectNode input = MAPPER.createObjectNode()
                .put("reversalInstructionId", reversalInstructionId.toString())
                .put("revision", requestedRevision)
                .put("decision", decision.name());

        AtomicReference<AccessDecision> grantRef = new AtomicReference<>();
        CommandStore.Result res = executeCommand(ctx, "payments.reversal.decide", input,
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), reversalInstructionId, false)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "reversalInstructionId",
                                    "Reversal instruction not found in run"));
                    if (inst.kind() != InstructionKind.REVERSAL) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "reversalInstructionId", "Instruction is not a REVERSAL instruction");
                    }
                    RevisionRow curRev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    AccessDecision dec = authorizeInstructionAction(tx, ctx, inst, curRev,
                            PaymentAuthorization.ACTION_APPROVE_REVERSAL, curRev.totalPiastres());
                    grantRef.set(dec);

                    ScopedPrincipal checker = auth.requireActiveHumanPrincipal(tx, ctx,
                            PaymentAuthorization.ACTION_APPROVE_REVERSAL,
                            PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                            "INSTRUCTION_REVISION", curRev.id());
                    auth.requireNotConflictingForPaymentAction(tx, ctx, checker,
                            PaymentAuthorization.ACTION_APPROVE_REVERSAL,
                            PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                            "INSTRUCTION_REVISION", curRev.id());
                    UUID makerPersonId = auth.resolveActorPersonId(
                            tx, ctx.runId(), inst.makerActorId(), ctx.correlationId());
                    if (checker.personId().equals(makerPersonId)) {
                        auth.denyAndThrow(tx, ctx, checker.actorId(), checker.personId(), null,
                                PaymentAuthorization.ACTION_APPROVE_REVERSAL,
                                "INSTRUCTION_REVISION", curRev.id(), PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                                AccessDenialCode.SELF_APPROVAL, "approver",
                                "Reversal maker cannot approve own reversal across any login");
                    }
                },
                tx -> {
                    PeriodRecord period = requireOpenPeriod(tx, ctx);
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), reversalInstructionId, true)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "reversalInstructionId",
                                    "Reversal instruction not found in run"));
                    if (inst.state() != InstructionState.PENDING_APPROVAL) {
                        throw new PaymentException(PaymentErrorCode.ILLEGAL_STATE, ctx.correlationId(),
                                "state", "Reversal instruction is not PENDING_APPROVAL");
                    }
                    RevisionRow curRev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    if (inst.currentRevision() != requestedRevision) {
                        auth.denyAndThrow(tx, ctx, ctx.actorId(), grantRef.get().personId(), null,
                                PaymentAuthorization.ACTION_APPROVE_REVERSAL,
                                "INSTRUCTION_REVISION", curRev.id(), PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                                AccessDenialCode.STALE_REVISION, "revision",
                                "Reversal instruction revision is stale");
                    }

                    UUID makerPersonId = auth.resolveActorPersonId(
                            tx, ctx.runId(), inst.makerActorId(), ctx.correlationId());
                    UUID checkerPersonId = grantRef.get().personId();
                    insertRoleGrantApprovalRow(tx, ctx, inst.id(), curRev.id(), curRev.revision(),
                            checkerPersonId, makerPersonId, grantRef.get().grantId(), decision);

                    if (decision == ApprovalDecision.REJECT) {
                        InstructionRow rejected = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                                InstructionState.REJECTED, inst.currentRevision(), null,
                                ctx.actorId(), ctx.correlationId());
                        repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                                InstructionState.PENDING_APPROVAL, InstructionState.REJECTED,
                                "REVERSAL_REJECTED", ctx.asOf(), ctx.actorId(), ctx.correlationId());
                        ObjectNode ev = MAPPER.createObjectNode()
                                .put("revision", inst.currentRevision())
                                .put("state", InstructionState.REJECTED.name())
                                .put("correlationId", ctx.correlationId().toString());
                        repo.emitOutboxEvent(tx, ctx.runId(), inst.id(), "payment.rejected.v1",
                                rejected.version(), ev, ctx.asOf());
                        return new CommandStore.Result(200, toApprovalResponseJson(new ApprovalResponse(
                                inst.id().toString(), inst.currentRevision(),
                                InstructionState.REJECTED.name(), false, List.of())));
                    }

                    auth.reserveRoleGrantDailyCapIfPresent(tx, ctx, grantRef.get(),
                            PaymentAuthorization.ACTION_APPROVE_REVERSAL,
                            PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                            curRev.totalPiastres());

                    PostingResult posted = postReversalJournal(tx, ctx, period, inst, curRev);
                    InstructionRow updated = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                            InstructionState.POSTED, inst.currentRevision(), posted.journalId(),
                            ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                            InstructionState.PENDING_APPROVAL, InstructionState.POSTED,
                            "REVERSAL_APPROVED_POSTED", ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    repo.emitPaymentPostedOutbox(tx, ctx.runId(), inst.id(), updated.version(),
                            ctx.correlationId(), posted.journalId(), ctx.asOf(), period.businessDate());

                    return new CommandStore.Result(200, toApprovalResponseJson(new ApprovalResponse(
                            inst.id().toString(), inst.currentRevision(), InstructionState.POSTED.name(),
                            true, List.of(posted.journalId().toString()))));
                });
        return fromApprovalResponseJson(res.body());
    }

    // =========================================================================
    // 5. Account Holds & Captures (D1 concurrency & repeated-capture controls)
    // =========================================================================

    public HoldOperationResult placeHold(PaymentContext ctx, PlaceHoldRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        validateId(req.clientInstructionId(), ctx.correlationId(), "clientInstructionId");
        long amount = parsePositiveMoney(req.amount(), ctx.correlationId(), "amount");
        if (!req.expiresAt().isAfter(ctx.asOf())) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "expiresAt", "Hold expiry must be after current synthetic time");
        }

        ObjectNode input = MAPPER.createObjectNode()
                .put("clientInstructionId", req.clientInstructionId())
                .put("accountReference", req.accountReference())
                .put("amount", amount)
                .put("currency", MoneyMath.CURRENCY_EGP)
                .put("expiresAt", req.expiresAt().toString());
        String creationHash = CommandStore.digest(input);

        CommandStore.Result res = executeCommand(ctx, "payments.hold.place", input,
                tx -> {
                    AccountInfo acct = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.accountReference(), ctx.correlationId(), "accountReference");
                    auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_PLACE_HOLD,
                            PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                            "ACCOUNT", acct.id(), acct.branchId(), acct.book(), amount);
                },
                tx -> {
                    AccountInfo acct = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.accountReference(), ctx.correlationId(), "accountReference");
                    PartyOwner owner = auth.requireActiveOwner(
                            tx, ctx.runId(), acct.id(), ctx.asOf(), ctx.correlationId(), "accountReference");

                    repo.acquireIntentLock(tx, ctx.runId(), owner.partyId(),
                            InstructionKind.HOLD, req.clientInstructionId());
                    Optional<InstructionRow> existing = repo.findInstructionByIntent(
                            tx, ctx.runId(), owner.partyId(), InstructionKind.HOLD, req.clientInstructionId());
                    if (existing.isPresent()) {
                        InstructionRow inst = existing.get();
                        if (!inst.creationHash().equals(creationHash)) {
                            throw new PaymentException(PaymentErrorCode.INTENT_CONFLICT, ctx.correlationId(),
                                    "clientInstructionId", "Hold clientInstructionId already exists with different payload");
                        }
                        UUID holdId = HoldService.deterministicHoldId(ctx.runId(), acct.id(), inst.id());
                        HoldRecord hold = HoldService.getHold(tx, ctx.runId(), holdId).orElseThrow();
                        return new CommandStore.Result(200, toHoldOpJson(new HoldOperationResult(
                                inst.id(), hold.id(), acct.reference(), hold.original(), hold.captured(),
                                hold.released(), hold.remaining(), hold.state().name(), hold.expires())));
                    }

                    acct = lockAccountsForShare(tx, ctx.runId(), List.of(acct.id()), ctx.correlationId(), true, true)
                            .get(acct.id());
                    UUID instructionId = UUID.randomUUID();
                    UUID revisionId = UUID.randomUUID();
                    InstructionRow inst = repo.insertInstruction(tx, ctx.runId(), instructionId,
                            InstructionKind.HOLD, owner.partyId(), owner.partyKind(),
                            req.clientInstructionId(), creationHash, ctx.actorId(),
                            InstructionState.APPROVED, null, ctx.actorId(), ctx.correlationId());
                    repo.insertRevision(tx, ctx.runId(), revisionId, instructionId, 1,
                            acct.id(), null, null, acct.branchId(), null,
                            amount, creationHash, ctx.policy(), "HOLD_PLACED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), instructionId, 1,
                            null, InstructionState.APPROVED, "HOLD_PLACED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());

                    HoldRecord hold = placeHoldSafe(tx, ctx.runId(), acct.id(), instructionId,
                            amount, req.expiresAt(), ctx.actorId(), ctx.correlationId());

                    ObjectNode ev = MAPPER.createObjectNode()
                            .put("holdId", hold.id().toString())
                            .put("accountReference", acct.reference())
                            .put("originalPiastres", hold.original())
                            .put("expiresAt", hold.expires().toString())
                            .put("correlationId", ctx.correlationId().toString());
                    repo.emitOutboxEvent(tx, ctx.runId(), instructionId, "payment.hold_placed.v1",
                            inst.version(), ev, ctx.asOf());

                    HoldOperationResult out = new HoldOperationResult(
                            instructionId, hold.id(), acct.reference(), hold.original(), hold.captured(),
                            hold.released(), hold.remaining(), hold.state().name(), hold.expires());
                    return new CommandStore.Result(201, toHoldOpJson(out));
                });
        return fromHoldOpJson(res.body());
    }

    public HoldCaptureResult captureHold(PaymentContext ctx, CaptureHoldRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        long captureAmount = parsePositiveMoney(req.captureAmount(), ctx.correlationId(), "captureAmount");
        if (req.captureId() != null) {
            validateId(req.captureId(), ctx.correlationId(), "captureId");
        }
        if (!req.releaseRemainder() && req.captureId() == null) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "captureId", "Partial hold capture requires a stable captureId");
        }

        ObjectNode input = MAPPER.createObjectNode()
                .put("instructionId", req.instructionId().toString())
                .put("holdId", req.holdId().toString())
                .put("creditAccountReference", req.creditAccountReference())
                .put("captureAmount", captureAmount)
                .put("currency", MoneyMath.CURRENCY_EGP)
                .put("releaseRemainder", req.releaseRemainder());
        if (req.captureId() != null) {
            input.put("captureId", req.captureId());
        }
        String captureHash = CommandStore.digest(input);

        AtomicReference<AccessDecision> decisionRef = new AtomicReference<>();
        CommandStore.Result res = executeCommand(ctx, "payments.hold.capture", input,
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), req.instructionId(), false)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Hold instruction not found in run"));
                    if (inst.kind() != InstructionKind.HOLD) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Instruction is not a HOLD instruction");
                    }
                    RevisionRow rev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    if (rev.sourceAccountId() == null) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Hold instruction has no source account");
                    }
                    AccountInfo debit = auth.requireActiveAccountById(
                            tx, ctx.runId(), rev.sourceAccountId(), ctx.correlationId(), "debitAccountId");
                    AccessDecision dec = auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_CAPTURE_HOLD,
                            PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                            "ACCOUNT", debit.id(), debit.branchId(), debit.book(), captureAmount);
                    decisionRef.set(dec);
                },
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), req.instructionId(), true)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Hold instruction not found in run"));
                    if (inst.kind() != InstructionKind.HOLD) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Instruction is not a HOLD instruction");
                    }
                    RevisionRow rev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    if (rev.sourceAccountId() == null) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Hold instruction has no source account");
                    }
                    HoldRecord holdPreview = HoldService.getHold(tx, ctx.runId(), req.holdId())
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "holdId", "Hold not found in run"));
                    if (!holdPreview.instructionId().equals(inst.id())
                            || !holdPreview.accountId().equals(rev.sourceAccountId())) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "holdId", "Hold does not belong to the specified hold instruction and source account");
                    }

                    // Durable domain-keyed capture idempotency/conflict check before cap reservation or posting.
                    if (req.captureId() != null) {
                        Optional<HoldCaptureRow> existingCapture = findHoldCaptureByDomainId(
                                tx, ctx.runId(), req.holdId(), req.captureId());
                        if (existingCapture.isPresent()) {
                            HoldCaptureRow row = existingCapture.get();
                            if (!row.requestHash().equals(captureHash)) {
                                throw new PaymentException(PaymentErrorCode.INTENT_CONFLICT, ctx.correlationId(),
                                        "captureId", "Hold captureId already exists with a different payload");
                            }
                            return new CommandStore.Result(200, toHoldCaptureJson(row.toResult()));
                        }
                    }

                    if (holdPreview.state() != bank.accounting.HoldState.ACTIVE) {
                        throw new PaymentException(PaymentErrorCode.HOLD_NOT_ACTIVE, ctx.correlationId(),
                                "holdId", "Hold is not ACTIVE (state=" + holdPreview.state() + ")");
                    }
                    if (req.captureId() == null
                            && (holdPreview.captured() > 0L || captureAmount < holdPreview.original())) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "captureId", "Partial hold capture requires a stable captureId");
                    }

                    PeriodRecord period = requireOpenPeriod(tx, ctx);
                    AccountInfo debitLookup = auth.requireActiveAccountById(
                            tx, ctx.runId(), rev.sourceAccountId(), ctx.correlationId(), "debitAccountId");
                    AccountInfo creditLookup = auth.requireActiveAccountByReference(
                            tx, ctx.runId(), req.creditAccountReference(), ctx.correlationId(), "creditAccountReference");
                    if (debitLookup.id().equals(creditLookup.id())) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "creditAccountReference", "Debit and credit accounts must be distinct");
                    }

                    auth.reserveRoleGrantDailyCapIfPresent(tx, ctx, decisionRef.get(),
                            PaymentAuthorization.ACTION_CAPTURE_HOLD,
                            PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                            captureAmount);

                    Map<UUID, AccountInfo> lockedAccounts = lockAccountsForShare(
                            tx, ctx.runId(), List.of(debitLookup.id(), creditLookup.id()),
                            ctx.correlationId(), true, true);
                    AccountInfo debit = lockedAccounts.get(debitLookup.id());
                    AccountInfo credit = lockedAccounts.get(creditLookup.id());

                    int priorCaptureCount = countHoldCaptures(tx, ctx.runId(), inst.id());
                    String effect = req.captureId() != null
                            ? "capture:id:" + req.holdId() + ":" + req.captureId()
                            : "capture:full:" + req.holdId();
                    UUID pairId = null;
                    List<PostingLine> lines;
                    String rule;
                    if (debit.book() == credit.book()) {
                        rule = "J02:v1";
                        lines = List.of(
                                PostingLine.forAccount(GL_CURRENT_DEPOSIT, debit.book(),
                                        debit.branchId(), debit.id(), Side.D, captureAmount, LineDetailRef.instruction(inst.id())),
                                PostingLine.forAccount(GL_CURRENT_DEPOSIT, credit.book(),
                                        credit.branchId(), credit.id(), Side.C, captureAmount));
                    } else {
                        rule = "J03:v1";
                        pairId = deterministicId("pair", ctx.runId(), effect);
                        LedgerService.createReciprocalPair(tx, ctx.runId(), pairId, inst.id(),
                                debit.book(), credit.book(), captureAmount, null,
                                ctx.actorId(), ctx.correlationId());
                        lines = List.of(
                                PostingLine.forAccount(GL_CURRENT_DEPOSIT, debit.book(),
                                        debit.branchId(), debit.id(), Side.D, captureAmount, LineDetailRef.instruction(inst.id())),
                                PostingLine.forGl(GL_DUE_TO_OTHER_BOOK, debit.book(),
                                        debit.branchId(), Side.C, captureAmount, LineDetailRef.pair(pairId)),
                                PostingLine.forGl(GL_DUE_FROM_OTHER_BOOK, credit.book(),
                                        credit.branchId(), Side.D, captureAmount, LineDetailRef.pair(pairId)),
                                PostingLine.forAccount(GL_CURRENT_DEPOSIT, credit.book(),
                                        credit.branchId(), credit.id(), Side.C, captureAmount));
                    }

                    PostingRequest postReq = new PostingRequest(
                            ctx.runId(), effect, JournalKind.ORDINARY, rule,
                            period.id(), rev.id(), null, period.businessDate(), ctx.asOf(),
                            inst.id().toString(), MoneyMath.CURRENCY_EGP,
                            ctx.actorId(), ctx.correlationId(), lines);
                    HoldRecord.CaptureResult captured = captureHoldSafe(
                            tx, ctx.runId(), req.holdId(), captureAmount, req.releaseRemainder(), postReq);

                    InstructionState nextState = captured.hold().state() == bank.accounting.HoldState.CAPTURED
                            ? InstructionState.POSTED
                            : InstructionState.APPROVED;
                    UUID postedJournalToSet = (priorCaptureCount == 0
                            && captured.hold().state() == bank.accounting.HoldState.CAPTURED
                            && inst.postedJournalId() == null)
                            ? captured.posting().journalId()
                            : null;

                    insertHoldCapture(tx, ctx.runId(), UUID.randomUUID(), inst.id(), captured.hold().id(),
                            req.captureId(), captureHash, credit.id(), captureAmount, req.releaseRemainder(),
                            captured.posting().journalId(), pairId,
                            captured.hold().captured(), captured.hold().remaining(),
                            captured.hold().state().name(), nextState.name(),
                            ctx.actorId(), ctx.correlationId());

                    InstructionRow updated = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                            nextState, inst.currentRevision(), postedJournalToSet,
                            ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                            inst.state(), nextState, "HOLD_CAPTURED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    repo.emitPaymentPostedOutbox(tx, ctx.runId(), inst.id(), updated.version(),
                            ctx.correlationId(), captured.posting().journalId(), ctx.asOf(), period.businessDate());

                    HoldCaptureResult out = new HoldCaptureResult(
                            inst.id(), captured.hold().id(), captured.posting().journalId(), pairId,
                            captured.hold().captured(), captured.hold().remaining(),
                            captured.hold().state().name(), nextState, req.captureId());
                    return new CommandStore.Result(200, toHoldCaptureJson(out));
                });
        return fromHoldCaptureJson(res.body());
    }

    public HoldOperationResult releaseHold(PaymentContext ctx, ReleaseHoldRequest req) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(req, "req");
        long releaseAmount = parsePositiveMoney(req.releaseAmount(), ctx.correlationId(), "releaseAmount");

        ObjectNode input = MAPPER.createObjectNode()
                .put("instructionId", req.instructionId().toString())
                .put("holdId", req.holdId().toString())
                .put("releaseAmount", releaseAmount)
                .put("currency", MoneyMath.CURRENCY_EGP);

        CommandStore.Result res = executeCommand(ctx, "payments.hold.release", input,
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), req.instructionId(), false)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Hold instruction not found in run"));
                    if (inst.kind() != InstructionKind.HOLD) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Instruction is not a HOLD instruction");
                    }
                    RevisionRow rev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    if (rev.sourceAccountId() == null) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Hold instruction has no source account");
                    }
                    AccountInfo debit = auth.findAccountById(tx, ctx.runId(), rev.sourceAccountId())
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "debitAccountId", "Hold source account not found in run"));
                    auth.requireGrant(tx, ctx,
                            PaymentAuthorization.ACTION_RELEASE_HOLD,
                            PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                            "ACCOUNT", debit.id(), debit.branchId(), debit.book(), releaseAmount);
                },
                tx -> {
                    InstructionRow inst = repo.findInstruction(tx, ctx.runId(), req.instructionId(), true)
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "instructionId", "Hold instruction not found in run"));
                    if (inst.kind() != InstructionKind.HOLD) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Instruction is not a HOLD instruction");
                    }
                    RevisionRow rev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                            .orElseThrow();
                    if (rev.sourceAccountId() == null) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "instructionId", "Hold instruction has no source account");
                    }

                    HoldRecord holdPreview = HoldService.getHold(tx, ctx.runId(), req.holdId())
                            .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                                    ctx.correlationId(), "holdId", "Hold not found in run"));
                    // Follow global lock order: accounts.account (FOR SHARE, asc) -> accounts.position (FOR UPDATE) -> accounts.hold (FOR UPDATE).
                    Map<UUID, AccountInfo> lockedAccounts = lockAccountsForShare(
                            tx, ctx.runId(), List.of(rev.sourceAccountId(), holdPreview.accountId()),
                            ctx.correlationId(), false, false);
                    AccountInfo debit = lockedAccounts.get(rev.sourceAccountId());
                    lockPositionExclusive(tx, ctx.runId(), holdPreview.accountId());
                    HoldRecord lockedHold = lockHoldExclusive(tx, ctx.runId(), req.holdId(), ctx.correlationId());
                    if (!lockedHold.instructionId().equals(inst.id())
                            || !lockedHold.accountId().equals(rev.sourceAccountId())) {
                        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                                "holdId", "Hold does not belong to the specified hold instruction and source account");
                    }
                    if (debit.isClosed()) {
                        throw new PaymentException(PaymentErrorCode.ACCOUNT_INACTIVE, ctx.correlationId(),
                                "debitAccountId", "Account is CLOSED");
                    }

                    HoldRecord hold = releaseHoldSafe(tx, ctx.runId(), req.holdId(), releaseAmount,
                            ctx.actorId(), ctx.correlationId());
                    InstructionState nextState = inst.state();
                    if (hold.state() == bank.accounting.HoldState.RELEASED) {
                        nextState = hold.captured() > 0L ? InstructionState.POSTED : InstructionState.CANCELLED;
                    }
                    InstructionRow updated = repo.updateInstruction(tx, ctx.runId(), inst.id(),
                            nextState, inst.currentRevision(), null, ctx.actorId(), ctx.correlationId());
                    repo.appendTransition(tx, ctx.runId(), inst.id(), inst.currentRevision(),
                            inst.state(), nextState, "HOLD_RELEASED",
                            ctx.asOf(), ctx.actorId(), ctx.correlationId());
                    ObjectNode ev = MAPPER.createObjectNode()
                            .put("holdId", hold.id().toString())
                            .put("releasedPiastres", hold.released())
                            .put("remainingPiastres", hold.remaining())
                            .put("holdState", hold.state().name())
                            .put("correlationId", ctx.correlationId().toString());
                    repo.emitOutboxEvent(tx, ctx.runId(), inst.id(), "payment.hold_released.v1",
                            updated.version(), ev, ctx.asOf());

                    HoldOperationResult out = new HoldOperationResult(
                            inst.id(), hold.id(), debit.reference(), hold.original(), hold.captured(),
                            hold.released(), hold.remaining(), hold.state().name(), hold.expires());
                    return new CommandStore.Result(200, toHoldOpJson(out));
                });
        return fromHoldOpJson(res.body());
    }

    // =========================================================================
    // 6. Authorized Reads & D2 Wiring APIs (Instruction, Position, Statement, Outbox)
    // =========================================================================

    public Instruction getInstruction(PaymentContext ctx, UUID instructionId) {
        InstructionDetail detail = getInstructionDetail(ctx, instructionId);
        return new Instruction(
                detail.instructionId().toString(),
                detail.currentRevision(),
                detail.state().name(),
                detail.allowedActions(),
                detail.references());
    }

    public InstructionDetail getInstructionDetail(PaymentContext ctx, UUID instructionId) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(instructionId, "instructionId");
        return executeRead(ctx, "payments.instruction.get", tx -> {
            InstructionRow inst = repo.findInstruction(tx, ctx.runId(), instructionId, false)
                    .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                            ctx.correlationId(), "instructionId", "Instruction not found in run"));
            RevisionRow rev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                    .orElseThrow();
            List<PayrollItemRow> rawItems = inst.kind() == InstructionKind.PAYROLL
                    ? repo.listPayrollItems(tx, ctx.runId(), rev.id())
                    : List.of();
            List<HoldCaptureRow> holdCaptures = inst.kind() == InstructionKind.HOLD
                    ? listHoldCaptures(tx, ctx.runId(), inst.id())
                    : List.of();

            ReadAuthorization readAuth = authorizeInstructionRead(tx, ctx, inst, rev, rawItems, holdCaptures);
            AccountInfo src = rev.sourceAccountId() == null ? null
                    : auth.findAccountById(tx, ctx.runId(), rev.sourceAccountId()).orElse(null);
            AccountInfo dst = rev.targetAccountId() == null ? null
                    : auth.findAccountById(tx, ctx.runId(), rev.targetAccountId()).orElse(null);

            if (readAuth.isRecipientScoped()) {
                List<PayrollItemView> itemViews = new ArrayList<>();
                List<String> refs = new ArrayList<>();
                long ownTotal = 0L;
                if (inst.kind() == InstructionKind.PAYROLL) {
                    for (PayrollItemRow item : rawItems) {
                        if (!"POSTED".equals(item.state())
                                || !readAuth.recipientAccountIds().contains(item.destinationAccountId())) {
                            continue;
                        }
                        String destRef = auth.findAccountById(tx, ctx.runId(), item.destinationAccountId())
                                .map(AccountInfo::reference).orElse(item.destinationAccountId().toString());
                        itemViews.add(new PayrollItemView(item.id(), item.itemKey(), destRef, item.amountPiastres(),
                                item.state(), null, item.journalId(), null));
                        ownTotal = MoneyMath.addExact(ownTotal, item.amountPiastres(), "recipientOwnTotal");
                        if (item.journalId() != null && !refs.contains(item.journalId().toString())) {
                            refs.add(item.journalId().toString());
                        }
                    }
                } else if (inst.kind() == InstructionKind.HOLD) {
                    for (HoldCaptureRow cap : holdCaptures) {
                        if (!readAuth.recipientAccountIds().contains(cap.creditAccountId())) {
                            continue;
                        }
                        ownTotal = MoneyMath.addExact(ownTotal, cap.amountPiastres(), "recipientOwnTotal");
                        if (!refs.contains(cap.journalId().toString())) {
                            refs.add(cap.journalId().toString());
                        }
                    }
                } else {
                    ownTotal = rev.totalPiastres();
                    if (inst.postedJournalId() != null) {
                        refs.add(inst.postedJournalId().toString());
                    }
                }
                String recipientTargetRef = (dst != null && readAuth.recipientAccountIds().contains(dst.id()))
                        ? dst.reference()
                        : null;
                return new InstructionDetail(
                        inst.id(), inst.kind(), null, InstructionState.POSTED,
                        1, 1L, null, null,
                        null, recipientTargetRef,
                        null, ownTotal, rev.currency(), rev.policy(),
                        null, List.of(), List.copyOf(refs), List.copyOf(itemViews), List.of());
            }

            List<PayrollItemView> itemViews = new ArrayList<>();
            List<String> refs = new ArrayList<>();
            if (inst.postedJournalId() != null) {
                refs.add(inst.postedJournalId().toString());
            }
            for (PayrollItemRow item : rawItems) {
                String destRef = auth.findAccountById(tx, ctx.runId(), item.destinationAccountId())
                        .map(AccountInfo::reference).orElse(item.destinationAccountId().toString());
                itemViews.add(new PayrollItemView(item.id(), item.itemKey(), destRef, item.amountPiastres(),
                        item.state(), item.effect(), item.journalId(), item.failureCode()));
                if (item.journalId() != null && !refs.contains(item.journalId().toString())) {
                    refs.add(item.journalId().toString());
                }
            }
            for (HoldCaptureRow cap : holdCaptures) {
                if (!refs.contains(cap.journalId().toString())) {
                    refs.add(cap.journalId().toString());
                }
            }

            List<TransitionView> transitions = repo.listTransitions(tx, ctx.runId(), inst.id());
            List<String> actions = allowedNextActions(inst, false);

            return new InstructionDetail(
                    inst.id(), inst.kind(), inst.clientInstructionId(), inst.state(),
                    inst.currentRevision(), inst.version(), inst.parentInstructionId(), inst.makerActorId(),
                    src == null ? null : src.reference(),
                    dst == null ? null : dst.reference(),
                    rev.cashUnitId(), rev.totalPiastres(), rev.currency(), rev.policy(),
                    inst.postedJournalId(),
                    actions, List.copyOf(refs), List.copyOf(itemViews), transitions);
        });
    }

    public Position getAccountPosition(PaymentContext ctx, String accountReference) {
        Objects.requireNonNull(ctx, "ctx");
        if (accountReference == null || accountReference.isBlank()) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "accountReference", "accountReference is required");
        }
        return executeRead(ctx, "payments.account.position", tx -> {
            AccountInfo acct = auth.requireAccountByReference(
                    tx, ctx.runId(), accountReference, ctx.correlationId(), "accountReference");
            auth.authorizeAccountRead(tx, ctx, acct, PaymentAuthorization.ACTION_VIEW_ACCOUNT);
            AccountPosition pos = PositionService.getPosition(tx, ctx.runId(), acct.id())
                    .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                            ctx.correlationId(), "accountReference", "Account position not found"));
            return pos.toContractPosition(ctx.asOf());
        });
    }

    public Statement getAccountEntries(PaymentContext ctx, String accountReference, int afterSeq, int limit) {
        return getAccountEntries(ctx, accountReference, afterSeq, null, limit);
    }

    public Statement getAccountEntries(
            PaymentContext ctx, String accountReference, int afterSeq, Integer upperBound, int limit) {
        Objects.requireNonNull(ctx, "ctx");
        if (accountReference == null || accountReference.isBlank()) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "accountReference", "accountReference is required");
        }
        if (afterSeq < 0 || limit <= 0 || limit > 500) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                    "pagination", "Invalid statement pagination parameters");
        }
        return executeRead(ctx, "payments.account.entries", tx -> {
            AccountInfo acct = auth.requireAccountByReference(
                    tx, ctx.runId(), accountReference, ctx.correlationId(), "accountReference");
            auth.authorizeAccountRead(tx, ctx, acct, PaymentAuthorization.ACTION_VIEW_ACCOUNT);
            AccountPosition pos = PositionService.getPosition(tx, ctx.runId(), acct.id())
                    .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                            ctx.correlationId(), "accountReference", "Account position not found"));
            int bound = upperBound == null ? pos.lastSeq() : Math.min(upperBound, pos.lastSeq());

            String sql = """
                    SELECT l.journal, l.seq, l.account_seq, l.side, l.amount, p.business_date
                    FROM ledger.line l
                    JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                    JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                    WHERE l.run = ? AND l.account = ? AND l.account_seq > ? AND l.account_seq <= ?
                    ORDER BY l.account_seq ASC
                    LIMIT ?
                    """;
            List<Entry> entries = new ArrayList<>();
            int lastReturnedSeq = afterSeq;
            boolean hasMore = false;
            try (PreparedStatement ps = tx.prepareStatement(sql)) {
                ps.setObject(1, ctx.runId());
                ps.setObject(2, acct.id());
                ps.setInt(3, afterSeq);
                ps.setInt(4, bound);
                ps.setInt(5, limit + 1);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (entries.size() == limit) {
                            hasMore = true;
                            break;
                        }
                        int acctSeq = rs.getInt("account_seq");
                        UUID journalId = rs.getObject("journal", UUID.class);
                        entries.add(new Entry(
                                Integer.toString(acctSeq),
                                journalId.toString(),
                                MoneyMath.toContractMoney(rs.getLong("amount")),
                                rs.getString("side"),
                                rs.getDate("business_date").toLocalDate().toString()));
                        lastReturnedSeq = acctSeq;
                    }
                }
            }
            String nextCursor = hasMore ? Integer.toString(lastReturnedSeq) : null;
            return new Statement(List.copyOf(entries), nextCursor, Integer.toString(bound));
        });
    }

    public List<OutboxEventView> listInstructionOutboxEvents(PaymentContext ctx, UUID instructionId) {
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(instructionId, "instructionId");
        return executeRead(ctx, "payments.outbox.list", tx -> {
            InstructionRow inst = repo.findInstruction(tx, ctx.runId(), instructionId, false)
                    .orElseThrow(() -> new PaymentException(PaymentErrorCode.NOT_FOUND,
                            ctx.correlationId(), "instructionId", "Instruction not found in run"));
            RevisionRow rev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision())
                    .orElseThrow();
            List<PayrollItemRow> rawItems = inst.kind() == InstructionKind.PAYROLL
                    ? repo.listPayrollItems(tx, ctx.runId(), rev.id())
                    : List.of();
            List<HoldCaptureRow> holdCaptures = inst.kind() == InstructionKind.HOLD
                    ? listHoldCaptures(tx, ctx.runId(), inst.id())
                    : List.of();
            ReadAuthorization readAuth = authorizeInstructionRead(tx, ctx, inst, rev, rawItems, holdCaptures);
            if (readAuth.isRecipientScoped()) {
                auth.denyAndThrow(tx, ctx, readAuth.principal().actorId(), readAuth.principal().personId(), null,
                        PaymentAuthorization.ACTION_VIEW_INSTRUCTION,
                        "INSTRUCTION", inst.id(), PaymentAuthorization.PURPOSE_PAYMENT_READ,
                        AccessDenialCode.SCOPE_MISMATCH, "instructionId",
                        "Recipients cannot read raw instruction outbox events");
            }
            return repo.listOutboxEventsForAggregate(tx, ctx.runId(), instructionId);
        });
    }

    // =========================================================================
    // Internal Posting, Reversal, Validation & Serialization Helpers
    // =========================================================================

    private record PostedTransferLegs(PostingResult posting, UUID reciprocalPairId) {}

    private PostedTransferLegs postAccountToAccount(
            Connection tx,
            PaymentContext ctx,
            PeriodRecord period,
            UUID instructionId,
            UUID revisionId,
            String effect,
            AccountInfo debit,
            AccountInfo credit,
            long amount) {
        if (debit.book() == credit.book()) {
            PostingRequest postReq = new PostingRequest(
                    ctx.runId(), effect, JournalKind.ORDINARY, "J02:v1",
                    period.id(), revisionId, null, period.businessDate(), ctx.asOf(),
                    instructionId.toString(), MoneyMath.CURRENCY_EGP,
                    ctx.actorId(), ctx.correlationId(),
                    List.of(
                            PostingLine.forAccount(GL_CURRENT_DEPOSIT, debit.book(),
                                    debit.branchId(), debit.id(), Side.D, amount),
                            PostingLine.forAccount(GL_CURRENT_DEPOSIT, credit.book(),
                                    credit.branchId(), credit.id(), Side.C, amount)
                    ));
            return new PostedTransferLegs(postLedger(tx, postReq), null);
        }

        // Cross-book J03: 2010 -> 2120 in source book, 1120 -> 2010 in destination book with matched reciprocal pair.
        UUID pairId = deterministicId("pair", ctx.runId(), effect);
        ReciprocalPairRecord pair = LedgerService.createReciprocalPair(
                tx, ctx.runId(), pairId, instructionId,
                debit.book(), credit.book(), amount, null,
                ctx.actorId(), ctx.correlationId());
        PostingRequest postReq = new PostingRequest(
                ctx.runId(), effect, JournalKind.ORDINARY, "J03:v1",
                period.id(), revisionId, null, period.businessDate(), ctx.asOf(),
                instructionId.toString(), MoneyMath.CURRENCY_EGP,
                ctx.actorId(), ctx.correlationId(),
                List.of(
                        PostingLine.forAccount(GL_CURRENT_DEPOSIT, debit.book(),
                                debit.branchId(), debit.id(), Side.D, amount),
                        PostingLine.forGl(GL_DUE_TO_OTHER_BOOK, debit.book(),
                                debit.branchId(), Side.C, amount, LineDetailRef.pair(pair.id())),
                        PostingLine.forGl(GL_DUE_FROM_OTHER_BOOK, credit.book(),
                                credit.branchId(), Side.D, amount, LineDetailRef.pair(pair.id())),
                        PostingLine.forAccount(GL_CURRENT_DEPOSIT, credit.book(),
                                credit.branchId(), credit.id(), Side.C, amount)
                ));
        return new PostedTransferLegs(postLedger(tx, postReq), pair.id());
    }

    private PostingResult postReversalJournal(
            Connection tx,
            PaymentContext ctx,
            PeriodRecord period,
            InstructionRow revInst,
            RevisionRow revRow) throws SQLException {
        UUID originalJournalId = revRow.originalJournalId();
        long reversalAmount = revRow.totalPiastres();

        // Load original journal lines and any reciprocal pair references.
        record OrigLine(
                int seq, String glCode, Book book, UUID branchId, UUID servicingBranchId,
                UUID accountId, UUID cashUnitId, Side side, long amount, UUID pairId) {}

        String lineSql = """
                SELECT l.seq, g.code, l.book, l.branch, l.servicing_branch, l.account, l.cash_unit,
                       l.side, l.amount, d.pair
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                LEFT JOIN ledger.line_detail d
                       ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq AND d.pair IS NOT NULL
                WHERE l.run = ? AND l.journal = ?
                ORDER BY l.seq ASC
                """;
        List<OrigLine> origLines = new ArrayList<>();
        try (PreparedStatement ps = tx.prepareStatement(lineSql)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, originalJournalId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    origLines.add(new OrigLine(
                            rs.getInt("seq"),
                            rs.getString("code"),
                            Book.valueOf(rs.getString("book")),
                            rs.getObject("branch", UUID.class),
                            rs.getObject("servicing_branch", UUID.class),
                            rs.getObject("account", UUID.class),
                            rs.getObject("cash_unit", UUID.class),
                            Side.valueOf(rs.getString("side")),
                            rs.getLong("amount"),
                            rs.getObject("pair", UUID.class)));
                }
            }
        }
        if (origLines.isEmpty()) {
            throw new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(),
                    "originalJournalId", "Original journal lines not found");
        }

        // Lock any affected cash units in ascending UUID order and validate physical cash sufficiency.
        Map<UUID, Long> cashUnitDeltas = new TreeMap<>(Comparator.comparing(UUID::toString));
        for (OrigLine ol : origLines) {
            if (ol.cashUnitId() != null) {
                Side flipped = ol.side() == Side.D ? Side.C : Side.D;
                long delta = flipped == Side.D ? reversalAmount : -reversalAmount;
                cashUnitDeltas.merge(ol.cashUnitId(), delta, (a, b) -> MoneyMath.addExact(a, b, "cashDelta"));
            }
        }
        Map<UUID, CashUnitView> lockedCashUnits = new LinkedHashMap<>();
        for (Map.Entry<UUID, Long> entry : cashUnitDeltas.entrySet()) {
            CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), entry.getKey(), true).orElseThrow(() ->
                    new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(),
                            "cashUnitId", "Cash unit not found for reversal"));
            if (unit.state() != CashUnitState.OPEN) {
                throw new PaymentException(PaymentErrorCode.CASH_UNIT_INACTIVE, ctx.correlationId(),
                        "cashUnitId", "Cash unit must be OPEN to reverse cash movement");
            }
            long nextBal = MoneyMath.addExact(unit.balancePiastres(), entry.getValue(), "cashUnit.balance");
            if (nextBal < 0L) {
                throw new PaymentException(PaymentErrorCode.INSUFFICIENT_CASH, ctx.correlationId(),
                        "cashUnitId", "Insufficient physical cash in cash unit for deposit reversal");
            }
            lockedCashUnits.put(unit.id(), unit);
        }

        // Lock all affected accounts FOR SHARE in strict ascending UUID order against concurrent closure
        // before locking positions/posting the reversal journal.
        Set<UUID> affectedAccounts = collectAffectedAccountsForJournal(tx, ctx.runId(), originalJournalId);
        for (OrigLine ol : origLines) {
            if (ol.accountId() != null) {
                affectedAccounts.add(ol.accountId());
            }
        }
        lockAccountsForShare(tx, ctx.runId(), affectedAccounts, ctx.correlationId(), false, true);

        // A reversal offsets the exact subsidiary targets of the original.
        // A new pair would leave the original cross-book exposure open.
        Map<Integer, List<LineDetailRef>> byLine = new HashMap<>();
        try (var ps = tx.prepareStatement("""
                SELECT seq, role, pair, contract, asset, case_id, instruction, evidence
                FROM ledger.line_detail WHERE run=? AND journal=? ORDER BY seq,role
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, originalJournalId);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    for (var kind : LineDetailRef.TargetKind.values()) {
                        String column = kind == LineDetailRef.TargetKind.CASE ? "case_id" : kind.name().toLowerCase(java.util.Locale.ROOT);
                        UUID target = rs.getObject(column, UUID.class);
                        if (target != null) byLine.computeIfAbsent(rs.getInt("seq"), ignored -> new ArrayList<>())
                                .add(new LineDetailRef(rs.getString("role"), kind, target));
                    }
                }
            }
        }
        List<PostingLine> reversedLines = new ArrayList<>(origLines.size());
        for (OrigLine ol : origLines) {
            if (ol.pairId() != null) {
                if (ol.amount() != reversalAmount) throw new PaymentException(PaymentErrorCode.INVALID_INPUT,
                        ctx.correlationId(), "amount", "A reciprocal pair requires full reversal");
            }
            Side flipped = ol.side() == Side.D ? Side.C : Side.D;
            reversedLines.add(new PostingLine(
                    ol.glCode(), ol.book(), ol.branchId(), ol.servicingBranchId(),
                    ol.accountId(), ol.cashUnitId(), flipped, reversalAmount, byLine.getOrDefault(ol.seq(), List.of())));
        }
        String rule = origLines.stream().noneMatch(line -> line.pairId() != null) ? "J02:v1:REVERSAL" : "J03:v1:REVERSAL";
        String effect = "reversal:" + revInst.id() + ":r" + revRow.revision();
        PostingRequest postReq = new PostingRequest(
                ctx.runId(), effect, JournalKind.REVERSAL, rule,
                period.id(), revRow.id(), originalJournalId, period.businessDate(), ctx.asOf(),
                revInst.id().toString(), MoneyMath.CURRENCY_EGP,
                ctx.actorId(), ctx.correlationId(), reversedLines);
        PostingResult posted = postLedger(tx, postReq);

        for (Map.Entry<UUID, Long> entry : cashUnitDeltas.entrySet()) {
            CashUnitView unit = lockedCashUnits.get(entry.getKey());
            long nextBal = MoneyMath.addExact(unit.balancePiastres(), entry.getValue(), "cashUnit.balance");
            repo.updateCashUnitBalance(tx, ctx.runId(), unit.id(), nextBal, ctx.actorId(), ctx.correlationId());
        }
        return posted;
    }

    private CashUnitView lockOpenCashUnit(
            Connection tx, PaymentContext ctx, UUID cashUnitId, ScopedPrincipal principal, String action)
            throws SQLException {
        CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), cashUnitId, true).orElseThrow(() ->
                new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(),
                        "cashUnitId", "Cash unit not found in run"));
        if (unit.state() != CashUnitState.OPEN) {
            throw new PaymentException(PaymentErrorCode.CASH_UNIT_INACTIVE, ctx.correlationId(),
                    "cashUnitId", "Cash unit is not OPEN (state=" + unit.state() + ")");
        }
        if (unit.custodianActorId() != null) {
            UUID custodianPersonId = auth.resolveActorPersonId(
                    tx, ctx.runId(), unit.custodianActorId(), ctx.correlationId());
            if (!custodianPersonId.equals(principal.personId())) {
                auth.denyAndThrow(tx, ctx, principal.actorId(), principal.personId(), null,
                        action,
                        "CASH_UNIT", unit.id(), PaymentAuthorization.PURPOSE_BRANCH_CASH,
                        AccessDenialCode.SCOPE_MISMATCH, "cashUnitId",
                        "Cash unit is assigned to a different custodian");
            }
        }
        return unit;
    }

    private CommandStore.Result replayCashOperation(
            Connection tx, PaymentContext ctx, InstructionRow inst, String creationHash, String accountRef)
            throws SQLException {
        if (!inst.creationHash().equals(creationHash)) {
            throw new PaymentException(PaymentErrorCode.INTENT_CONFLICT, ctx.correlationId(),
                    "clientInstructionId", "clientInstructionId already exists with a different creation payload");
        }
        RevisionRow rev = repo.findRevision(tx, ctx.runId(), inst.id(), inst.currentRevision()).orElseThrow();
        CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), rev.cashUnitId(), false).orElseThrow();
        Long acctBooked = null;
        UUID acctId = rev.targetAccountId() != null ? rev.targetAccountId() : rev.sourceAccountId();
        if (acctId != null) {
            acctBooked = PositionService.getPosition(tx, ctx.runId(), acctId)
                    .map(AccountPosition::booked).orElse(null);
        }
        CashOperationResult out = new CashOperationResult(
                inst.id(), inst.currentRevision(), inst.state(), inst.postedJournalId(),
                unit.id(), unit.balancePiastres(), accountRef, acctBooked,
                inst.state() == InstructionState.POSTED);
        return new CommandStore.Result(200, toCashOpJson(out));
    }

    private CommandStore.Result replayTransfer(
            Connection tx, PaymentContext ctx, InstructionRow inst, String creationHash, boolean crossBook)
            throws SQLException {
        if (!inst.creationHash().equals(creationHash)) {
            throw new PaymentException(PaymentErrorCode.INTENT_CONFLICT, ctx.correlationId(),
                    "clientInstructionId", "Transfer clientInstructionId already exists with a different payload");
        }
        UUID pairId = null;
        if (crossBook && inst.state() == InstructionState.POSTED) {
            String sql = "SELECT id FROM ledger.reciprocal_pair WHERE run = ? AND instruction = ? LIMIT 1";
            try (PreparedStatement ps = tx.prepareStatement(sql)) {
                ps.setObject(1, ctx.runId());
                ps.setObject(2, inst.id());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        pairId = rs.getObject(1, UUID.class);
                    }
                }
            }
        }
        TransferResult out = new TransferResult(inst.id(), inst.currentRevision(), inst.state(),
                inst.state() == InstructionState.POSTED, inst.postedJournalId(), pairId, crossBook);
        return new CommandStore.Result(200, toTransferJson(out));
    }

    private AccessDecision authorizeInstructionAction(
            Connection tx,
            PaymentContext ctx,
            InstructionRow inst,
            RevisionRow rev,
            String action,
            Long amount) throws SQLException {
        String purpose = switch (inst.kind()) {
            case PAYROLL -> PaymentAuthorization.PURPOSE_CORPORATE_PAYMENTS;
            case OPENING_CASH, CASH_DEPOSIT, CASH_WITHDRAWAL -> PaymentAuthorization.PURPOSE_BRANCH_CASH;
            default -> PaymentAuthorization.PURPOSE_PAYMENT_OPS;
        };
        if (PaymentAuthorization.ACTION_REQUEST_REVERSAL.equals(action)
                || PaymentAuthorization.ACTION_APPROVE_REVERSAL.equals(action)) {
            purpose = PaymentAuthorization.PURPOSE_PAYMENT_OPS;
        }
        UUID acctId = rev.sourceAccountId() != null ? rev.sourceAccountId() : rev.targetAccountId();
        if (acctId != null) {
            AccountInfo acct = auth.findAccountById(tx, ctx.runId(), acctId).orElseThrow(() ->
                    new PaymentException(PaymentErrorCode.NOT_FOUND, ctx.correlationId(), "account",
                            "Referenced account not found"));
            return auth.requireGrant(tx, ctx, action, purpose,
                    "ACCOUNT", acct.id(), acct.branchId(), acct.book(), amount);
        }
        if (rev.cashUnitId() != null) {
            CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), rev.cashUnitId(), false).orElseThrow();
            return auth.requireGrant(tx, ctx, action, purpose,
                    "BRANCH", unit.branchId(), unit.branchId(), unit.book(), amount);
        }
        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, ctx.correlationId(),
                "instructionId", "Instruction revision has no scopeable account or cash unit");
    }

    private record ReadAuthorization(ScopedPrincipal principal, Set<UUID> recipientAccountIds) {
        boolean isRecipientScoped() {
            return !recipientAccountIds.isEmpty();
        }
    }

    /**
     * Authorizes instruction read access under EG07 secrecy rules.
     * Any caller who does not own the source account and owns one or more destination accounts
     * receives strictly least-privilege recipient scoping regardless of additional roles held.
     */
    private ReadAuthorization authorizeInstructionRead(
            Connection tx,
            PaymentContext ctx,
            InstructionRow inst,
            RevisionRow rev,
            List<PayrollItemRow> payrollItems,
            List<HoldCaptureRow> holdCaptures) throws SQLException {
        ScopedPrincipal principal = auth.requireActiveHumanPrincipal(tx, ctx,
                PaymentAuthorization.ACTION_VIEW_INSTRUCTION,
                PaymentAuthorization.PURPOSE_PAYMENT_READ,
                "INSTRUCTION", inst.id());

        boolean ownsSource = rev.sourceAccountId() != null && auth.isPersonAccountOwner(
                tx, ctx.runId(), rev.sourceAccountId(), principal.personId(), ctx.asOf());
        if (!ownsSource) {
            Set<UUID> ownedDestAccounts = new LinkedHashSet<>();
            if (rev.targetAccountId() != null
                    && auth.isPersonAccountOwner(tx, ctx.runId(), rev.targetAccountId(), principal.personId(), ctx.asOf())) {
                ownedDestAccounts.add(rev.targetAccountId());
            }
            if (inst.kind() == InstructionKind.PAYROLL) {
                for (PayrollItemRow item : payrollItems) {
                    if (auth.isPersonAccountOwner(tx, ctx.runId(), item.destinationAccountId(),
                            principal.personId(), ctx.asOf())) {
                        ownedDestAccounts.add(item.destinationAccountId());
                    }
                }
            }
            if (inst.kind() == InstructionKind.HOLD) {
                for (HoldCaptureRow cap : holdCaptures) {
                    if (auth.isPersonAccountOwner(tx, ctx.runId(), cap.creditAccountId(),
                            principal.personId(), ctx.asOf())) {
                        ownedDestAccounts.add(cap.creditAccountId());
                    }
                }
            }
            if (!ownedDestAccounts.isEmpty()) {
                if (inst.kind() == InstructionKind.PAYROLL) {
                    if (inst.state() != InstructionState.POSTED && inst.state() != InstructionState.PARTIAL) {
                        auth.denyAndThrow(tx, ctx, principal.actorId(), principal.personId(), null,
                                PaymentAuthorization.ACTION_VIEW_INSTRUCTION,
                                "INSTRUCTION", inst.id(), PaymentAuthorization.PURPOSE_PAYMENT_READ,
                                AccessDenialCode.SCOPE_MISMATCH, "instructionId",
                                "Recipient cannot view unposted instruction");
                    }
                    Set<UUID> postedOwnedDests = new LinkedHashSet<>();
                    for (PayrollItemRow item : payrollItems) {
                        if ("POSTED".equals(item.state()) && ownedDestAccounts.contains(item.destinationAccountId())) {
                            postedOwnedDests.add(item.destinationAccountId());
                        }
                    }
                    if (postedOwnedDests.isEmpty()) {
                        auth.denyAndThrow(tx, ctx, principal.actorId(), principal.personId(), null,
                                PaymentAuthorization.ACTION_VIEW_INSTRUCTION,
                                "INSTRUCTION", inst.id(), PaymentAuthorization.PURPOSE_PAYMENT_READ,
                                AccessDenialCode.SCOPE_MISMATCH, "instructionId",
                                "Recipient has no posted item on this instruction");
                    }
                    ownedDestAccounts = postedOwnedDests;
                } else if (inst.kind() != InstructionKind.HOLD) {
                    if (inst.state() != InstructionState.POSTED && inst.state() != InstructionState.PARTIAL) {
                        auth.denyAndThrow(tx, ctx, principal.actorId(), principal.personId(), null,
                                PaymentAuthorization.ACTION_VIEW_INSTRUCTION,
                                "INSTRUCTION", inst.id(), PaymentAuthorization.PURPOSE_PAYMENT_READ,
                                AccessDenialCode.SCOPE_MISMATCH, "instructionId",
                                "Recipient cannot view unposted instruction");
                    }
                }

                if (ownedDestAccounts.size() == 1) {
                    UUID destId = ownedDestAccounts.iterator().next();
                    AccountInfo destAcct = auth.findAccountById(tx, ctx.runId(), destId).orElseThrow();
                    String purpose = destAcct.isClosed()
                            ? PaymentAuthorization.PURPOSE_EXCEPTIONAL_DISCLOSURE
                            : PaymentAuthorization.PURPOSE_PAYMENT_READ;
                    auth.requireGrant(tx, ctx, PaymentAuthorization.ACTION_VIEW_INSTRUCTION, purpose,
                            "ACCOUNT", destAcct.id(), destAcct.branchId(), destAcct.book(), null);
                    return new ReadAuthorization(principal, Set.of(destId));
                }

                Set<UUID> authorizedDests = new LinkedHashSet<>();
                AccessDecision firstDenial = null;
                for (UUID destId : ownedDestAccounts) {
                    AccountInfo destAcct = auth.findAccountById(tx, ctx.runId(), destId).orElseThrow();
                    String purpose = destAcct.isClosed()
                            ? PaymentAuthorization.PURPOSE_EXCEPTIONAL_DISCLOSURE
                            : PaymentAuthorization.PURPOSE_PAYMENT_READ;
                    AccessDecision dec = accessService.authorize(tx, AccessRequest.of(
                            ctx.runId(), ctx.actorId(), PaymentAuthorization.ACTION_VIEW_INSTRUCTION, purpose,
                            ctx.policy(), "ACCOUNT", destAcct.id(), destAcct.branchId(),
                            PaymentAuthorization.toAccessBook(destAcct.book()), null, ctx.asOf(),
                            ctx.correlationId(), false));
                    if (dec.allowed()) {
                        authorizedDests.add(destId);
                    } else if (firstDenial == null) {
                        firstDenial = dec;
                    }
                }
                if (authorizedDests.isEmpty()) {
                    throw new AccessDeniedException(
                            firstDenial != null && firstDenial.denialCode() != null
                                    ? firstDenial.denialCode()
                                    : AccessDenialCode.NO_ACTIVE_GRANT,
                            ctx.correlationId(),
                            "instructionId",
                            firstDenial != null ? firstDenial.detail() : "Recipient lacks VIEW_INSTRUCTION authority");
                }
                return new ReadAuthorization(principal, Set.copyOf(authorizedDests));
            }
        }

        UUID scopeAcctId = rev.sourceAccountId() != null ? rev.sourceAccountId() : rev.targetAccountId();
        if (scopeAcctId != null) {
            AccountInfo acct = auth.findAccountById(tx, ctx.runId(), scopeAcctId).orElseThrow();
            String purpose = acct.isClosed()
                    ? PaymentAuthorization.PURPOSE_EXCEPTIONAL_DISCLOSURE
                    : PaymentAuthorization.PURPOSE_PAYMENT_READ;
            auth.requireGrant(tx, ctx, PaymentAuthorization.ACTION_VIEW_INSTRUCTION, purpose,
                    "ACCOUNT", acct.id(), acct.branchId(), acct.book(), null);
            return new ReadAuthorization(principal, Set.of());
        }
        if (rev.cashUnitId() != null) {
            CashUnitView unit = repo.findCashUnit(tx, ctx.runId(), rev.cashUnitId(), false).orElseThrow();
            auth.requireGrant(tx, ctx, PaymentAuthorization.ACTION_VIEW_INSTRUCTION,
                    PaymentAuthorization.PURPOSE_PAYMENT_READ,
                    "BRANCH", unit.branchId(), unit.branchId(), unit.book(), null);
            return new ReadAuthorization(principal, Set.of());
        }
        throw new PaymentException(PaymentErrorCode.FORBIDDEN, ctx.correlationId(),
                "instructionId", "Unable to determine read scope for instruction");
    }

    private void insertRoleGrantApprovalRow(
            Connection tx,
            PaymentContext ctx,
            UUID instructionId,
            UUID revisionId,
            int revisionNo,
            UUID checkerPersonId,
            UUID makerPersonId,
            UUID roleGrantId,
            ApprovalDecision decision) throws SQLException {
        String sql = """
                INSERT INTO organization.approval (
                    run, id, instruction, revision, revision_no, person, actor, maker_person,
                    mandate, role_grant, decision, policy, decided, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, instructionId);
            ps.setObject(4, revisionId);
            ps.setInt(5, revisionNo);
            ps.setObject(6, checkerPersonId);
            ps.setObject(7, ctx.actorId());
            ps.setObject(8, makerPersonId);
            ps.setObject(9, roleGrantId);
            ps.setString(10, decision.name());
            ps.setString(11, ctx.policy());
            ps.setTimestamp(12, Timestamp.from(ctx.asOf()));
            ps.setObject(13, ctx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            if ("23505".equals(ex.getSQLState())) {
                auth.denyAndThrow(tx, ctx, ctx.actorId(), checkerPersonId, null,
                        PaymentAuthorization.ACTION_APPROVE_REVERSAL,
                        "INSTRUCTION_REVISION", revisionId, PaymentAuthorization.PURPOSE_PAYMENT_OPS,
                        AccessDenialCode.DUPLICATE_APPROVAL, "approver",
                        "Person already recorded an approval decision on this reversal revision");
            }
            throw ex;
        }
    }

    private UUID resolveOriginalJournalForReversal(
            Connection tx, UUID runId, InstructionRow orig, RevisionRow origRev,
            String payrollItemKey, UUID correlationId) throws SQLException {
        if (orig.postedJournalId() != null && payrollItemKey == null) {
            return orig.postedJournalId();
        }
        if (orig.kind() == InstructionKind.PAYROLL) {
            List<PayrollItemRow> items = repo.listPayrollItems(tx, runId, origRev.id());
            if (payrollItemKey != null) {
                for (PayrollItemRow item : items) {
                    if (payrollItemKey.equals(item.itemKey()) && item.journalId() != null) {
                        return item.journalId();
                    }
                }
                throw new PaymentException(PaymentErrorCode.NOT_FOUND, correlationId,
                        "payrollItemKey", "Posted payroll item not found for reversal");
            }
            List<PayrollItemRow> posted = items.stream().filter(i -> i.journalId() != null).toList();
            if (posted.size() == 1) {
                return posted.get(0).journalId();
            }
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                    "payrollItemKey", "Multi-item payroll reversal requires specifying payrollItemKey");
        }
        if (orig.kind() == InstructionKind.HOLD) {
            List<HoldCaptureRow> captures = listHoldCaptures(tx, runId, orig.id());
            if (payrollItemKey != null) {
                for (HoldCaptureRow cap : captures) {
                    if (payrollItemKey.equals(cap.captureId())) {
                        return cap.journalId();
                    }
                }
                throw new PaymentException(PaymentErrorCode.NOT_FOUND, correlationId,
                        "captureId", "Hold capture not found for reversal");
            }
            if (captures.size() == 1) {
                return captures.get(0).journalId();
            }
            if (captures.size() > 1) {
                throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                        "captureId", "Multi-capture hold reversal requires specifying captureId");
            }
        }
        throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                "originalInstructionId", "Original instruction has no posted journal to reverse");
    }

    // ---- Account Closure Locking, Hold Locking & Durable Hold-Capture Helpers ----

    private record HoldCaptureRow(
            UUID id,
            UUID instructionId,
            UUID holdId,
            String captureId,
            String requestHash,
            UUID creditAccountId,
            long amountPiastres,
            boolean releaseRemainder,
            UUID journalId,
            UUID reciprocalPairId,
            long capturedTotal,
            long remainingAfter,
            String holdState,
            InstructionState instructionState) {
        HoldCaptureResult toResult() {
            return new HoldCaptureResult(
                    instructionId, holdId, journalId, reciprocalPairId,
                    capturedTotal, remainingAfter, holdState, instructionState, captureId);
        }
    }

    private Set<UUID> collectAffectedAccountsForJournal(Connection tx, UUID runId, UUID journalId)
            throws SQLException {
        Set<UUID> accounts = new TreeSet<>(Comparator.comparing(UUID::toString));
        String lineAcctSql = """
                SELECT DISTINCT l.account
                FROM ledger.line l
                WHERE l.run = ? AND l.journal = ? AND l.account IS NOT NULL
                """;
        try (PreparedStatement ps = tx.prepareStatement(lineAcctSql)) {
            ps.setObject(1, runId);
            ps.setObject(2, journalId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    accounts.add(rs.getObject(1, UUID.class));
                }
            }
        }
        String facilityAcctSql = """
                SELECT DISTINCT p.account
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
                     AND d.contract IS NOT NULL
                JOIN accounts.position p ON p.run = d.run AND p.facility = d.contract
                WHERE l.run = ? AND l.journal = ? AND g.code = '1220'
                """;
        try (PreparedStatement ps = tx.prepareStatement(facilityAcctSql)) {
            ps.setObject(1, runId);
            ps.setObject(2, journalId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    accounts.add(rs.getObject(1, UUID.class));
                }
            }
        }
        return accounts;
    }

    private Map<UUID, AccountInfo> lockAccountsForShare(
            Connection tx,
            UUID runId,
            Collection<UUID> accountIds,
            UUID correlationId,
            boolean requireActive,
            boolean rejectClosed) throws SQLException {
        if (accountIds == null || accountIds.isEmpty()) {
            return Map.of();
        }
        TreeSet<UUID> sorted = new TreeSet<>(Comparator.comparing(UUID::toString));
        for (UUID id : accountIds) {
            if (id != null) {
                sorted.add(id);
            }
        }
        if (sorted.isEmpty()) {
            return Map.of();
        }
        UUID[] idArray = sorted.toArray(UUID[]::new);
        String sql = """
                SELECT id, branch, reference, status, book, currency, opened, closed, template
                FROM accounts.account
                WHERE run = ? AND id = ANY(?)
                ORDER BY id ASC
                FOR SHARE
                """;
        Map<UUID, AccountInfo> locked = new LinkedHashMap<>();
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, runId);
            Array pgArray = tx.createArrayOf("uuid", idArray);
            try {
                ps.setArray(2, pgArray);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Date closedDate = rs.getDate("closed");
                        AccountInfo info = new AccountInfo(
                                rs.getObject("id", UUID.class),
                                rs.getObject("branch", UUID.class),
                                rs.getString("reference"),
                                rs.getString("status"),
                                Book.valueOf(rs.getString("book")),
                                rs.getString("currency"),
                                rs.getDate("opened").toLocalDate(),
                                closedDate == null ? null : closedDate.toLocalDate(),
                                rs.getObject("template", UUID.class));
                        locked.put(info.id(), info);
                    }
                }
            } finally {
                pgArray.free();
            }
        }
        for (UUID id : sorted) {
            AccountInfo info = locked.get(id);
            if (info == null) {
                throw new PaymentException(PaymentErrorCode.NOT_FOUND, correlationId,
                        "account", "Account not found in run");
            }
            if (rejectClosed && info.isClosed()) {
                throw new PaymentException(PaymentErrorCode.ACCOUNT_INACTIVE, correlationId,
                        "account", "Account is CLOSED");
            }
            if (requireActive) {
                if (!info.isActive()) {
                    throw new PaymentException(PaymentErrorCode.ACCOUNT_INACTIVE, correlationId,
                            "account", "Account is not ACTIVE or has been closed");
                }
                if (!MoneyMath.CURRENCY_EGP.equals(info.currency())) {
                    throw new PaymentException(PaymentErrorCode.INVALID_CURRENCY, correlationId,
                            "account", "Account currency must be EGP");
                }
            }
        }
        return locked;
    }

    private void lockPositionExclusive(Connection tx, UUID runId, UUID accountId) throws SQLException {
        String sql = "SELECT 1 FROM accounts.position WHERE run = ? AND account = ? FOR UPDATE";
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, accountId);
            ps.executeQuery().close();
        }
    }

    private HoldRecord lockHoldExclusive(Connection tx, UUID runId, UUID holdId, UUID correlationId)
            throws SQLException {
        String sql = """
                SELECT id, run, account, instruction, original, captured, released, expires, state, version, updated_at
                FROM accounts.hold
                WHERE run = ? AND id = ?
                FOR UPDATE
                """;
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, holdId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new PaymentException(PaymentErrorCode.NOT_FOUND, correlationId,
                            "holdId", "Hold not found in run");
                }
                Timestamp updated = rs.getTimestamp("updated_at");
                return new HoldRecord(
                        rs.getObject("id", UUID.class),
                        rs.getObject("run", UUID.class),
                        rs.getObject("account", UUID.class),
                        rs.getObject("instruction", UUID.class),
                        rs.getLong("original"),
                        rs.getLong("captured"),
                        rs.getLong("released"),
                        rs.getTimestamp("expires").toInstant(),
                        bank.accounting.HoldState.valueOf(rs.getString("state")),
                        rs.getLong("version"),
                        updated == null ? null : updated.toInstant());
            }
        }
    }

    private Optional<HoldCaptureRow> findHoldCaptureByDomainId(
            Connection tx, UUID runId, UUID holdId, String captureId) throws SQLException {
        String sql = """
                SELECT id, instruction, hold, capture_id, request_hash, credit_account, amount,
                       release_remainder, journal, reciprocal_pair, captured_total, remaining_after,
                       hold_state, instruction_state
                FROM payments.hold_capture
                WHERE run = ? AND hold = ? AND capture_id = ?
                """;
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, holdId);
            ps.setString(3, captureId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapHoldCaptureRow(rs)) : Optional.empty();
            }
        }
    }

    private List<HoldCaptureRow> listHoldCaptures(Connection tx, UUID runId, UUID instructionId)
            throws SQLException {
        String sql = """
                SELECT id, instruction, hold, capture_id, request_hash, credit_account, amount,
                       release_remainder, journal, reciprocal_pair, captured_total, remaining_after,
                       hold_state, instruction_state
                FROM payments.hold_capture
                WHERE run = ? AND instruction = ?
                ORDER BY created_at ASC, id ASC
                """;
        List<HoldCaptureRow> rows = new ArrayList<>();
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(mapHoldCaptureRow(rs));
                }
            }
        }
        return rows;
    }

    private int countHoldCaptures(Connection tx, UUID runId, UUID instructionId) throws SQLException {
        String sql = "SELECT count(*) FROM payments.hold_capture WHERE run = ? AND instruction = ?";
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, instructionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private void insertHoldCapture(
            Connection tx,
            UUID runId,
            UUID id,
            UUID instructionId,
            UUID holdId,
            String captureId,
            String requestHash,
            UUID creditAccountId,
            long amountPiastres,
            boolean releaseRemainder,
            UUID journalId,
            UUID reciprocalPairId,
            long capturedTotal,
            long remainingAfter,
            String holdState,
            String instructionState,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO payments.hold_capture (
                    run, id, instruction, hold, capture_id, request_hash, credit_account, amount,
                    release_remainder, journal, reciprocal_pair, captured_total, remaining_after,
                    hold_state, instruction_state, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            ps.setObject(3, instructionId);
            ps.setObject(4, holdId);
            if (captureId != null) {
                ps.setString(5, captureId);
            } else {
                ps.setNull(5, Types.VARCHAR);
            }
            ps.setString(6, requestHash);
            ps.setObject(7, creditAccountId);
            ps.setLong(8, amountPiastres);
            ps.setBoolean(9, releaseRemainder);
            ps.setObject(10, journalId);
            if (reciprocalPairId != null) {
                ps.setObject(11, reciprocalPairId);
            } else {
                ps.setNull(11, Types.OTHER);
            }
            ps.setLong(12, capturedTotal);
            ps.setLong(13, remainingAfter);
            ps.setString(14, holdState);
            ps.setString(15, instructionState);
            ps.setObject(16, actorId);
            ps.setObject(17, correlationId);
            ps.executeUpdate();
        }
    }

    private static HoldCaptureRow mapHoldCaptureRow(ResultSet rs) throws SQLException {
        return new HoldCaptureRow(
                rs.getObject("id", UUID.class),
                rs.getObject("instruction", UUID.class),
                rs.getObject("hold", UUID.class),
                rs.getString("capture_id"),
                rs.getString("request_hash"),
                rs.getObject("credit_account", UUID.class),
                rs.getLong("amount"),
                rs.getBoolean("release_remainder"),
                rs.getObject("journal", UUID.class),
                rs.getObject("reciprocal_pair", UUID.class),
                rs.getLong("captured_total"),
                rs.getLong("remaining_after"),
                rs.getString("hold_state"),
                InstructionState.valueOf(rs.getString("instruction_state")));
    }

    private long computeRemainingReversibleAmount(Connection tx, UUID runId, UUID originalJournalId)
            throws SQLException {
        Book primaryBook = resolvePrimaryBookForJournal(tx, runId, originalJournalId);
        String sql = """
                SELECT
                    COALESCE((SELECT SUM(l.amount::numeric) FROM ledger.line l
                              WHERE l.run = ? AND l.journal = ? AND l.book = ? AND l.side = 'D'), 0)
                    -
                    COALESCE((SELECT SUM(l.amount::numeric)
                              FROM ledger.journal j
                              JOIN ledger.line l ON l.run = j.run AND l.journal = j.id
                              WHERE j.run = ? AND j.original = ? AND j.kind = 'REVERSAL'
                                AND l.book = ? AND l.side = 'D'), 0) AS remaining
                """;
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, originalJournalId);
            ps.setString(3, primaryBook.name());
            ps.setObject(4, runId);
            ps.setObject(5, originalJournalId);
            ps.setString(6, primaryBook.name());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return Math.max(0L, rs.getBigDecimal("remaining").longValueExact());
            }
        }
    }

    private Book resolvePrimaryBookForJournal(Connection tx, UUID runId, UUID journalId) throws SQLException {
        String sql = "SELECT book FROM ledger.line WHERE run = ? AND journal = ? ORDER BY seq ASC LIMIT 1";
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, journalId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new PaymentException(PaymentErrorCode.NOT_FOUND, UUID.randomUUID(),
                            "originalJournalId", "Original journal has no lines");
                }
                return Book.valueOf(rs.getString(1));
            }
        }
    }

    private PeriodRecord requireOpenPeriod(Connection tx, PaymentContext ctx) {
        return PeriodService.getOpenPeriod(tx, ctx.runId()).orElseThrow(() ->
                new PaymentException(PaymentErrorCode.PERIOD_CLOSED, ctx.correlationId(),
                        "period", "No OPEN accounting period in run"));
    }

    private static PostingResult postLedger(Connection tx, PostingRequest req) {
        try {
            return LedgerService.post(tx, req);
        } catch (AccountingException ex) {
            rethrowIfSerializationSql(ex);
            throw ex;
        }
    }

    private static HoldRecord placeHoldSafe(
            Connection tx, UUID run, UUID accountId, UUID instructionId,
            long amount, Instant expiresAt, UUID actor, UUID correlation) {
        try {
            return HoldService.placeHold(tx, run, accountId, instructionId, amount, expiresAt, actor, correlation);
        } catch (AccountingException ex) {
            rethrowIfSerializationSql(ex);
            throw ex;
        }
    }

    private static HoldRecord.CaptureResult captureHoldSafe(
            Connection tx, UUID run, UUID holdId, long amount, boolean releaseRemainder, PostingRequest req) {
        try {
            return HoldService.captureHold(tx, run, holdId, amount, releaseRemainder, req);
        } catch (AccountingException ex) {
            rethrowIfSerializationSql(ex);
            throw ex;
        }
    }

    private static HoldRecord releaseHoldSafe(
            Connection tx, UUID run, UUID holdId, long amount, UUID actor, UUID correlation) {
        try {
            return HoldService.releaseHold(tx, run, holdId, amount, actor, correlation);
        } catch (AccountingException ex) {
            rethrowIfSerializationSql(ex);
            throw ex;
        }
    }

    private static void rethrowIfSerializationSql(AccountingException ex) {
        if (ex.errorCode() == AccountingException.ErrorCode.SERIALIZATION_FAILURE
                && ex.getCause() instanceof SQLException sqlEx) {
            throw new SerializationRetryCarrier(sqlEx);
        }
    }

    private static final class SerializationRetryCarrier extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final SQLException sqlException;

        SerializationRetryCarrier(SQLException sqlException) {
            super(sqlException);
            this.sqlException = sqlException;
        }
    }

    private CommandStore.Result executeCommand(
            PaymentContext ctx,
            String operationName,
            ObjectNode economicInput,
            CommandStore.Authorization authorize,
            CommandStore.Operation operation) {
        String requestKey = ctx.requireRequestKey();
        CommandStore.Key key = new CommandStore.Key(ctx.runId(), ctx.actorId(), operationName, requestKey);
        try {
            return commandStore.run(key, economicInput,
                    tx -> {
                        try {
                            authorize.check(tx);
                        } catch (SerializationRetryCarrier carrier) {
                            throw carrier.sqlException;
                        }
                    },
                    tx -> {
                        try {
                            return operation.execute(tx);
                        } catch (SerializationRetryCarrier carrier) {
                            throw carrier.sqlException;
                        }
                    });
        } catch (PaymentException ex) {
            throw ex;
        } catch (CommandStore.KeyReused ex) {
            throw PaymentException.fromKeyReused(ex, ctx.correlationId());
        } catch (AccessDeniedException ex) {
            throw PaymentException.fromAccess(ex, ctx.correlationId());
        } catch (AccountingException ex) {
            throw PaymentException.fromAccounting(ex, ctx.correlationId());
        } catch (SQLException ex) {
            throw PaymentException.fromSql(ex, ctx.correlationId(), operationName);
        }
    }

    @FunctionalInterface
    private interface ReadAction<T> {
        T run(Connection tx) throws SQLException;
    }

    private <T> T executeRead(PaymentContext ctx, String opName, ReadAction<T> action) {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                T result = action.run(conn);
                conn.commit();
                return result;
            } catch (SQLException | RuntimeException ex) {
                try {
                    conn.rollback();
                } catch (SQLException abort) {
                    ex.addSuppressed(abort);
                }
                throw ex;
            }
        } catch (PaymentException ex) {
            throw ex;
        } catch (AccessDeniedException ex) {
            throw PaymentException.fromAccess(ex, ctx.correlationId());
        } catch (AccountingException ex) {
            throw PaymentException.fromAccounting(ex, ctx.correlationId());
        } catch (SQLException ex) {
            throw PaymentException.fromSql(ex, ctx.correlationId(), opName);
        }
    }

    // ---- Validation & Canonicalization Helpers ----

    record ValidatedPayrollItem(String itemKey, String creditAccountRef, long amount) {}

    record ValidatedPayrollItems(List<ValidatedPayrollItem> items, long total) {}

    record ResolvedPayrollItem(String itemKey, AccountInfo destination, long amount) {}

    static ValidatedPayrollItems validatePayrollItems(
            List<PayrollItem> items, String debitAccountRef, UUID correlationId) {
        if (items == null || items.isEmpty()) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                    "items", "Payroll must contain at least one item");
        }
        Set<String> seenKeys = new HashSet<>();
        List<ValidatedPayrollItem> validated = new ArrayList<>(items.size());
        long total = 0L;
        for (int i = 0; i < items.size(); i++) {
            PayrollItem item = items.get(i);
            String prefix = "items[" + i + "]";
            if (item == null) {
                throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId, prefix, "Null payroll item");
            }
            validateId(item.itemId(), correlationId, prefix + ".itemId");
            if (!seenKeys.add(item.itemId())) {
                throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                        prefix + ".itemId", "Duplicate payroll itemId: " + item.itemId());
            }
            if (item.creditAccountId() == null || item.creditAccountId().isBlank()) {
                throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                        prefix + ".creditAccountId", "creditAccountId is required");
            }
            if (debitAccountRef != null && debitAccountRef.equals(item.creditAccountId())) {
                throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                        prefix + ".creditAccountId", "Payroll item creditAccountId cannot equal debitAccountId");
            }
            long amt = parsePositiveMoney(item.amount(), correlationId, prefix + ".amount.piastres");
            try {
                total = Math.addExact(total, amt);
            } catch (ArithmeticException overflow) {
                throw new PaymentException(PaymentErrorCode.INVALID_AMOUNT, correlationId,
                        "items", "Payroll total overflows signed 64-bit piastres");
            }
            validated.add(new ValidatedPayrollItem(item.itemId(), item.creditAccountId(), amt));
        }
        return new ValidatedPayrollItems(List.copyOf(validated), total);
    }

    private List<ResolvedPayrollItem> resolvePayrollItemAccounts(
            Connection tx, UUID runId, UUID debitAccountId, List<ValidatedPayrollItem> items, UUID correlationId)
            throws SQLException {
        List<ResolvedPayrollItem> resolved = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            ValidatedPayrollItem item = items.get(i);
            AccountInfo credit = auth.requireActiveAccountByReference(
                    tx, runId, item.creditAccountRef(), correlationId, "items[" + i + "].creditAccountId");
            if (credit.id().equals(debitAccountId)) {
                throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                        "items[" + i + "].creditAccountId", "Payroll credit account cannot equal debit account");
            }
            resolved.add(new ResolvedPayrollItem(item.itemKey(), credit, item.amount()));
        }
        return resolved;
    }

    private static void verifyPayrollManifestTotal(List<PayrollItemRow> items, long expectedTotal, UUID correlationId) {
        if (items.isEmpty()) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                    "items", "Payroll manifest has no items");
        }
        long sum = 0L;
        for (PayrollItemRow item : items) {
            sum = MoneyMath.addExact(sum, item.amountPiastres(), "manifestTotal");
        }
        if (sum != expectedTotal) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                    "items", "Payroll manifest item total does not match revision total");
        }
    }

    static long parsePositiveMoney(Money money, UUID correlationId, String field) {
        if (money == null) {
            throw new PaymentException(PaymentErrorCode.INVALID_AMOUNT, correlationId, field, "Money amount is required");
        }
        if (!MoneyMath.CURRENCY_EGP.equals(money.currency())) {
            throw new PaymentException(PaymentErrorCode.INVALID_CURRENCY, correlationId,
                    field, "Only EGP currency is supported");
        }
        try {
            return MoneyMath.parsePositivePiastres(money.piastres(), field);
        } catch (AccountingException ex) {
            throw new PaymentException(PaymentErrorCode.INVALID_AMOUNT, correlationId, field, ex.getMessage());
        }
    }

    static void validateId(String value, UUID correlationId, String field) {
        if (value == null || !value.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                    field, field + " must match [A-Za-z0-9._:-]{1,128}");
        }
    }

    static int validateRevisionNo(long revision, UUID correlationId) {
        if (revision <= 0L || revision > Integer.MAX_VALUE) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                    "revision", "revision must be a positive 32-bit integer");
        }
        return (int) revision;
    }

    static ApprovalDecision parseApprovalDecision(String decision, UUID correlationId) {
        if (decision == null || decision.isBlank()) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                    "decision", "decision must be APPROVE or REJECT");
        }
        try {
            return ApprovalDecision.valueOf(decision);
        } catch (IllegalArgumentException ex) {
            throw new PaymentException(PaymentErrorCode.INVALID_INPUT, correlationId,
                    "decision", "decision must be APPROVE or REJECT");
        }
    }

    static ObjectNode payrollCanonicalInput(
            String clientInstructionId, String debitAccountRef, ValidatedPayrollItems validated) {
        ObjectNode node = MAPPER.createObjectNode()
                .put("clientInstructionId", clientInstructionId)
                .put("debitAccountId", debitAccountRef)
                .put("total", validated.total())
                .put("currency", MoneyMath.CURRENCY_EGP);
        node.set("items", payrollItemsArray(validated));
        return node;
    }

    private static ArrayNode payrollItemsArray(ValidatedPayrollItems validated) {
        ArrayNode arr = MAPPER.createArrayNode();
        for (ValidatedPayrollItem item : validated.items()) {
            arr.add(MAPPER.createObjectNode()
                    .put("itemId", item.itemKey())
                    .put("creditAccountId", item.creditAccountRef())
                    .put("piastres", item.amount()));
        }
        return arr;
    }

    private static List<String> allowedNextActions(InstructionRow inst, boolean recipientView) {
        if (recipientView) {
            return List.of();
        }
        return switch (inst.state()) {
            case DRAFT -> List.of("CANCEL");
            case PENDING_APPROVAL -> switch (inst.kind()) {
                case PAYROLL -> List.of("APPROVE", "REJECT", "EDIT", "CANCEL");
                case TRANSFER -> List.of("APPROVE", "REJECT", "CANCEL");
                case REVERSAL -> List.of("APPROVE", "REJECT", "CANCEL");
                default -> List.of("CANCEL");
            };
            case APPROVED -> inst.kind() == InstructionKind.HOLD ? List.of("CAPTURE", "RELEASE") : List.of();
            case POSTED, PARTIAL -> inst.kind() != InstructionKind.REVERSAL
                    && inst.kind() != InstructionKind.OPENING_CASH ? List.of("REVERSE") : List.of();
            default -> List.of();
        };
    }

    private static UUID deterministicId(String namespace, UUID runId, String key) {
        return UUID.nameUUIDFromBytes((namespace + ":" + runId + ":" + key).getBytes(StandardCharsets.UTF_8));
    }

    // ---- Compact JSON Serialization for CommandStore request_result ----

    private static ObjectNode toCashUnitJson(CashUnitView u) {
        ObjectNode n = MAPPER.createObjectNode()
                .put("id", u.id().toString())
                .put("branchId", u.branchId().toString())
                .put("kind", u.kind().name())
                .put("code", u.code())
                .put("book", u.book().name())
                .put("state", u.state().name())
                .put("balancePiastres", u.balancePiastres())
                .put("version", u.version());
        if (u.custodianActorId() != null) {
            n.put("custodianActorId", u.custodianActorId().toString());
        }
        return n;
    }

    private static CashUnitView fromCashUnitJson(ObjectNode n) {
        return new CashUnitView(
                UUID.fromString(n.get("id").asText()),
                UUID.fromString(n.get("branchId").asText()),
                CashUnitKind.valueOf(n.get("kind").asText()),
                n.get("code").asText(),
                Book.valueOf(n.get("book").asText()),
                n.hasNonNull("custodianActorId") ? UUID.fromString(n.get("custodianActorId").asText()) : null,
                CashUnitState.valueOf(n.get("state").asText()),
                n.get("balancePiastres").asLong(),
                n.get("version").asLong());
    }

    private static ObjectNode toCashOpJson(CashOperationResult r) {
        ObjectNode n = MAPPER.createObjectNode()
                .put("instructionId", r.instructionId().toString())
                .put("revision", r.revision())
                .put("state", r.state().name())
                .put("cashUnitId", r.cashUnitId().toString())
                .put("cashUnitBalancePiastres", r.cashUnitBalancePiastres())
                .put("posted", r.posted());
        if (r.journalId() != null) {
            n.put("journalId", r.journalId().toString());
        }
        if (r.accountReference() != null) {
            n.put("accountReference", r.accountReference());
        }
        if (r.accountBookedPiastres() != null) {
            n.put("accountBookedPiastres", r.accountBookedPiastres());
        }
        return n;
    }

    private static CashOperationResult fromCashOpJson(ObjectNode n) {
        return new CashOperationResult(
                UUID.fromString(n.get("instructionId").asText()),
                n.get("revision").asInt(),
                InstructionState.valueOf(n.get("state").asText()),
                n.hasNonNull("journalId") ? UUID.fromString(n.get("journalId").asText()) : null,
                UUID.fromString(n.get("cashUnitId").asText()),
                n.get("cashUnitBalancePiastres").asLong(),
                n.hasNonNull("accountReference") ? n.get("accountReference").asText() : null,
                n.hasNonNull("accountBookedPiastres") ? n.get("accountBookedPiastres").asLong() : null,
                n.get("posted").asBoolean());
    }

    private static ObjectNode toCashCountJson(CashCountView c) {
        ObjectNode n = MAPPER.createObjectNode()
                .put("id", c.id().toString())
                .put("cashUnitId", c.cashUnitId().toString())
                .put("businessDate", c.businessDate().toString())
                .put("attempt", c.attempt())
                .put("expectedPiastres", c.expectedPiastres())
                .put("countedPiastres", c.countedPiastres())
                .put("variancePiastres", c.variancePiastres())
                .put("counterPersonId", c.counterPersonId().toString())
                .put("status", c.status())
                .put("version", c.version());
        if (c.reviewerPersonId() != null) {
            n.put("reviewerPersonId", c.reviewerPersonId().toString());
        }
        if (c.discrepancyCaseId() != null) {
            n.put("discrepancyCaseId", c.discrepancyCaseId().toString());
        }
        return n;
    }

    private static CashCountView fromCashCountJson(ObjectNode n) {
        return new CashCountView(
                UUID.fromString(n.get("id").asText()),
                UUID.fromString(n.get("cashUnitId").asText()),
                LocalDate.parse(n.get("businessDate").asText()),
                n.get("attempt").asInt(),
                n.get("expectedPiastres").asLong(),
                n.get("countedPiastres").asLong(),
                n.get("variancePiastres").asLong(),
                UUID.fromString(n.get("counterPersonId").asText()),
                n.hasNonNull("reviewerPersonId") ? UUID.fromString(n.get("reviewerPersonId").asText()) : null,
                n.hasNonNull("discrepancyCaseId") ? UUID.fromString(n.get("discrepancyCaseId").asText()) : null,
                n.get("status").asText(),
                n.get("version").asLong());
    }

    private static ObjectNode toPayrollResponseJson(PayrollResponse r) {
        return MAPPER.createObjectNode()
                .put("instructionId", r.instructionId())
                .put("revision", r.revision())
                .put("state", r.state())
                .put("posted", r.posted());
    }

    private static PayrollResponse fromPayrollResponseJson(ObjectNode n) {
        return new PayrollResponse(
                n.get("instructionId").asText(),
                n.get("revision").asLong(),
                n.get("state").asText(),
                n.get("posted").asBoolean());
    }

    private static ObjectNode toApprovalResponseJson(ApprovalResponse r) {
        ObjectNode n = MAPPER.createObjectNode()
                .put("instructionId", r.instructionId())
                .put("revision", r.revision())
                .put("state", r.state())
                .put("posted", r.posted());
        ArrayNode ids = n.putArray("postingIds");
        for (String id : r.postingIds()) {
            ids.add(id);
        }
        return n;
    }

    private static ApprovalResponse fromApprovalResponseJson(ObjectNode n) {
        List<String> ids = new ArrayList<>();
        n.get("postingIds").forEach(node -> ids.add(node.asText()));
        return new ApprovalResponse(
                n.get("instructionId").asText(),
                n.get("revision").asLong(),
                n.get("state").asText(),
                n.get("posted").asBoolean(),
                List.copyOf(ids));
    }

    private static ObjectNode toTransferJson(TransferResult r) {
        ObjectNode n = MAPPER.createObjectNode()
                .put("instructionId", r.instructionId().toString())
                .put("revision", r.revision())
                .put("state", r.state().name())
                .put("posted", r.posted())
                .put("crossBook", r.crossBook());
        if (r.journalId() != null) {
            n.put("journalId", r.journalId().toString());
        }
        if (r.reciprocalPairId() != null) {
            n.put("reciprocalPairId", r.reciprocalPairId().toString());
        }
        return n;
    }

    private static TransferResult fromTransferJson(ObjectNode n) {
        return new TransferResult(
                UUID.fromString(n.get("instructionId").asText()),
                n.get("revision").asInt(),
                InstructionState.valueOf(n.get("state").asText()),
                n.get("posted").asBoolean(),
                n.hasNonNull("journalId") ? UUID.fromString(n.get("journalId").asText()) : null,
                n.hasNonNull("reciprocalPairId") ? UUID.fromString(n.get("reciprocalPairId").asText()) : null,
                n.get("crossBook").asBoolean());
    }

    private static ObjectNode toReversalJson(ReversalResult r) {
        return MAPPER.createObjectNode()
                .put("instructionId", r.instructionId().toString())
                .put("originalInstructionId", r.originalInstructionId().toString())
                .put("originalJournalId", r.originalJournalId().toString())
                .put("revision", r.revision())
                .put("state", r.state().name())
                .put("posted", r.posted());
    }

    private static ReversalResult fromReversalJson(ObjectNode n) {
        return new ReversalResult(
                UUID.fromString(n.get("instructionId").asText()),
                UUID.fromString(n.get("originalInstructionId").asText()),
                UUID.fromString(n.get("originalJournalId").asText()),
                n.get("revision").asInt(),
                InstructionState.valueOf(n.get("state").asText()),
                n.get("posted").asBoolean());
    }

    private static ObjectNode toHoldOpJson(HoldOperationResult r) {
        return MAPPER.createObjectNode()
                .put("instructionId", r.instructionId().toString())
                .put("holdId", r.holdId().toString())
                .put("accountReference", r.accountReference())
                .put("originalPiastres", r.originalPiastres())
                .put("capturedPiastres", r.capturedPiastres())
                .put("releasedPiastres", r.releasedPiastres())
                .put("remainingPiastres", r.remainingPiastres())
                .put("holdState", r.holdState())
                .put("expiresAt", r.expiresAt().toString());
    }

    private static HoldOperationResult fromHoldOpJson(ObjectNode n) {
        return new HoldOperationResult(
                UUID.fromString(n.get("instructionId").asText()),
                UUID.fromString(n.get("holdId").asText()),
                n.get("accountReference").asText(),
                n.get("originalPiastres").asLong(),
                n.get("capturedPiastres").asLong(),
                n.get("releasedPiastres").asLong(),
                n.get("remainingPiastres").asLong(),
                n.get("holdState").asText(),
                Instant.parse(n.get("expiresAt").asText()));
    }

    private static ObjectNode toHoldCaptureJson(HoldCaptureResult r) {
        ObjectNode n = MAPPER.createObjectNode()
                .put("instructionId", r.instructionId().toString())
                .put("holdId", r.holdId().toString())
                .put("journalId", r.journalId().toString())
                .put("capturedPiastres", r.capturedPiastres())
                .put("remainingPiastres", r.remainingPiastres())
                .put("holdState", r.holdState())
                .put("instructionState", r.instructionState().name());
        if (r.reciprocalPairId() != null) {
            n.put("reciprocalPairId", r.reciprocalPairId().toString());
        }
        if (r.captureId() != null) {
            n.put("captureId", r.captureId());
        }
        return n;
    }

    private static HoldCaptureResult fromHoldCaptureJson(ObjectNode n) {
        return new HoldCaptureResult(
                UUID.fromString(n.get("instructionId").asText()),
                UUID.fromString(n.get("holdId").asText()),
                UUID.fromString(n.get("journalId").asText()),
                n.hasNonNull("reciprocalPairId") ? UUID.fromString(n.get("reciprocalPairId").asText()) : null,
                n.get("capturedPiastres").asLong(),
                n.get("remainingPiastres").asLong(),
                n.get("holdState").asText(),
                InstructionState.valueOf(n.get("instructionState").asText()),
                n.hasNonNull("captureId") ? n.get("captureId").asText() : null);
    }
}
