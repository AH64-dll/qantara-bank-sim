package bank.products.conventional;

import bank.access.AccessService;
import bank.access.ScopedPrincipal;
import bank.accounting.AccountPosition;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
import bank.accounting.PositionService;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.PostingResult;
import bank.accounting.Side;
import bank.products.common.ExposureControlService;
import bank.products.common.ProductErrorCode;
import bank.products.common.ProductException;
import bank.products.common.ProductGovernance;
import bank.products.common.ProductGovernance.AccountInfo;
import bank.products.common.ProductModels.AccrualResult;
import bank.products.common.ProductModels.CollectionResult;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import bank.products.common.ProductModels.RevolvingHoldView;
import bank.products.common.ProductModels.RevolvingStatementView;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Conventional credit products (Book CONV only, rules J05, J07, J09):
 * - CR01 Personal installment loan (1200 -> 2010, 1240 -> 4010, 2010 -> 1240 + 1200)
 * - CR02 SME/corporate term loan with EG04 consolidated exposure & indirect insider controls (1210)
 * - CR03 Overdraft with atomic J07 shortfall draw (1220 -> 2010) & repayment sweep (2010 -> 1220)
 * - CD02 Revolving credit card (1230 -> 2110 -> 1100, statements, principal-only headroom restoration)
 */
public final class ConventionalCreditService {

    private final ProductGovernance gov;
    private final ExposureControlService exposure;

    public ConventionalCreditService(AccessService accessService, ExposureControlService exposure) {
        this.gov = new ProductGovernance(Objects.requireNonNull(accessService, "accessService"));
        this.exposure = Objects.requireNonNull(exposure, "exposure");
    }

    /**
     * Originates a CR01 (personal) or CR02 (SME/corporate) conventional loan:
     * - Enforces EG12 template/branch/review validity.
     * - Enforces EG04 current credit report, related-party/indirect-ownership insider rules,
     *   and serialized consolidated group exposure reservation (when exposureGroupRef != null).
     * - Draws principal via J07 (1200/1210 -> 2010) into borrower's conventional account.
     * - Creates installment schedule in products.installment.
     */
    public ContractView originateLoan(
            Connection conn,
            ProductContext ctx,
            String productCode,
            String contractRef,
            UUID templateId,
            UUID borrowerAccountId,
            UUID obligorPersonId,
            UUID obligorCompanyId,
            UUID exposureGroupRef,
            long principalPiastres,
            BigDecimal annualRate,
            LocalDate startDate,
            int installmentCount,
            boolean statutoryInsiderException,
            String exceptionResolutionDigest) throws SQLException {
        return originateLoan(conn, ctx, productCode, contractRef, templateId, borrowerAccountId,
                obligorPersonId, obligorCompanyId, exposureGroupRef, principalPiastres, annualRate,
                startDate, installmentCount, statutoryInsiderException, null, null, exceptionResolutionDigest);
    }

