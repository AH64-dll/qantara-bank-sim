package bank.products.conventional;

import bank.access.AccessService;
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
import bank.products.common.ProductModels.RevolvingStatementView;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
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

        AccountInfo acct = gov.requireActiveAccount(conn, ctx.runId(), borrowerAccountId, Book.CONV, ctx.correlationId());
        gov.requireEligibleTemplateForOrigination(conn, ctx, templateId, productCode, Book.CONV, acct.branchId(), startDate);
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_APPROVE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "ACCOUNT", acct.id(), acct.branchId(), Book.CONV, principalPiastres);

        Optional<ContractView> existing = ProductGovernance.findContractByRef(conn, ctx.runId(), contractRef);
        if (existing.isPresent()) {
            return existing.get();
        }

        // EG04 checks: current simulated credit report + insider/indirect-ownership prohibition.
        exposure.requireCurrentCreditReport(conn, ctx.runId(), obligorPersonId, obligorCompanyId, startDate, ctx.correlationId());
        boolean insiderExceptionUsed = exposure.checkRelatedPartyAndInsiderRestriction(
                conn, ctx.runId(), obligorPersonId, obligorCompanyId, startDate,
                statutoryInsiderException, exceptionResolutionDigest, ctx.correlationId());

        UUID contractId = UUID.nameUUIDFromBytes((productCode + ":" + ctx.runId() + ":" + contractRef).getBytes(StandardCharsets.UTF_8));
        LocalDate endDate = startDate.plusMonths(installmentCount);
        String termsDigest = ProductGovernance.sha256Hex(productCode + "|" + contractRef + "|" + principalPiastres
                + "|" + annualRate.stripTrailingZeros() + "|" + startDate + "|" + installmentCount);

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract (
                    run, id, contract_ref, template, account, book, branch, product_code,
                    obligor_person, obligor_company, principal, limit_amount, rate, basis,
                    starts, ends, state, terms_digest, is_insider_exception, exception_resolution_digest,
                    actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'CONV', ?, ?, ?, ?, ?, ?, ?, 'ACTUAL_365', ?, ?, 'ACTIVE', ?, ?, ?, ?, ?)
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
            ps.setObject(18, ctx.actorId());
            ps.setObject(19, ctx.correlationId());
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
        AccountInfo acct = gov.requireActiveAccount(conn, ctx.runId(), accountId, Book.CONV, ctx.correlationId());
        gov.requireEligibleTemplateForOrigination(conn, ctx, templateId, "CR03", Book.CONV, acct.branchId(), startDate);
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_APPROVE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "ACCOUNT", acct.id(), acct.branchId(), Book.CONV, overdraftLimitPiastres);

        Optional<ContractView> existing = ProductGovernance.findContractByRef(conn, ctx.runId(), contractRef);
        if (existing.isPresent()) {
            return existing.get();
        }

        exposure.requireCurrentCreditReport(conn, ctx.runId(), obligorPersonId, obligorCompanyId, startDate, ctx.correlationId());
        exposure.checkRelatedPartyAndInsiderRestriction(conn, ctx.runId(), obligorPersonId, obligorCompanyId,
                startDate, false, null, ctx.correlationId());

        UUID contractId = UUID.nameUUIDFromBytes(("cr03:" + ctx.runId() + ":" + contractRef).getBytes(StandardCharsets.UTF_8));
        String termsDigest = ProductGovernance.sha256Hex("CR03|" + contractRef + "|" + overdraftLimitPiastres + "|" + startDate + "|" + endDate);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract (
                    run, id, contract_ref, template, account, book, branch, product_code,
                    obligor_person, obligor_company, principal, limit_amount, rate, basis,
                    starts, ends, state, terms_digest, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'CONV', ?, 'CR03', ?, ?, 0, ?, ?, 'ACTUAL_365', ?, ?, 'ACTIVE', ?, ?, ?)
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
            ps.setObject(15, ctx.correlationId());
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
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, maxSweepPiastres);

        AccountPosition pos = PositionService.getPosition(conn, ctx.runId(), c.accountId())
                .orElseThrow(() -> new ProductException(ProductErrorCode.NOT_FOUND, ctx.correlationId(),
                        "accountId", "Account position not found"));
        long sweepAmt = Math.min(Math.min(maxSweepPiastres, pos.booked()), pos.overdraftUtilized());
        if (sweepAmt <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "sweep",
                    "No positive deposit balance or utilized overdraft available to sweep");
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        return postJournal(conn, ctx, period, "cr03:sweep:" + overdraftContractId + ":" + sweepRef, "J07",
                "CR03:SWEEP:" + c.contractRef(),
                List.of(
                        PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.D, sweepAmt),
                        PostingLine.forGl("1220", Book.CONV, c.branchId(), Side.C, sweepAmt, LineDetailRef.facility(overdraftContractId))
                ));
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
        AccountInfo acct = gov.requireActiveAccount(conn, ctx.runId(), repaymentAccountId, Book.CONV, ctx.correlationId());
        gov.requireEligibleTemplateForOrigination(conn, ctx, templateId, "CD02", Book.CONV, acct.branchId(), startDate);
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_APPROVE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "ACCOUNT", acct.id(), acct.branchId(), Book.CONV, creditLimitPiastres);

        Optional<ContractView> existing = ProductGovernance.findContractByRef(conn, ctx.runId(), contractRef);
        if (existing.isPresent()) {
            return existing.get();
        }

        exposure.requireCurrentCreditReport(conn, ctx.runId(), obligorPersonId, null, startDate, ctx.correlationId());
        exposure.checkRelatedPartyAndInsiderRestriction(conn, ctx.runId(), obligorPersonId, null,
                startDate, false, null, ctx.correlationId());

        UUID contractId = UUID.nameUUIDFromBytes(("cd02:" + ctx.runId() + ":" + contractRef).getBytes(StandardCharsets.UTF_8));
        String termsDigest = ProductGovernance.sha256Hex("CD02|" + contractRef + "|" + creditLimitPiastres + "|" + startDate);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract (
                    run, id, contract_ref, template, account, book, branch, product_code,
                    obligor_person, principal, limit_amount, rate, basis, starts, ends, state,
                    terms_digest, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'CONV', ?, 'CD02', ?, 0, ?, ?, 'ACTUAL_365', ?, ?, 'ACTIVE', ?, ?, ?)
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
            ps.setObject(14, ctx.correlationId());
            ps.executeUpdate();
        }
        if (exposureGroupRef != null) {
            exposure.reserveGroupExposure(conn, ctx, exposureGroupRef, contractId, creditLimitPiastres,
                    endDate.atStartOfDay(ProductGovernance.CAIRO_ZONE).toInstant());
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    /**
     * Captures revolving credit card spend against unused limit via J05 (1230 -> 2110).
     */
    public ContractView captureRevolvingCard(
            Connection conn,
            ProductContext ctx,
            UUID cardContractId,
            UUID cardInstructionId,
            String captureRef,
            long amountPiastres) throws SQLException {
        if (captureRef == null || captureRef.isBlank() || amountPiastres <= 0 || cardInstructionId == null) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                    "cardInstructionId, captureRef and positive amount required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), true);
        if (!"CD02".equals(c.productCode()) || c.book() != Book.CONV || !"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "contractId",
                    "Active conventional CD02 revolving card required");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, amountPiastres);

        long remainingHeadroom = c.limitPiastres() - c.principalPiastres();
        if (amountPiastres > remainingHeadroom) {
            throw new ProductException(ProductErrorCode.CARD_LIMIT_EXCEEDED, ctx.correlationId(), "amount",
                    "Capture " + amountPiastres + " exceeds revolving card headroom " + remainingHeadroom);
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJournal(conn, ctx, period, "cd02:cap:" + cardContractId + ":" + captureRef, "J05",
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
                    SET principal = principal + ?, version = version + 1, updated_at = now(),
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
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), false);
    }

    /**
     * Issues a CD02 revolving card billing statement and records a due installment for arrears aging.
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
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), true);
        if (!"CD02".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Conventional CD02 card contract required");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, null);

        UUID stmtId = UUID.nameUUIDFromBytes(("cd02-stmt:" + ctx.runId() + ":" + cardContractId + ":" + statementDate)
                .getBytes(StandardCharsets.UTF_8));
        long minDue = Math.min(minimumDuePiastres, c.principalPiastres());
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.revolving_statement (
                    run, id, contract, statement_date, due_date, opening_principal, captures_total,
                    payments_total, closing_principal, minimum_due, status, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 0, ?, 0, ?, ?, 'ISSUED', ?, ?)
                ON CONFLICT (run, contract, statement_date) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, stmtId);
            ps.setObject(3, cardContractId);
            ps.setDate(4, Date.valueOf(statementDate));
            ps.setDate(5, Date.valueOf(dueDate));
            ps.setLong(6, c.principalPiastres());
            ps.setLong(7, c.principalPiastres());
            ps.setLong(8, minDue);
            ps.setObject(9, ctx.actorId());
            ps.setObject(10, ctx.correlationId());
            if (ps.executeUpdate() > 0 && minDue > 0) {
                int nextSeq = nextInstallmentSeq(conn, ctx.runId(), cardContractId);
                insertInstallment(conn, ctx, cardContractId, nextSeq, dueDate, minDue, 0L);
            }
        }
        return new RevolvingStatementView(stmtId, cardContractId, statementDate, dueDate,
                0L, c.principalPiastres(), 0L, c.principalPiastres(), minDue, "ISSUED");
    }

    /**
     * Collects CD02 revolving card payment (2010 -> 1230), reopening credit headroom ONLY for eligible principal paid.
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

        if (paymentPiastres > c.principalPiastres()) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "paymentPiastres",
                    "Payment exceeds revolving card principal balance " + c.principalPiastres());
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJournal(conn, ctx, period, "cd02:pay:" + cardContractId + ":" + paymentRef, "J07",
                "CD02:PAY:" + c.contractRef() + ":" + paymentRef,
                List.of(
                        PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.D, paymentPiastres),
                        PostingLine.forGl("1230", Book.CONV, c.branchId(), Side.C, paymentPiastres, LineDetailRef.contract(cardContractId))
                ));
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, paymentPiastres);
            allocateAcrossInstallments(conn, ctx, cardContractId, posted.journalId(), paymentPiastres, 0L);
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE products.contract
                    SET principal = principal - ?, version = version + 1, updated_at = now(),
                        actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setLong(1, paymentPiastres);
                ps.setObject(2, ctx.actorId());
                ps.setObject(3, ctx.correlationId());
                ps.setObject(4, ctx.runId());
                ps.setObject(5, cardContractId);
                ps.executeUpdate();
            }
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), cardContractId, ctx.correlationId(), false);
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