    public ContractView originateLoan(
            Connection conn,
            ProductContext ctx,
            String productCode,
            String contractRef,
            UUID templateId,
            UUID borrowerAccountId,
            UUID obligorPersonId,
            UUID obligorCompanyId,
            UUID exposureGroupRef,
            long principalPiastres,
            BigDecimal annualRate,
            LocalDate startDate,
            int installmentCount,
            boolean statutoryInsiderException,
            UUID exceptionCaseId,
            UUID exceptionApproverActorId,
            String exceptionResolutionDigest) throws SQLException {
        if (!"CR01".equals(productCode) && !"CR02".equals(productCode)) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "productCode",
                    "Expected CR01 or CR02");
        }
        if (contractRef == null || contractRef.isBlank() || principalPiastres <= 0
                || annualRate == null || annualRate.signum() < 0 || startDate == null || installmentCount <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "principal",
                    "contractRef, positive principal, nonnegative rate, startDate and positive installmentCount required");
        }
        if ((obligorPersonId == null) == (obligorCompanyId == null)) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "obligor",
                    "Exactly one obligor is required");
        }

        ScopedPrincipal originator = gov.requireHumanActor(conn, ctx);
        AccountInfo acct = gov.requireActiveAccount(conn, ctx.runId(), borrowerAccountId, Book.CONV, ctx.correlationId());
        gov.requireAccountOwner(conn, ctx.runId(), acct.id(), obligorPersonId, obligorCompanyId, ctx.asOf(), ctx.correlationId());
        gov.requireEligibleTemplateForOrigination(conn, ctx, templateId, productCode, Book.CONV, acct.branchId(), startDate, principalPiastres);
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_APPROVE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "ACCOUNT", acct.id(), acct.branchId(), Book.CONV, principalPiastres);

        String termsDigest = ProductGovernance.sha256Hex(productCode + "|" + contractRef + "|" + principalPiastres
                + "|" + annualRate.stripTrailingZeros() + "|" + startDate + "|" + installmentCount);
        Optional<ContractView> existing = ProductGovernance.findContractByRef(conn, ctx.runId(), contractRef);
        if (existing.isPresent()) {
            ProductGovernance.verifyReplayContractMatches(
                    existing.get(), productCode, Book.CONV, templateId, acct.id(), obligorPersonId, obligorCompanyId,
                    termsDigest, ctx.correlationId());
            return existing.get();
        }

        // EG04 checks: current simulated credit report + insider/indirect-ownership prohibition.
        exposure.requireCurrentCreditReport(conn, ctx.runId(), obligorPersonId, obligorCompanyId, startDate, ctx.correlationId());
        Optional<UUID> exceptionApproverPerson = exposure.checkRelatedPartyAndInsiderRestriction(
                conn, ctx, obligorPersonId, obligorCompanyId, startDate, originator.personId(),
                statutoryInsiderException, exceptionCaseId, exceptionApproverActorId, exceptionResolutionDigest);
        boolean insiderExceptionUsed = exceptionApproverPerson.isPresent();

        UUID contractId = UUID.nameUUIDFromBytes((productCode + ":" + ctx.runId() + ":" + contractRef).getBytes(StandardCharsets.UTF_8));
        LocalDate endDate = startDate.plusMonths(installmentCount);

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract (
                    run, id, contract_ref, template, account, book, branch, product_code,
                    obligor_person, obligor_company, principal, limit_amount, rate, basis,
                    starts, ends, state, terms_digest, is_insider_exception, exception_resolution_digest,
                    exception_case_id, exception_approver, created_by, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'CONV', ?, ?, ?, ?, ?, ?, ?, 'ACTUAL_365', ?, ?, 'ACTIVE', ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            ps.setString(3, contractRef);
            ps.setObject(4, templateId);
            ps.setObject(5, acct.id());
            ps.setObject(6, acct.branchId());
            ps.setString(7, productCode);
            ps.setObject(8, obligorPersonId);
            ps.setObject(9, obligorCompanyId);
            ps.setLong(10, principalPiastres);
            ps.setLong(11, principalPiastres);
            ps.setBigDecimal(12, annualRate);
            ps.setDate(13, Date.valueOf(startDate));
            ps.setDate(14, Date.valueOf(endDate));
            ps.setString(15, termsDigest);
            ps.setBoolean(16, insiderExceptionUsed);
            ps.setString(17, insiderExceptionUsed ? exceptionResolutionDigest : null);
            ps.setObject(18, insiderExceptionUsed ? exceptionCaseId : null);
            ps.setObject(19, insiderExceptionUsed ? exceptionApproverPerson.get() : null);
            ps.setObject(20, ctx.actorId());
            ps.setObject(21, ctx.actorId());
            ps.setObject(22, ctx.correlationId());
            ps.executeUpdate();
        }

        if (exposureGroupRef != null) {
            exposure.reserveGroupExposure(conn, ctx, exposureGroupRef, contractId, principalPiastres,
                    endDate.atStartOfDay(ProductGovernance.CAIRO_ZONE).toInstant());
        }

        // Generate principal installment schedule (exact remainder assigned to last installment).
        long basePrin = principalPiastres / installmentCount;
        long rem = principalPiastres % installmentCount;
        for (int i = 1; i <= installmentCount; i++) {
            long instPrin = basePrin + (i == installmentCount ? rem : 0L);
            insertInstallment(conn, ctx, contractId, i, startDate.plusMonths(i), instPrin, 0L);
        }

        // Drawdown via J07: D 1200 (CR01) or 1210 (CR02) -> C 2010 (borrower deposit).
        String principalGl = "CR01".equals(productCode) ? "1200" : "1210";
        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJournal(conn, ctx, period, "j07:draw:" + contractId, "J07",
                productCode + ":DRAW:" + contractRef,
                List.of(
                        PostingLine.forGl(principalGl, Book.CONV, acct.branchId(), Side.D, principalPiastres, LineDetailRef.contract(contractId)),
                        PostingLine.forAccount("2010", Book.CONV, acct.branchId(), acct.id(), Side.C, principalPiastres)
                ));
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_APPROVE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, principalPiastres);
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    /**
     * Accrues simple actual/365 interest on a conventional loan (J07: 1240 -> 4010).
     * Fixture (INSTITUTION.md): 10,000 EGP @ 10% for 73 days = 200 EGP (20,000 piastres).
     * Idempotent per (contract, accrualDate): repeating close leaves accrued interest unchanged.
     */
    public AccrualResult accrueLoanInterest(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            LocalDate accrualDate,
            int daysElapsed) throws SQLException {
        Objects.requireNonNull(accrualDate, "accrualDate");
        if (daysElapsed <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "daysElapsed",
                    "daysElapsed must be positive");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        if ((!"CR01".equals(c.productCode()) && !"CR02".equals(c.productCode())) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Contract is not a conventional CR01/CR02 loan");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, null);
        if (accrualDate.isBefore(c.starts())) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "accrualDate",
                    "Loan accrual date " + accrualDate + " precedes start date " + c.starts());
        }

        // Check persisted accrual log BEFORE recomputing from live remaining principal so
        // post-repayment idempotent replay on an earlier accrual date returns cleanly.
        Optional<AccrualResult> replay = findAccrualLog(conn, ctx.runId(), contractId, accrualDate, "LOAN_INTEREST");
        if (replay.isPresent()) {
            return replay.get();
        }
        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Loan contract is not ACTIVE");
        }

        long remainingPrin = remainingInstallmentPrincipal(conn, ctx.runId(), contractId);
        long interestPiastres = ConventionalDepositService.computeSimpleInterestActual365(remainingPrin, c.rate(), daysElapsed);
        if (interestPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "interest",
                    "Computed loan interest is zero");
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJournal(conn, ctx, period, "j07:accrue:" + contractId + ":" + accrualDate, "J07",
                c.productCode() + ":ACCRUE:" + c.contractRef(),
                List.of(
                        PostingLine.forGl("1240", Book.CONV, c.branchId(), Side.D, interestPiastres, LineDetailRef.contract(contractId)),
                        PostingLine.forGl("4010", Book.CONV, c.branchId(), Side.C, interestPiastres, LineDetailRef.contract(contractId))
                ));
        recordAccrualLog(conn, ctx, contractId, accrualDate, "LOAN_INTEREST", interestPiastres, posted.journalId());
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET accrued_income = accrued_income + ?, version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, interestPiastres);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, contractId);
            ps.executeUpdate();
        }
        return new AccrualResult(contractId, accrualDate, "LOAN_INTEREST", interestPiastres, posted.journalId(), false);
    }

    /**
     * Collects a conventional loan payment allocated strictly to unpaid accrued interest (1240) first,
     * then principal (1200/1210), recording immutable products.allocation entries.
     * Example (PRODUCTS.md CR01): 700 EGP payment on 10,000 principal + 200 accrued interest ->
     * allocates 200 interest + 500 principal -> leaves 9,500 principal and 0 unpaid interest!
     * Idempotent on (contractId, paymentRef).
     */
    public CollectionResult collectLoanPayment(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            String paymentRef,
            long paymentPiastres) throws SQLException {
        if (paymentRef == null || paymentRef.isBlank() || paymentPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "paymentRef",
                    "paymentRef and positive paymentPiastres are required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        if ((!"CR01".equals(c.productCode()) && !"CR02".equals(c.productCode())) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Contract is not a conventional CR01/CR02 loan");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, paymentPiastres);

        String effect = "j07:collect:" + contractId + ":" + paymentRef;
        UUID expectedJournalId = LedgerService.deterministicJournalId(ctx.runId(), effect);
        Optional<CollectionResult> replay = checkCollectionReplay(conn, ctx.runId(), c, expectedJournalId);
        if (replay.isPresent()) {
            if (replay.get().totalCollectedPiastres() != paymentPiastres) {
                throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "paymentPiastres",
                        "Payment reference already posted with amount " + replay.get().totalCollectedPiastres());
            }
            return replay.get();
        }

        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Contract is not ACTIVE");
        }
        long remainingPrin = remainingInstallmentPrincipal(conn, ctx.runId(), contractId);
        long accrued = c.accruedIncomePiastres();
        long maxPayable = remainingPrin + accrued;
        if (paymentPiastres > maxPayable) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "paymentPiastres",
                    "Payment " + paymentPiastres + " exceeds total outstanding " + maxPayable);
        }

        long toInterest = Math.min(paymentPiastres, accrued);
        long toPrincipal = paymentPiastres - toInterest;
        String principalGl = "CR01".equals(c.productCode()) ? "1200" : "1210";

        List<PostingLine> lines = new ArrayList<>();
        lines.add(PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.D, paymentPiastres));
        if (toInterest > 0) {
            lines.add(PostingLine.forGl("1240", Book.CONV, c.branchId(), Side.C, toInterest, LineDetailRef.contract(contractId)));
        }
        if (toPrincipal > 0) {
            lines.add(PostingLine.forGl(principalGl, Book.CONV, c.branchId(), Side.C, toPrincipal, LineDetailRef.contract(contractId)));
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJournal(conn, ctx, period, effect, "J07",
                c.productCode() + ":COLLECT:" + c.contractRef() + ":" + paymentRef, lines);
        gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, paymentPiastres);

        // Allocate principal and interest across installments in order and write products.allocation rows.
        allocateAcrossInstallments(conn, ctx, contractId, posted.journalId(), toPrincipal, toInterest);

        long newRemainingPrin = remainingPrin - toPrincipal;
        long newAccrued = accrued - toInterest;
        String newState = (newRemainingPrin == 0 && newAccrued == 0) ? "PAID_OFF" : "ACTIVE";
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET accrued_income = ?, state = ?, version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, newAccrued);
            ps.setString(2, newState);
            ps.setObject(3, ctx.actorId());
            ps.setObject(4, ctx.correlationId());
            ps.setObject(5, ctx.runId());
            ps.setObject(6, contractId);
            ps.executeUpdate();
        }
        if ("PAID_OFF".equals(newState)) {
            exposure.releaseAllGroupExposuresForContract(conn, ctx, contractId);
        }
        return new CollectionResult(contractId, paymentPiastres, toInterest, toPrincipal,
                newRemainingPrin, newAccrued, posted.journalId(), false);
    }

    /**
     * Opens a CR03 conventional overdraft facility linked to accounts.position (overdraft_limit, facility).
     * Enforces EG12 template/branch/review validity and EG04 credit report/insider/group exposure.
     */
    public ContractView openOverdraftFacility(
            Connection conn,
            ProductContext ctx,
            String contractRef,
            UUID templateId,
            UUID accountId,
            UUID obligorPersonId,
            UUID obligorCompanyId,
            UUID exposureGroupRef,
            long overdraftLimitPiastres,
            BigDecimal annualRate,
            LocalDate startDate,
            LocalDate endDate) throws SQLException {
        if (contractRef == null || contractRef.isBlank() || overdraftLimitPiastres <= 0
                || annualRate == null || annualRate.signum() < 0 || startDate == null || endDate == null) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "overdraftLimit",
                    "contractRef, positive overdraftLimit, nonnegative rate, startDate and endDate required");
        }
        ScopedPrincipal originator = gov.requireHumanActor(conn, ctx);
        AccountInfo acct = gov.requireActiveAccount(conn, ctx.runId(), accountId, Book.CONV, ctx.correlationId());
        if (!"AC01".equals(acct.templateCode()) && !"AC02".equals(acct.templateCode())) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "accountId",
                    "CR03 overdraft requires an AC01/AC02 current account");
        }
        gov.requireAccountOwner(conn, ctx.runId(), acct.id(), obligorPersonId, obligorCompanyId, ctx.asOf(), ctx.correlationId());
        gov.requireEligibleTemplateForOrigination(conn, ctx, templateId, "CR03", Book.CONV, acct.branchId(), startDate, overdraftLimitPiastres);
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_APPROVE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "ACCOUNT", acct.id(), acct.branchId(), Book.CONV, overdraftLimitPiastres);

        String termsDigest = ProductGovernance.sha256Hex("CR03|" + contractRef + "|" + overdraftLimitPiastres + "|" + startDate + "|" + endDate);
        Optional<ContractView> existing = ProductGovernance.findContractByRef(conn, ctx.runId(), contractRef);
        if (existing.isPresent()) {
            ProductGovernance.verifyReplayContractMatches(
                    existing.get(), "CR03", Book.CONV, templateId, acct.id(), obligorPersonId, obligorCompanyId,
                    termsDigest, ctx.correlationId());
            return existing.get();
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1 FROM products.contract
                WHERE run = ? AND account = ? AND product_code = 'CR03' AND state = 'ACTIVE'
                FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, acct.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "accountId",
                            "Account already has an active CR03 overdraft facility");
                }
            }
        }

        exposure.requireCurrentCreditReport(conn, ctx.runId(), obligorPersonId, obligorCompanyId, startDate, ctx.correlationId());
        exposure.checkRelatedPartyAndInsiderRestriction(conn, ctx, obligorPersonId, obligorCompanyId,
                startDate, originator.personId(), false, null, null, null);

        UUID contractId = UUID.nameUUIDFromBytes(("cr03:" + ctx.runId() + ":" + contractRef).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract (
                    run, id, contract_ref, template, account, book, branch, product_code,
                    obligor_person, obligor_company, principal, limit_amount, rate, basis,
                    starts, ends, state, terms_digest, created_by, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'CONV', ?, 'CR03', ?, ?, 0, ?, ?, 'ACTUAL_365', ?, ?, 'ACTIVE', ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            ps.setString(3, contractRef);
            ps.setObject(4, templateId);
            ps.setObject(5, acct.id());
            ps.setObject(6, acct.branchId());
            ps.setObject(7, obligorPersonId);
            ps.setObject(8, obligorCompanyId);
            ps.setLong(9, overdraftLimitPiastres);
            ps.setBigDecimal(10, annualRate);
            ps.setDate(11, Date.valueOf(startDate));
            ps.setDate(12, Date.valueOf(endDate));
            ps.setString(13, termsDigest);
            ps.setObject(14, ctx.actorId());
            ps.setObject(15, ctx.actorId());
            ps.setObject(16, ctx.correlationId());
            ps.executeUpdate();
        }

        if (exposureGroupRef != null) {
            exposure.reserveGroupExposure(conn, ctx, exposureGroupRef, contractId, overdraftLimitPiastres,
                    endDate.atStartOfDay(ProductGovernance.CAIRO_ZONE).toInstant());
        }

        try {
            PositionService.updateOverdraftFacility(conn, ctx.runId(), acct.id(), overdraftLimitPiastres,
                    contractId, ctx.actorId(), ctx.correlationId());
        } catch (AccountingException ex) {
            throw ProductGovernance.mapAccounting(ex, ctx.correlationId());
        }
        gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_APPROVE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, overdraftLimitPiastres);
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    /**
     * Executes an outgoing customer transfer backed by CR03 overdraft using LedgerService.postWithOverdraftDraw.
     * Per CHART.md: J07 atomically supplies ONLY the overdraft shortfall (1220 -> 2010) and payment consumes it
     * in the same transaction. Rejects any spend beyond remaining unused headroom (OVERDRAFT_EXCEEDED).
     */
    public PostingResult spendUsingOverdraft(
            Connection conn,
            ProductContext ctx,
            UUID overdraftContractId,
            UUID recipientAccountId,
            String spendRef,
            long amountPiastres) throws SQLException {
        if (spendRef == null || spendRef.isBlank() || amountPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                    "spendRef and positive amount are required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), overdraftContractId, ctx.correlationId(), true);
        if (!"CR03".equals(c.productCode()) || c.book() != Book.CONV || !"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "contractId",
                    "Active conventional CR03 overdraft contract required");
        }
        AccountInfo tgt = gov.requireActiveAccount(conn, ctx.runId(), recipientAccountId, Book.CONV, ctx.correlationId());
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, amountPiastres);

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingRequest baseReq = new PostingRequest(
                ctx.runId(), "cr03:spend:" + overdraftContractId + ":" + spendRef,
                JournalKind.ORDINARY, "J07", period.id(), null, null,
                period.businessDate(), ctx.asOf(), "CR03:SPEND:" + spendRef, "EGP",
                ctx.actorId(), ctx.correlationId(),
                List.of(
                        PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.D, amountPiastres),
                        PostingLine.forAccount("2010", Book.CONV, tgt.branchId(), tgt.id(), Side.C, amountPiastres)
                ));
        PostingResult posted;
        try {
            posted = LedgerService.postWithOverdraftDraw(conn, baseReq, c.accountId(), c.branchId());
        } catch (AccountingException ex) {
            throw ProductGovernance.mapAccounting(ex, ctx.correlationId());
        }
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, amountPiastres);
        }
        return posted;
    }

    /**
     * Sweeps customer current balance into CR03 overdraft utilized principal (2010 -> 1220),
     * restoring ONLY the principal actually repaid (never counting borrowed proceeds twice).
     */
    public PostingResult sweepOverdraftRepayment(
            Connection conn,
            ProductContext ctx,
            UUID overdraftContractId,
            String sweepRef,
            long maxSweepPiastres) throws SQLException {
        if (sweepRef == null || sweepRef.isBlank() || maxSweepPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "sweepRef",
                    "sweepRef and positive maxSweepPiastres are required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), overdraftContractId, ctx.correlationId(), true);
        if (!"CR03".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Conventional CR03 overdraft contract required");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, maxSweepPiastres);

        String effect = "cr03:sweep:" + overdraftContractId + ":" + sweepRef;
        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        Optional<Long> existingAmt = findJournalLineAmount(conn, ctx.runId(), effect);
        if (existingAmt.isPresent()) {
            long amt = existingAmt.get();
            if (amt > maxSweepPiastres) {
                throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "maxSweepPiastres",
                        "Sweep reference already posted for amount " + amt);
            }
            return postJournal(conn, ctx, period, effect, "J07", "CR03:SWEEP:" + c.contractRef(),
                    List.of(
                            PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.D, amt),
                            PostingLine.forGl("1220", Book.CONV, c.branchId(), Side.C, amt, LineDetailRef.facility(overdraftContractId))
                    ));
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT 1 FROM accounts.position WHERE run = ? AND account = ? FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, c.accountId());
            ps.executeQuery().close();
        }
        AccountPosition pos = PositionService.getPosition(conn, ctx.runId(), c.accountId())
                .orElseThrow(() -> new ProductException(ProductErrorCode.NOT_FOUND, ctx.correlationId(),
                        "accountId", "Account position not found"));
        long sweepAmt = Math.min(Math.min(maxSweepPiastres, pos.booked()), pos.overdraftUtilized());
        if (sweepAmt <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "sweep",
                    "No positive deposit balance or utilized overdraft available to sweep");
        }

        PostingResult posted = postJournal(conn, ctx, period, effect, "J07",
                "CR03:SWEEP:" + c.contractRef(),
                List.of(
                        PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.D, sweepAmt),
                        PostingLine.forGl("1220", Book.CONV, c.branchId(), Side.C, sweepAmt, LineDetailRef.facility(overdraftContractId))
                ));
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, sweepAmt);
        }
        return posted;
    }

    /**
     * Opens a CD02 conventional revolving credit card facility.
     */
    public ContractView openRevolvingCard(
            Connection conn,
            ProductContext ctx,
            String contractRef,
            UUID templateId,
            UUID repaymentAccountId,
            UUID obligorPersonId,
            UUID exposureGroupRef,
            long creditLimitPiastres,
            BigDecimal annualRate,
            LocalDate startDate,
            LocalDate endDate) throws SQLException {
        if (contractRef == null || contractRef.isBlank() || creditLimitPiastres <= 0
                || annualRate == null || annualRate.signum() < 0 || startDate == null || endDate == null) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "creditLimit",
                    "contractRef, positive creditLimit, nonnegative rate, startDate and endDate required");
        }
        ScopedPrincipal originator = gov.requireHumanActor(conn, ctx);
        AccountInfo acct = gov.requireActiveAccount(conn, ctx.runId(), repaymentAccountId, Book.CONV, ctx.correlationId());
        gov.requireAccountOwner(conn, ctx.runId(), acct.id(), obligorPersonId, null, ctx.asOf(), ctx.correlationId());
        gov.requireEligibleTemplateForOrigination(conn, ctx, templateId, "CD02", Book.CONV, acct.branchId(), startDate, creditLimitPiastres);
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_APPROVE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "ACCOUNT", acct.id(), acct.branchId(), Book.CONV, creditLimitPiastres);

        String termsDigest = ProductGovernance.sha256Hex("CD02|" + contractRef + "|" + creditLimitPiastres + "|" + startDate);
        Optional<ContractView> existing = ProductGovernance.findContractByRef(conn, ctx.runId(), contractRef);
        if (existing.isPresent()) {
            ProductGovernance.verifyReplayContractMatches(
                    existing.get(), "CD02", Book.CONV, templateId, acct.id(), obligorPersonId, null,
                    termsDigest, ctx.correlationId());
            return existing.get();
        }

        exposure.requireCurrentCreditReport(conn, ctx.runId(), obligorPersonId, null, startDate, ctx.correlationId());
        exposure.checkRelatedPartyAndInsiderRestriction(conn, ctx, obligorPersonId, null,
                startDate, originator.personId(), false, null, null, null);

        UUID contractId = UUID.nameUUIDFromBytes(("cd02:" + ctx.runId() + ":" + contractRef).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract (
                    run, id, contract_ref, template, account, book, branch, product_code,
                    obligor_person, principal, limit_amount, rate, basis, starts, ends, state,
                    terms_digest, created_by, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'CONV', ?, 'CD02', ?, 0, ?, ?, 'ACTUAL_365', ?, ?, 'ACTIVE', ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            ps.setString(3, contractRef);
            ps.setObject(4, templateId);
            ps.setObject(5, acct.id());
            ps.setObject(6, acct.branchId());
            ps.setObject(7, obligorPersonId);
            ps.setLong(8, creditLimitPiastres);
            ps.setBigDecimal(9, annualRate);
            ps.setDate(10, Date.valueOf(startDate));
            ps.setDate(11, Date.valueOf(endDate));
            ps.setString(12, termsDigest);
            ps.setObject(13, ctx.actorId());
            ps.setObject(14, ctx.actorId());
            ps.setObject(15, ctx.correlationId());
            ps.executeUpdate();
        }
        if (exposureGroupRef != null) {
            exposure.reserveGroupExposure(conn, ctx, exposureGroupRef, contractId, creditLimitPiastres,
                    endDate.atStartOfDay(ProductGovernance.CAIRO_ZONE).toInstant());
        }
        gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_APPROVE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, creditLimitPiastres);
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    /**
     * Authorizes a revolving card hold, reserving CD02 limit headroom until capture, release, or expiry.
     */
    public RevolvingHoldView authorizeRevolvingCard(
            Connection conn,
            ProductContext ctx,
            UUID cardContractId,
            String holdRef,
            long amountPiastres,
            Instant expiresAt) throws SQLException {
        if (holdRef == null || holdRef.isBlank() || amountPiastres <= 0 || expiresAt == null) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                    "holdRef, positive amountPiastres and expiresAt are required");
        }
        if (!expiresAt.isAfter(ctx.asOf())) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "expiresAt",
                    "Hold expiry must follow ctx.asOf()");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), true);
        if (!"CD02".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Conventional CD02 card contract required");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, amountPiastres);

        Optional<RevolvingHoldView> existing = findRevolvingHold(conn, ctx.runId(), cardContractId, holdRef, false);
        if (existing.isPresent()) {
            if (existing.get().amountPiastres() != amountPiastres) {
                throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "holdRef",
                        "Hold reference already exists with different amount");
            }
            return existing.get();
        }
        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "CD02 contract is not ACTIVE");
        }
        long availableHeadroom = c.limitPiastres() - c.principalPiastres() - c.reservedLimitPiastres();
        if (amountPiastres > availableHeadroom) {
            throw new ProductException(ProductErrorCode.CARD_LIMIT_EXCEEDED, ctx.correlationId(), "amount",
                    "Authorization " + amountPiastres + " exceeds revolving card headroom " + availableHeadroom);
        }

        UUID holdId = UUID.nameUUIDFromBytes(("cd02-hold:" + ctx.runId() + ":" + cardContractId + ":" + holdRef)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.revolving_hold (
                    run, id, contract, hold_ref, amount, captured_amount, status, expires_at, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 0, 'ACTIVE', ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, holdId);
            ps.setObject(3, cardContractId);
            ps.setString(4, holdRef);
            ps.setLong(5, amountPiastres);
            ps.setTimestamp(6, Timestamp.from(expiresAt));
            ps.setObject(7, ctx.actorId());
            ps.setObject(8, ctx.correlationId());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET reserved_limit = reserved_limit + ?, version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, amountPiastres);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, cardContractId);
            ps.executeUpdate();
        }
        return new RevolvingHoldView(holdId, cardContractId, holdRef, amountPiastres, 0L, "ACTIVE", expiresAt);
    }

    /**
     * Releases an active CD02 revolving card authorization hold, restoring unused headroom.
     */
    public RevolvingHoldView releaseRevolvingCardHold(
            Connection conn,
            ProductContext ctx,
            UUID cardContractId,
            String holdRef) throws SQLException {
        if (holdRef == null || holdRef.isBlank()) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "holdRef",
                    "holdRef is required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), true);
        if (!"CD02".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Conventional CD02 card contract required");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, null);

        RevolvingHoldView hold = findRevolvingHold(conn, ctx.runId(), cardContractId, holdRef, true)
                .orElseThrow(() -> new ProductException(ProductErrorCode.NOT_FOUND, ctx.correlationId(),
                        "holdRef", "Revolving hold not found"));
        if ("RELEASED".equals(hold.status())) {
            return hold;
        }
        if (!"ACTIVE".equals(hold.status())) {
            throw new ProductException(ProductErrorCode.HOLD_NOT_ACTIVE, ctx.correlationId(), "holdRef",
                    "Hold is in state " + hold.status() + " and cannot be released");
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.revolving_hold
                SET status = 'RELEASED', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, hold.id());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET reserved_limit = reserved_limit - ?, version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, hold.amountPiastres());
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, cardContractId);
            ps.executeUpdate();
        }
        return findRevolvingHold(conn, ctx.runId(), cardContractId, holdRef, false).orElseThrow();
    }

    /**
     * Captures revolving credit card spend against unused limit (or an active authorization hold)
     * via J05 (1230 -> 2110). Partial capture of a hold automatically releases unused hold headroom.
     */
    public ContractView captureRevolvingCard(
            Connection conn,
            ProductContext ctx,
            UUID cardContractId,
            UUID cardInstructionId,
            String captureRef,
            long amountPiastres) throws SQLException {
        return captureRevolvingCard(conn, ctx, cardContractId, cardInstructionId, null, captureRef, amountPiastres);
    }

    public ContractView captureRevolvingCard(
            Connection conn,
            ProductContext ctx,
            UUID cardContractId,
            UUID cardInstructionId,
            String holdRef,
            String captureRef,
            long amountPiastres) throws SQLException {
        if (captureRef == null || captureRef.isBlank() || amountPiastres <= 0 || cardInstructionId == null) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                    "cardInstructionId, captureRef and positive amount required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), true);
        if (!"CD02".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Conventional CD02 card contract required");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, amountPiastres);

        String effect = "cd02:cap:" + cardContractId + ":" + captureRef;
        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        Optional<Long> priorCapture = findJournalLineAmount(conn, ctx.runId(), effect);
        if (priorCapture.isPresent()) {
            // Let LedgerService verify exact canonical payload match and reject conflicting amounts.
            postJournal(conn, ctx, period, effect, "J05", "CD02:CAP:" + c.contractRef() + ":" + captureRef,
                    List.of(
                            PostingLine.forGl("1230", Book.CONV, c.branchId(), Side.D, amountPiastres, LineDetailRef.contract(cardContractId)),
                            PostingLine.forGl("2110", Book.CONV, c.branchId(), Side.C, amountPiastres, LineDetailRef.instruction(cardInstructionId))
                    ));
            return ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), false);
        }

        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "contractId",
                    "Active conventional CD02 revolving card required");
        }

        long releaseHoldAmount = 0L;
        if (holdRef != null && !holdRef.isBlank()) {
            RevolvingHoldView hold = findRevolvingHold(conn, ctx.runId(), cardContractId, holdRef, true)
                    .orElseThrow(() -> new ProductException(ProductErrorCode.HOLD_NOT_ACTIVE, ctx.correlationId(),
                            "holdRef", "Revolving hold not found"));
            if (!"ACTIVE".equals(hold.status())) {
                throw new ProductException(ProductErrorCode.HOLD_NOT_ACTIVE, ctx.correlationId(), "holdRef",
                        "Hold " + holdRef + " is not ACTIVE (status=" + hold.status() + ")");
            }
            if (!ctx.asOf().isBefore(hold.expiresAt())) {
                throw new ProductException(ProductErrorCode.HOLD_NOT_ACTIVE, ctx.correlationId(), "holdRef",
                        "Hold " + holdRef + " expired at " + hold.expiresAt());
            }
            if (amountPiastres > hold.amountPiastres()) {
                throw new ProductException(ProductErrorCode.CARD_LIMIT_EXCEEDED, ctx.correlationId(), "amount",
                        "Capture " + amountPiastres + " exceeds hold amount " + hold.amountPiastres());
            }
            releaseHoldAmount = hold.amountPiastres();
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE products.revolving_hold
                    SET status = 'CAPTURED', captured_amount = ?, version = version + 1, updated_at = now(),
                        actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setLong(1, amountPiastres);
                ps.setObject(2, ctx.actorId());
                ps.setObject(3, ctx.correlationId());
                ps.setObject(4, ctx.runId());
                ps.setObject(5, hold.id());
                ps.executeUpdate();
            }
        } else {
            long remainingHeadroom = c.limitPiastres() - c.principalPiastres() - c.reservedLimitPiastres();
            if (amountPiastres > remainingHeadroom) {
                throw new ProductException(ProductErrorCode.CARD_LIMIT_EXCEEDED, ctx.correlationId(), "amount",
                        "Capture " + amountPiastres + " exceeds revolving card headroom " + remainingHeadroom);
            }
        }

        PostingResult posted = postJournal(conn, ctx, period, effect, "J05",
                "CD02:CAP:" + c.contractRef() + ":" + captureRef,
                List.of(
                        PostingLine.forGl("1230", Book.CONV, c.branchId(), Side.D, amountPiastres, LineDetailRef.contract(cardContractId)),
                        PostingLine.forGl("2110", Book.CONV, c.branchId(), Side.C, amountPiastres, LineDetailRef.instruction(cardInstructionId))
                ));
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, amountPiastres);
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE products.contract
                    SET principal = principal + ?, reserved_limit = reserved_limit - ?,
                        version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setLong(1, amountPiastres);
                ps.setLong(2, releaseHoldAmount);
                ps.setObject(3, ctx.actorId());
                ps.setObject(4, ctx.correlationId());
                ps.setObject(5, ctx.runId());
                ps.setObject(6, cardContractId);
                ps.executeUpdate();
            }
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), false);
    }

    /**
     * Settles a captured CD02 revolving card obligation via J05 (2110 -> 1100).
     */
    public PostingResult settleRevolvingCardCapture(
            Connection conn,
            ProductContext ctx,
            UUID cardContractId,
            UUID cardInstructionId,
            String settleRef,
            long amountPiastres) throws SQLException {
        if (settleRef == null || settleRef.isBlank() || amountPiastres <= 0 || cardInstructionId == null) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                    "cardInstructionId, settleRef and positive amount required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), true);
        if (!"CD02".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Conventional CD02 card contract required");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, amountPiastres);
        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        String evDigest = ProductGovernance.sha256Hex("cd02:settle|" + cardContractId + "|" + settleRef + "|" + amountPiastres);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "CARD_SETTLEMENT",
                cardContractId + ":" + settleRef, 1, evDigest, "CD02_SETTLEMENT", ctx.actorId(), ctx.correlationId());
        PostingResult posted = postJournal(conn, ctx, period, "cd02:settle:" + cardContractId + ":" + settleRef, "J05",
                "CD02:SETTLE:" + c.contractRef() + ":" + settleRef,
                List.of(
                        PostingLine.forGl("2110", Book.CONV, c.branchId(), Side.D, amountPiastres, LineDetailRef.instruction(cardInstructionId)),
                        PostingLine.forGl("1100", Book.CONV, c.branchId(), Side.C, amountPiastres, LineDetailRef.evidence(evId))
                ));
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, amountPiastres);
        }
        return posted;
    }

    /**
     * Applies a settled merchant refund to a CD02 revolving card via J05:
     * credits 1230 up to principal balance, and credits any excess over card debt to customer deposit 2010!
     */
    public ContractView refundRevolvingCard(
            Connection conn,
            ProductContext ctx,
            UUID cardContractId,
            String refundRef,
            long amountPiastres) throws SQLException {
        if (refundRef == null || refundRef.isBlank() || amountPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                    "refundRef and positive amountPiastres required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), true);
        if (!"CD02".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Conventional CD02 card contract required");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, amountPiastres);

        String effect = "cd02:refund:" + cardContractId + ":" + refundRef;
        Optional<Long> prior = findJournalLineAmount(conn, ctx.runId(), effect);
        if (prior.isPresent()) {
            if (prior.get() != amountPiastres) {
                throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "refundRef",
                        "Refund reference already posted with different amount " + prior.get());
            }
            return c;
        }

        // CHART.md J05: Cap cumulative merchant refunds by net captured amount on the card contract.
        long totalCaptured = sumCardCapturedAmount(conn, ctx.runId(), cardContractId);
        long priorRefunds = sumCardRefundedAmount(conn, ctx.runId(), cardContractId);
        long remainingRefundCap = totalCaptured - priorRefunds;
        if (amountPiastres > remainingRefundCap) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amountPiastres",
                    "Refund " + amountPiastres + " exceeds remaining net captured cap " + Math.max(0L, remainingRefundCap));
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        long toCardPrincipal = Math.min(amountPiastres, c.principalPiastres());
        long excessToDeposit = amountPiastres - toCardPrincipal;

        String evDigest = ProductGovernance.sha256Hex("cd02:refund|" + cardContractId + "|" + refundRef + "|" + amountPiastres);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "MERCHANT_REFUND_SETTLEMENT",
                cardContractId + ":" + refundRef, 1, evDigest, "CD02_REFUND", ctx.actorId(), ctx.correlationId());

        List<PostingLine> lines = new ArrayList<>();
        lines.add(PostingLine.forGl("1100", Book.CONV, c.branchId(), Side.D, amountPiastres, LineDetailRef.evidence(evId)));
        if (toCardPrincipal > 0) {
            lines.add(PostingLine.forGl("1230", Book.CONV, c.branchId(), Side.C, toCardPrincipal, LineDetailRef.contract(cardContractId)));
        }
        if (excessToDeposit > 0) {
            gov.requireActiveAccount(conn, ctx.runId(), c.accountId(), Book.CONV, ctx.correlationId());
            lines.add(PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.C, excessToDeposit));
        }

        PostingResult posted = postJournal(conn, ctx, period, effect, "J05",
                "CD02:REFUND:" + c.contractRef() + ":" + refundRef, lines);
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, amountPiastres);
            if (toCardPrincipal > 0) {
                try (PreparedStatement ps = conn.prepareStatement("""
                        UPDATE products.contract
                        SET principal = principal - ?, version = version + 1, updated_at = now(),
                            actor = ?, correlation = ?
                        WHERE run = ? AND id = ?
                        """)) {
                    ps.setLong(1, toCardPrincipal);
                    ps.setObject(2, ctx.actorId());
                    ps.setObject(3, ctx.correlationId());
                    ps.setObject(4, ctx.runId());
                    ps.setObject(5, cardContractId);
                    ps.executeUpdate();
                }
            }
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), false);
    }

    /**
     * Accrues simple actual/365 revolving credit card interest via J07 (1240 -> 4010).
     */
    public AccrualResult accrueRevolvingCardInterest(
            Connection conn,
            ProductContext ctx,
            UUID cardContractId,
            LocalDate accrualDate,
            int daysElapsed) throws SQLException {
        Objects.requireNonNull(accrualDate, "accrualDate");
        if (daysElapsed <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "daysElapsed",
                    "daysElapsed must be positive");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), true);
        if (!"CD02".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Conventional CD02 card contract required");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, null);
        if (accrualDate.isBefore(c.starts())) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "accrualDate",
                    "Card accrual date " + accrualDate + " precedes start date " + c.starts());
        }

        Optional<AccrualResult> replay = findAccrualLog(conn, ctx.runId(), cardContractId, accrualDate, "CARD_INTEREST");
        if (replay.isPresent()) {
            return replay.get();
        }
        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "CD02 card contract is not ACTIVE");
        }
        long interestPiastres = ConventionalDepositService.computeSimpleInterestActual365(
                c.principalPiastres(), c.rate(), daysElapsed);
        if (interestPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "interest",
                    "Computed card interest rounds to zero piastres");
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJournal(conn, ctx, period, "cd02:accrue:" + cardContractId + ":" + accrualDate, "J07",
                "CD02:ACCRUE:" + c.contractRef(),
                List.of(
                        PostingLine.forGl("1240", Book.CONV, c.branchId(), Side.D, interestPiastres, LineDetailRef.contract(cardContractId)),
                        PostingLine.forGl("4010", Book.CONV, c.branchId(), Side.C, interestPiastres, LineDetailRef.contract(cardContractId))
                ));
        recordAccrualLog(conn, ctx, cardContractId, accrualDate, "CARD_INTEREST", interestPiastres, posted.journalId());
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET accrued_income = accrued_income + ?, version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, interestPiastres);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, cardContractId);
            ps.executeUpdate();
        }
        return new AccrualResult(cardContractId, accrualDate, "CARD_INTEREST", interestPiastres, posted.journalId(), false);
    }

    /**
     * Issues an immutable CD02 revolving card billing statement. Replays return the stored statement row.
     */
    public RevolvingStatementView issueRevolvingStatement(
            Connection conn,
            ProductContext ctx,
            UUID cardContractId,
            LocalDate statementDate,
            LocalDate dueDate,
            long minimumDuePiastres) throws SQLException {
        Objects.requireNonNull(statementDate, "statementDate");
        Objects.requireNonNull(dueDate, "dueDate");
        if (minimumDuePiastres < 0 || dueDate.isBefore(statementDate)) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "minimumDuePiastres",
                    "Nonnegative minimumDuePiastres and dueDate >= statementDate required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), true);
        if (!"CD02".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Conventional CD02 card contract required");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, null);

        Optional<RevolvingStatementView> existing = findRevolvingStatement(conn, ctx.runId(), cardContractId, statementDate);
        if (existing.isPresent()) {
            return existing.get();
        }

        long openingPrin = 0L;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT closing_principal FROM products.revolving_statement
                WHERE run = ? AND contract = ? AND statement_date < ?
                ORDER BY statement_date DESC
                LIMIT 1
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, cardContractId);
            ps.setDate(3, Date.valueOf(statementDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    openingPrin = rs.getLong(1);
                }
            }
        }

        long closingPrin = c.principalPiastres();
        long capturesTotal = Math.max(0L, closingPrin - openingPrin);
        long minDue = Math.min(minimumDuePiastres, closingPrin + c.accruedIncomePiastres());
        UUID stmtId = UUID.nameUUIDFromBytes(("cd02-stmt:" + ctx.runId() + ":" + cardContractId + ":" + statementDate)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.revolving_statement (
                    run, id, contract, statement_date, due_date, opening_principal, captures_total,
                    payments_total, closing_principal, minimum_due, status, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, 'ISSUED', ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, stmtId);
            ps.setObject(3, cardContractId);
            ps.setDate(4, Date.valueOf(statementDate));
            ps.setDate(5, Date.valueOf(dueDate));
            ps.setLong(6, openingPrin);
            ps.setLong(7, capturesTotal);
            ps.setLong(8, closingPrin);
            ps.setLong(9, minDue);
            ps.setObject(10, ctx.actorId());
            ps.setObject(11, ctx.correlationId());
            ps.executeUpdate();
        }
        return findRevolvingStatement(conn, ctx.runId(), cardContractId, statementDate).orElseThrow();
    }

    /**
     * Collects CD02 revolving card payment allocating to accrued interest (1240) first,
     * then principal (1230), reopening credit headroom ONLY for eligible principal paid (PRODUCTS.md CD02).
     */
    public ContractView collectRevolvingCardPayment(
            Connection conn,
            ProductContext ctx,
            UUID cardContractId,
            String paymentRef,
            long paymentPiastres) throws SQLException {
        if (paymentRef == null || paymentRef.isBlank() || paymentPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "paymentRef",
                    "paymentRef and positive paymentPiastres required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), true);
        if (!"CD02".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Conventional CD02 card contract required");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, paymentPiastres);

        String effect = "cd02:pay:" + cardContractId + ":" + paymentRef;
        Optional<Long> prior = findJournalLineAmount(conn, ctx.runId(), effect);
        if (prior.isPresent()) {
            if (prior.get() != paymentPiastres) {
                throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "paymentRef",
                        "Card payment reference already posted with amount " + prior.get());
            }
            return c;
        }

        long maxPayable = c.principalPiastres() + c.accruedIncomePiastres();
        if (paymentPiastres > maxPayable) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "paymentPiastres",
                    "Payment exceeds revolving card balance (principal + accrued interest) " + maxPayable);
        }

        long toInterest = Math.min(paymentPiastres, c.accruedIncomePiastres());
        long toPrincipal = paymentPiastres - toInterest;

        List<PostingLine> lines = new ArrayList<>();
        lines.add(PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.D, paymentPiastres));
        if (toInterest > 0) {
            lines.add(PostingLine.forGl("1240", Book.CONV, c.branchId(), Side.C, toInterest, LineDetailRef.contract(cardContractId)));
        }
        if (toPrincipal > 0) {
            lines.add(PostingLine.forGl("1230", Book.CONV, c.branchId(), Side.C, toPrincipal, LineDetailRef.contract(cardContractId)));
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJournal(conn, ctx, period, effect, "J07",
                "CD02:PAY:" + c.contractRef() + ":" + paymentRef, lines);
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, paymentPiastres);
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE products.contract
                    SET principal = principal - ?, accrued_income = accrued_income - ?,
                        version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setLong(1, toPrincipal);
                ps.setLong(2, toInterest);
                ps.setObject(3, ctx.actorId());
                ps.setObject(4, ctx.correlationId());
                ps.setObject(5, ctx.runId());
                ps.setObject(6, cardContractId);
                ps.executeUpdate();
            }
            // Update oldest open revolving statements toward minimum due.
            long remPay = paymentPiastres;
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT id, minimum_due, payments_total
                    FROM products.revolving_statement
                    WHERE run = ? AND contract = ? AND status IN ('ISSUED', 'OVERDUE')
                    ORDER BY statement_date ASC
                    FOR UPDATE
                    """)) {
                ps.setObject(1, ctx.runId());
                ps.setObject(2, cardContractId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next() && remPay > 0) {
                        UUID stmtId = rs.getObject("id", UUID.class);
                        long minDue = rs.getLong("minimum_due");
                        long paidSoFar = rs.getLong("payments_total");
                        long newPaid = paidSoFar + remPay;
                        String newStatus = newPaid >= minDue ? "PAID" : "ISSUED";
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE products.revolving_statement
                                SET payments_total = ?, status = ?, version = version + 1, updated_at = now(),
                                    actor = ?, correlation = ?
                                WHERE run = ? AND id = ?
                                """)) {
                            upd.setLong(1, newPaid);
                            upd.setString(2, newStatus);
                            upd.setObject(3, ctx.actorId());
                            upd.setObject(4, ctx.correlationId());
                            upd.setObject(5, ctx.runId());
                            upd.setObject(6, stmtId);
                            upd.executeUpdate();
                        }
                        remPay = 0;
                    }
                }
            }
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), false);
    }

    private long sumCardCapturedAmount(Connection conn, UUID runId, UUID cardContractId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(l.amount), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.line_detail d ON d.run = l.run AND d.journal = l.journal AND d.seq = l.seq
                WHERE l.run = ? AND l.book = 'CONV' AND g.code = '1230' AND l.side = 'D' AND d.contract = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, cardContractId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private long sumCardRefundedAmount(Connection conn, UUID runId, UUID cardContractId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(l.amount), 0)
                FROM ledger.journal j
                JOIN ledger.line l ON l.run = j.run AND l.journal = j.id
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE j.run = ? AND j.effect LIKE ? AND l.book = 'CONV' AND g.code = '1100' AND l.side = 'D'
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, "cd02:refund:" + cardContractId + ":%");
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private Optional<Long> findJournalLineAmount(Connection conn, UUID runId, String effect) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT l.amount
                FROM ledger.journal j
                JOIN ledger.line l ON l.run = j.run AND l.journal = j.id AND l.seq = 1
                WHERE j.run = ? AND j.effect = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, effect);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getLong(1)) : Optional.empty();
            }
        }
    }

    private Optional<RevolvingHoldView> findRevolvingHold(
            Connection conn, UUID runId, UUID contractId, String holdRef, boolean lock) throws SQLException {
        String sql = """
                SELECT id, contract, hold_ref, amount, captured_amount, status, expires_at
                FROM products.revolving_hold
                WHERE run = ? AND contract = ? AND hold_ref = ?
                """ + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, contractId);
            ps.setString(3, holdRef);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new RevolvingHoldView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("contract", UUID.class),
                        rs.getString("hold_ref"),
                        rs.getLong("amount"),
                        rs.getLong("captured_amount"),
                        rs.getString("status"),
                        rs.getTimestamp("expires_at").toInstant()));
            }
        }
    }

    private Optional<RevolvingStatementView> findRevolvingStatement(
            Connection conn, UUID runId, UUID contractId, LocalDate statementDate) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, contract, statement_date, due_date, opening_principal, captures_total,
                       payments_total, closing_principal, minimum_due, status
                FROM products.revolving_statement
                WHERE run = ? AND contract = ? AND statement_date = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, contractId);
            ps.setDate(3, Date.valueOf(statementDate));
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new RevolvingStatementView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("contract", UUID.class),
                        rs.getDate("statement_date").toLocalDate(),
                        rs.getDate("due_date").toLocalDate(),
                        rs.getLong("opening_principal"),
                        rs.getLong("captures_total"),
                        rs.getLong("payments_total"),
                        rs.getLong("closing_principal"),
                        rs.getLong("minimum_due"),
                        rs.getString("status")));
            }
        }
    }

    private void insertInstallment(
            Connection conn, ProductContext ctx, UUID contractId, int seq, LocalDate due, long prin, long income)
            throws SQLException {
        UUID instId = UUID.nameUUIDFromBytes(("inst:" + ctx.runId() + ":" + contractId + ":" + seq).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.installment
                    (run, id, contract, seq, due, principal, income, status, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'SCHEDULED', ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, instId);
            ps.setObject(3, contractId);
            ps.setInt(4, seq);
            ps.setDate(5, Date.valueOf(due));
            ps.setLong(6, prin);
            ps.setLong(7, income);
            ps.setObject(8, ctx.actorId());
            ps.setObject(9, ctx.correlationId());
            ps.executeUpdate();
        }
    }

    private int nextInstallmentSeq(Connection conn, UUID runId, UUID contractId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(MAX(seq), 0) + 1 FROM products.installment WHERE run = ? AND contract = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private long remainingInstallmentPrincipal(Connection conn, UUID runId, UUID contractId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(principal - paid_principal), 0)
                FROM products.installment WHERE run = ? AND contract = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private void allocateAcrossInstallments(
            Connection conn, ProductContext ctx, UUID contractId, UUID journalId, long toPrincipal, long toInterest)
            throws SQLException {
        long remPrin = toPrincipal;
        long remInt = toInterest;
        UUID firstInstId = null;

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, principal, paid_principal, income, paid_income
                FROM products.installment
                WHERE run = ? AND contract = ? AND status IN ('SCHEDULED', 'PARTIAL', 'OVERDUE')
                ORDER BY seq ASC
                FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && (remPrin > 0 || remInt > 0)) {
                    UUID instId = rs.getObject("id", UUID.class);
                    if (firstInstId == null) firstInstId = instId;
                    long prin = rs.getLong("principal");
                    long paidPrin = rs.getLong("paid_principal");
                    long inc = rs.getLong("income");
                    long paidInc = rs.getLong("paid_income");

                    long applyPrin = Math.min(remPrin, prin - paidPrin);
                    long applyInc = Math.min(remInt, inc - paidInc);
                    if (applyPrin > 0 || applyInc > 0) {
                        long newPaidPrin = paidPrin + applyPrin;
                        long newPaidInc = paidInc + applyInc;
                        String newStatus = (newPaidPrin == prin && newPaidInc == inc) ? "PAID" : "PARTIAL";
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE products.installment
                                SET paid_principal = ?, paid_income = ?, status = ?,
                                    version = version + 1, updated_at = now(), actor = ?, correlation = ?
                                WHERE run = ? AND id = ?
                                """)) {
                            upd.setLong(1, newPaidPrin);
                            upd.setLong(2, newPaidInc);
                            upd.setString(3, newStatus);
                            upd.setObject(4, ctx.actorId());
                            upd.setObject(5, ctx.correlationId());
                            upd.setObject(6, ctx.runId());
                            upd.setObject(7, instId);
                            upd.executeUpdate();
                        }
                        if (applyPrin > 0) {
                            insertAllocation(conn, ctx, instId, journalId, "PRINCIPAL", applyPrin);
                            remPrin -= applyPrin;
                        }
                        if (applyInc > 0) {
                            insertAllocation(conn, ctx, instId, journalId, "INCOME", applyInc);
                            remInt -= applyInc;
                        }
                    }
                }
            }
        }
        // If accrued interest had no pre-scheduled income line on installments, record it against the first installment.
        if (remInt > 0 && firstInstId != null) {
            insertAllocation(conn, ctx, firstInstId, journalId, "INCOME", remInt);
        }
    }

    private void insertAllocation(
            Connection conn, ProductContext ctx, UUID instId, UUID journalId, String component, long delta)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.allocation (run, id, installment, journal, component, delta, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (run, installment, journal, component) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, UUID.randomUUID());
            ps.setObject(3, instId);
            ps.setObject(4, journalId);
            ps.setString(5, component);
            ps.setLong(6, delta);
            ps.setObject(7, ctx.actorId());
            ps.setObject(8, ctx.correlationId());
            ps.executeUpdate();
        }
    }

    private Optional<CollectionResult> checkCollectionReplay(
            Connection conn, UUID runId, ContractView c, UUID expectedJournalId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT component, SUM(delta) FROM products.allocation
                WHERE run = ? AND journal = ?
                GROUP BY component
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, expectedJournalId);
            long prin = 0;
            long inc = 0;
            boolean found = false;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found = true;
                    if ("PRINCIPAL".equals(rs.getString(1))) prin = rs.getLong(2);
                    else if ("INCOME".equals(rs.getString(1))) inc = rs.getLong(2);
                }
            }
            if (!found) {
                return Optional.empty();
            }
            long remPrin = remainingInstallmentPrincipal(conn, runId, c.id());
            return Optional.of(new CollectionResult(c.id(), prin + inc, inc, prin,
                    remPrin, c.accruedIncomePiastres(), expectedJournalId, true));
        }
    }

    private Optional<AccrualResult> findAccrualLog(
            Connection conn, UUID runId, UUID contractId, LocalDate accrualDate, String kind) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT amount, journal FROM products.accrual_log
                WHERE run = ? AND contract = ? AND accrual_date = ? AND kind = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, contractId);
            ps.setDate(3, Date.valueOf(accrualDate));
            ps.setString(4, kind);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new AccrualResult(
                        contractId, accrualDate, kind, rs.getLong("amount"),
                        rs.getObject("journal", UUID.class), true));
            }
        }
    }

    private void recordAccrualLog(
            Connection conn, ProductContext ctx, UUID contractId, LocalDate accrualDate, String kind, long amount, UUID journalId)
            throws SQLException {
        UUID id = UUID.nameUUIDFromBytes(("accrual:" + ctx.runId() + ":" + contractId + ":" + accrualDate + ":" + kind)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.accrual_log (run, id, contract, accrual_date, kind, amount, journal, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, id);
            ps.setObject(3, contractId);
            ps.setDate(4, Date.valueOf(accrualDate));
            ps.setString(5, kind);
            ps.setLong(6, amount);
            ps.setObject(7, journalId);
            ps.setObject(8, ctx.actorId());
            ps.setObject(9, ctx.correlationId());
            ps.executeUpdate();
        }
    }

    private PostingResult postJournal(
            Connection conn, ProductContext ctx, PeriodRecord period, String effect, String rule, String sourceRef,
            List<PostingLine> lines) {
        try {
            return LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), effect, JournalKind.ORDINARY, rule, period.id(), null, null,
                    period.businessDate(), ctx.asOf(), sourceRef, "EGP", ctx.actorId(), ctx.correlationId(), lines));
        } catch (AccountingException ex) {
            throw ProductGovernance.mapAccounting(ex, ctx.correlationId());
        }
    }
}
