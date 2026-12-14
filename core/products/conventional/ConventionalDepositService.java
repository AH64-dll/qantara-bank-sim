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
import bank.products.common.ProductErrorCode;
import bank.products.common.ProductException;
import bank.products.common.ProductGovernance;
import bank.products.common.ProductGovernance.AccountInfo;
import bank.products.common.ProductModels.AccrualResult;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import bank.products.common.ProductModels.TermBreakQuoteView;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Conventional deposit products (Book CONV only):
 * - AC03 Savings (J02, J06): accrue on eligible daily balance, credit on scheduled date idempotently.
 * - AC04 Fixed term deposit (J06): fund from current (2010 -> 2030), accrue simple actual/365
 *   (5010 -> 2040), mature or renew with consent, and reject unscheduled break without quoted settlement.
 */
public final class ConventionalDepositService {

    private static final BigDecimal DAYS_365 = BigDecimal.valueOf(365);
    private final ProductGovernance gov;

    public ConventionalDepositService(AccessService accessService) {
        this.gov = new ProductGovernance(Objects.requireNonNull(accessService, "accessService"));
    }

    /**
     * Opens an AC03 savings contract linked to a conventional savings account.
     */
    public ContractView openSavingsContract(
            Connection conn,
            ProductContext ctx,
            String contractRef,
            UUID templateId,
            UUID savingsAccountId,
            UUID obligorPersonId,
            BigDecimal annualRate,
            LocalDate startDate) throws SQLException {
        validateBasicArgs(ctx, contractRef, annualRate, startDate);
        Objects.requireNonNull(obligorPersonId, "obligorPersonId");

        AccountInfo acct = gov.requireActiveAccount(conn, ctx.runId(), savingsAccountId, Book.CONV, ctx.correlationId());
        if (!"AC03".equals(acct.templateCode())) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "savingsAccountId",
                    "AC03 savings contract requires an account opened on an AC03 template");
        }
        gov.requireAccountOwner(conn, ctx.runId(), acct.id(), obligorPersonId, null, ctx.asOf(), ctx.correlationId());
        gov.requireEligibleTemplateForOrigination(conn, ctx, templateId, "AC03", Book.CONV, acct.branchId(), startDate);
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_ORIGINATE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "ACCOUNT", acct.id(), acct.branchId(), Book.CONV, null);

        String termsDigest = ProductGovernance.sha256Hex("AC03|" + contractRef + "|" + templateId + "|" + annualRate.stripTrailingZeros());
        Optional<ContractView> existing = ProductGovernance.findContractByRef(conn, ctx.runId(), contractRef);
        if (existing.isPresent()) {
            ProductGovernance.verifyReplayContractMatches(
                    existing.get(), "AC03", Book.CONV, templateId, acct.id(), obligorPersonId, null, termsDigest, ctx.correlationId());
            return existing.get();
        }

        UUID contractId = UUID.nameUUIDFromBytes(("ac03:" + ctx.runId() + ":" + contractRef).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract (
                    run, id, contract_ref, template, account, book, branch, product_code,
                    obligor_person, principal, limit_amount, rate, basis, starts, state,
                    terms_digest, created_by, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'CONV', ?, 'AC03', ?, 0, 0, ?, 'ACTUAL_365', ?, 'ACTIVE', ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            ps.setString(3, contractRef);
            ps.setObject(4, templateId);
            ps.setObject(5, acct.id());
            ps.setObject(6, acct.branchId());
            ps.setObject(7, obligorPersonId);
            ps.setBigDecimal(8, annualRate);
            ps.setDate(9, Date.valueOf(startDate));
            ps.setString(10, termsDigest);
            ps.setObject(11, ctx.actorId());
            ps.setObject(12, ctx.actorId());
            ps.setObject(13, ctx.correlationId());
            ps.executeUpdate();
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    /**
     * Accrues AC03 savings interest for {@code accrualDate} on {@code eligibleBalancePiastres}
     * over {@code days} (default 1) via J06 (5010 -> 2040). Idempotent per (contract, accrualDate).
     */
    public AccrualResult accrueSavingsInterest(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            LocalDate accrualDate,
            long eligibleBalancePiastres,
            int days) throws SQLException {
        Objects.requireNonNull(accrualDate, "accrualDate");
        if (eligibleBalancePiastres <= 0 || days <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "amount",
                    "eligibleBalancePiastres and days must be positive");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        if (!"AC03".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Contract is not a conventional AC03 savings contract");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, null);
        if (accrualDate.isBefore(c.starts())) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "accrualDate",
                    "Accrual date " + accrualDate + " precedes contract start " + c.starts());
        }

        long interestPiastres = computeSimpleInterestActual365(eligibleBalancePiastres, c.rate(), days);
        if (interestPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "interest",
                    "Computed interest rounds to zero piastres");
        }

        Optional<AccrualResult> replay = findAccrualLog(conn, ctx.runId(), contractId, accrualDate, "SAVINGS_ACCRUAL");
        if (replay.isPresent()) {
            if (replay.get().amountPiastres() != interestPiastres) {
                throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "eligibleBalancePiastres",
                        "Accrual for " + accrualDate + " already recorded with different amount");
            }
            return replay.get();
        }
        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Savings contract is not ACTIVE");
        }
        AccountPosition pos = PositionService.getPosition(conn, ctx.runId(), c.accountId())
                .orElseThrow(() -> new ProductException(ProductErrorCode.NOT_FOUND, ctx.correlationId(),
                        "accountId", "Account position not found"));
        if (eligibleBalancePiastres > pos.booked()) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "eligibleBalancePiastres",
                    "Eligible balance " + eligibleBalancePiastres + " exceeds savings booked balance " + pos.booked());
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJ06(conn, ctx, period, "ac03:accrue:" + contractId + ":" + accrualDate,
                "AC03:ACCRUE:" + c.contractRef(),
                List.of(
                        PostingLine.forGl("5010", Book.CONV, c.branchId(), Side.D, interestPiastres, LineDetailRef.contract(contractId)),
                        PostingLine.forGl("2040", Book.CONV, c.branchId(), Side.C, interestPiastres, LineDetailRef.contract(contractId))
                ));
        recordAccrualLog(conn, ctx, contractId, accrualDate, "SAVINGS_ACCRUAL", interestPiastres, posted.journalId());
        updateAccruedIncome(conn, ctx, contractId, c.accruedIncomePiastres() + interestPiastres);
        return new AccrualResult(contractId, accrualDate, "SAVINGS_ACCRUAL", interestPiastres, posted.journalId(), false);
    }

    /**
     * Credits accrued AC03 savings interest to customer savings deposit (2040 -> 2020) on {@code creditDate}.
     * Replaying the cutoff date cannot double-credit.
     */
    public AccrualResult creditSavingsInterest(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            LocalDate creditDate) throws SQLException {
        Objects.requireNonNull(creditDate, "creditDate");
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        if (!"AC03".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Contract is not a conventional AC03 savings contract");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV,
                c.accruedIncomePiastres());

        Optional<AccrualResult> replay = findAccrualLog(conn, ctx.runId(), contractId, creditDate, "SAVINGS_CREDIT");
        if (replay.isPresent()) {
            return replay.get();
        }
        if (c.accruedIncomePiastres() <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "accruedIncome",
                    "No accrued savings interest to credit");
        }

        long creditAmt = c.accruedIncomePiastres();
        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJ06(conn, ctx, period, "ac03:credit:" + contractId + ":" + creditDate,
                "AC03:CREDIT:" + c.contractRef(),
                List.of(
                        PostingLine.forGl("2040", Book.CONV, c.branchId(), Side.D, creditAmt, LineDetailRef.contract(contractId)),
                        PostingLine.forAccount("2020", Book.CONV, c.branchId(), c.accountId(), Side.C, creditAmt)
                ));
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, creditAmt);
        }
        recordAccrualLog(conn, ctx, contractId, creditDate, "SAVINGS_CREDIT", creditAmt, posted.journalId());
        updateAccruedIncome(conn, ctx, contractId, 0L);
        return new AccrualResult(contractId, creditDate, "SAVINGS_CREDIT", creditAmt, posted.journalId(), false);
    }

    /**
     * Opens an AC04 fixed-term deposit funded from the customer's conventional current account
     * via J06 (2010 -> 2030).
     */
    public ContractView openTermDeposit(
            Connection conn,
            ProductContext ctx,
            String contractRef,
            UUID templateId,
            UUID fundingCurrentAccountId,
            UUID obligorPersonId,
            UUID obligorCompanyId,
            long principalPiastres,
            BigDecimal annualRate,
            LocalDate startDate,
            LocalDate maturityDate) throws SQLException {
        validateBasicArgs(ctx, contractRef, annualRate, startDate);
        Objects.requireNonNull(maturityDate, "maturityDate");
        if (principalPiastres <= 0 || !maturityDate.isAfter(startDate)) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "principal",
                    "Positive principal and maturityDate after startDate are required");
        }
        if ((obligorPersonId == null) == (obligorCompanyId == null)) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "obligor",
                    "Exactly one obligor is required");
        }

        AccountInfo acct = gov.requireActiveAccount(conn, ctx.runId(), fundingCurrentAccountId, Book.CONV, ctx.correlationId());
        if (!"AC01".equals(acct.templateCode()) && !"AC02".equals(acct.templateCode())) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "fundingCurrentAccountId",
                    "AC04 term deposit must be funded from an AC01/AC02 current account");
        }
        gov.requireAccountOwner(conn, ctx.runId(), acct.id(), obligorPersonId, obligorCompanyId, ctx.asOf(), ctx.correlationId());
        gov.requireEligibleTemplateForOrigination(conn, ctx, templateId, "AC04", Book.CONV, acct.branchId(), startDate, principalPiastres);
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_ORIGINATE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "ACCOUNT", acct.id(), acct.branchId(), Book.CONV, principalPiastres);

        String termsDigest = ProductGovernance.sha256Hex("AC04|" + contractRef + "|" + principalPiastres + "|"
                + annualRate.stripTrailingZeros() + "|" + startDate + "|" + maturityDate);
        Optional<ContractView> existing = ProductGovernance.findContractByRef(conn, ctx.runId(), contractRef);
        if (existing.isPresent()) {
            ProductGovernance.verifyReplayContractMatches(
                    existing.get(), "AC04", Book.CONV, templateId, acct.id(), obligorPersonId, obligorCompanyId, termsDigest, ctx.correlationId());
            return existing.get();
        }

        UUID contractId = UUID.nameUUIDFromBytes(("ac04:" + ctx.runId() + ":" + contractRef).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract (
                    run, id, contract_ref, template, account, book, branch, product_code,
                    obligor_person, obligor_company, principal, limit_amount, rate, basis,
                    starts, ends, state, terms_digest, created_by, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'CONV', ?, 'AC04', ?, ?, ?, 0, ?, 'ACTUAL_365', ?, ?, 'ACTIVE', ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            ps.setString(3, contractRef);
            ps.setObject(4, templateId);
            ps.setObject(5, acct.id());
            ps.setObject(6, acct.branchId());
            ps.setObject(7, obligorPersonId);
            ps.setObject(8, obligorCompanyId);
            ps.setLong(9, principalPiastres);
            ps.setBigDecimal(10, annualRate);
            ps.setDate(11, Date.valueOf(startDate));
            ps.setDate(12, Date.valueOf(maturityDate));
            ps.setString(13, termsDigest);
            ps.setObject(14, ctx.actorId());
            ps.setObject(15, ctx.actorId());
            ps.setObject(16, ctx.correlationId());
            ps.executeUpdate();
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJ06(conn, ctx, period, "ac04:open:" + contractId,
                "AC04:OPEN:" + contractRef,
                List.of(
                        PostingLine.forAccount("2010", Book.CONV, acct.branchId(), acct.id(), Side.D, principalPiastres),
                        PostingLine.forGl("2030", Book.CONV, acct.branchId(), Side.C, principalPiastres, LineDetailRef.contract(contractId))
                ));
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_ORIGINATE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, principalPiastres);
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    /**
     * Accrues AC04 fixed-term interest (simple actual/365) via J06 (5010 -> 2040).
     * Example (PRODUCTS.md): 36,500 EGP @ 5% for 20 days = 100 EGP (10,000 piastres) exact.
     * Idempotent per (contract, accrualDate).
     */
    public AccrualResult accrueTermInterest(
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
        if (!"AC04".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Contract is not a conventional AC04 term deposit");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, null);
        if (accrualDate.isBefore(c.starts()) || (c.ends() != null && accrualDate.isAfter(c.ends()))) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "accrualDate",
                    "Term deposit accrual date " + accrualDate + " must fall inside [" + c.starts() + ".." + c.ends() + "]");
        }

        long interestPiastres = computeSimpleInterestActual365(c.principalPiastres(), c.rate(), daysElapsed);
        if (interestPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "interest",
                    "Computed term interest rounds to zero piastres");
        }

        Optional<AccrualResult> replay = findAccrualLog(conn, ctx.runId(), contractId, accrualDate, "TERM_ACCRUAL");
        if (replay.isPresent()) {
            if (replay.get().amountPiastres() != interestPiastres) {
                throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "daysElapsed",
                        "Term accrual for " + accrualDate + " already recorded with different amount");
            }
            return replay.get();
        }
        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Term deposit is not ACTIVE");
        }
        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJ06(conn, ctx, period, "ac04:accrue:" + contractId + ":" + accrualDate,
                "AC04:ACCRUE:" + c.contractRef(),
                List.of(
                        PostingLine.forGl("5010", Book.CONV, c.branchId(), Side.D, interestPiastres, LineDetailRef.contract(contractId)),
                        PostingLine.forGl("2040", Book.CONV, c.branchId(), Side.C, interestPiastres, LineDetailRef.contract(contractId))
                ));
        recordAccrualLog(conn, ctx, contractId, accrualDate, "TERM_ACCRUAL", interestPiastres, posted.journalId());
        updateAccruedIncome(conn, ctx, contractId, c.accruedIncomePiastres() + interestPiastres);
        return new AccrualResult(contractId, accrualDate, "TERM_ACCRUAL", interestPiastres, posted.journalId(), false);
    }

    /**
     * Matures an AC04 fixed-term deposit on or after maturityDate, paying principal + accrued interest
     * via J06 (2030 -> 2010 and 2040 -> 2010) with no renewal or withholding.
     * Example (PRODUCTS.md): 36,500 principal + 100 accrued = 36,600 EGP paid to current account.
     */
    public ContractView matureTermDeposit(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            LocalDate maturityBusinessDate) throws SQLException {
        Objects.requireNonNull(maturityBusinessDate, "maturityBusinessDate");
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        if (!"AC04".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Contract is not a conventional AC04 term deposit");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV,
                c.principalPiastres() + c.accruedIncomePiastres());

        if ("MATURED".equals(c.state())) {
            return c;
        }
        gov.requireActiveAccount(conn, ctx.runId(), c.accountId(), Book.CONV, ctx.correlationId());
        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Term deposit cannot mature from state " + c.state());
        }
        if (c.ends() != null && maturityBusinessDate.isBefore(c.ends())) {
            throw new ProductException(ProductErrorCode.UNQUOTED_BREAK_REJECTED, ctx.correlationId(), "maturityDate",
                    "Term deposit has not matured (" + c.ends() + "); early exit requires quoted settlement");
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        long principal = c.principalPiastres();
        long accrued = c.accruedIncomePiastres();
        boolean anyFresh = false;
        if (accrued > 0) {
            PostingResult intPost = postJ06(conn, ctx, period, "ac04:mature-int:" + contractId,
                    "AC04:MATURE_INT:" + c.contractRef(),
                    List.of(
                            PostingLine.forGl("2040", Book.CONV, c.branchId(), Side.D, accrued, LineDetailRef.contract(contractId)),
                            PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.C, accrued)
                    ));
            anyFresh = anyFresh || !intPost.idempotentReplay();
        }
        PostingResult prinPost = postJ06(conn, ctx, period, "ac04:mature-prin:" + contractId,
                "AC04:MATURE_PRIN:" + c.contractRef(),
                List.of(
                        PostingLine.forGl("2030", Book.CONV, c.branchId(), Side.D, principal, LineDetailRef.contract(contractId)),
                        PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.C, principal)
                ));
        anyFresh = anyFresh || !prinPost.idempotentReplay();
        if (anyFresh) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, principal + accrued);
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET state = 'MATURED', accrued_income = 0, version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, contractId);
            ps.executeUpdate();
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    /**
     * Renews an AC04 fixed-term deposit at or after maturity into a new AC04 contract ONLY with explicit
     * customer consent (PRODUCTS.md AC04). Rejects missing consent with CONSENT_REQUIRED.
     */
    public ContractView renewTermDeposit(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            String newContractRef,
            UUID newTemplateId,
            BigDecimal newAnnualRate,
            LocalDate renewalDate,
            LocalDate newMaturityDate,
            boolean capitalizeInterest,
            String customerConsentRef) throws SQLException {
        if (customerConsentRef == null || customerConsentRef.isBlank()) {
            throw new ProductException(ProductErrorCode.CONSENT_REQUIRED, ctx.correlationId(), "customerConsentRef",
                    "Explicit customer consent reference is required to renew AC04 term deposit");
        }
        validateBasicArgs(ctx, newContractRef, newAnnualRate, renewalDate);
        Objects.requireNonNull(newMaturityDate, "newMaturityDate");
        if (!newMaturityDate.isAfter(renewalDate)) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "newMaturityDate",
                    "newMaturityDate must follow renewalDate");
        }

        ContractView oldContract = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        if (!"AC04".equals(oldContract.productCode()) || oldContract.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Contract is not a conventional AC04 term deposit");
        }
        if (oldContract.ends() != null && renewalDate.isBefore(oldContract.ends())) {
            throw new ProductException(ProductErrorCode.UNQUOTED_BREAK_REJECTED, ctx.correlationId(), "renewalDate",
                    "Term deposit cannot renew before maturity date " + oldContract.ends());
        }
        AccountInfo acct = gov.requireActiveAccount(conn, ctx.runId(), oldContract.accountId(), Book.CONV, ctx.correlationId());

        Optional<ContractView> existingNew = ProductGovernance.findContractByRef(conn, ctx.runId(), newContractRef);
        long accrued = oldContract.accruedIncomePiastres();
        long newPrincipal = existingNew.map(ContractView::principalPiastres)
                .orElseGet(() -> oldContract.principalPiastres() + (capitalizeInterest ? accrued : 0L));
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_ORIGINATE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "ACCOUNT", acct.id(), acct.branchId(), Book.CONV, newPrincipal);

        if (existingNew.isPresent()) {
            long expectedPrin = oldContract.principalPiastres() + (capitalizeInterest ? accrued : 0L);
            // If oldContract already matured during initial renewal, check core immutable attributes match.
            ContractView ev = existingNew.get();
            if (!"AC04".equals(ev.productCode()) || ev.book() != Book.CONV || !ev.templateId().equals(newTemplateId)
                    || !ev.accountId().equals(oldContract.accountId()) || !ev.starts().equals(renewalDate)
                    || (expectedPrin > 0 && ev.principalPiastres() < oldContract.principalPiastres())) {
                throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "newContractRef",
                        "Renewal contractRef already exists with different parameters");
            }
            return ev;
        }

        if (!"ACTIVE".equals(oldContract.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Term deposit must be ACTIVE to renew (state=" + oldContract.state() + ")");
        }

        gov.requireEligibleTemplateForOrigination(
                conn, ctx, newTemplateId, "AC04", Book.CONV, acct.branchId(), renewalDate, newPrincipal);

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        if (accrued > 0) {
            postJ06(conn, ctx, period, "ac04:mature-int:" + contractId, "AC04:MATURE_INT:" + oldContract.contractRef(),
                    List.of(
                            PostingLine.forGl("2040", Book.CONV, acct.branchId(), Side.D, accrued, LineDetailRef.contract(contractId)),
                            PostingLine.forAccount("2010", Book.CONV, acct.branchId(), acct.id(), Side.C, accrued)
                    ));
        }
        postJ06(conn, ctx, period, "ac04:mature-prin:" + contractId, "AC04:MATURE_PRIN:" + oldContract.contractRef(),
                List.of(
                        PostingLine.forGl("2030", Book.CONV, acct.branchId(), Side.D, oldContract.principalPiastres(), LineDetailRef.contract(contractId)),
                        PostingLine.forAccount("2010", Book.CONV, acct.branchId(), acct.id(), Side.C, oldContract.principalPiastres())
                ));
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET state = 'MATURED', accrued_income = 0, version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, contractId);
            ps.executeUpdate();
        }

        UUID newContractId = UUID.nameUUIDFromBytes(("ac04:" + ctx.runId() + ":" + newContractRef).getBytes(StandardCharsets.UTF_8));
        String termsDigest = ProductGovernance.sha256Hex("AC04|RENEW|" + contractId + "|" + newContractRef + "|" + newPrincipal + "|"
                + newAnnualRate.stripTrailingZeros() + "|" + renewalDate + "|" + newMaturityDate + "|" + customerConsentRef);
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract (
                    run, id, contract_ref, template, account, book, branch, product_code,
                    obligor_person, obligor_company, principal, limit_amount, rate, basis,
                    starts, ends, state, terms_digest, created_by, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'CONV', ?, 'AC04', ?, ?, ?, 0, ?, 'ACTUAL_365', ?, ?, 'ACTIVE', ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, newContractId);
            ps.setString(3, newContractRef);
            ps.setObject(4, newTemplateId);
            ps.setObject(5, acct.id());
            ps.setObject(6, acct.branchId());
            ps.setObject(7, oldContract.obligorPersonId());
            ps.setObject(8, oldContract.obligorCompanyId());
            ps.setLong(9, newPrincipal);
            ps.setBigDecimal(10, newAnnualRate);
            ps.setDate(11, Date.valueOf(renewalDate));
            ps.setDate(12, Date.valueOf(newMaturityDate));
            ps.setString(13, termsDigest);
            ps.setObject(14, ctx.actorId());
            ps.setObject(15, ctx.actorId());
            ps.setObject(16, ctx.correlationId());
            ps.executeUpdate();
        }
        PostingResult fundPost = postJ06(conn, ctx, period, "ac04:open:" + newContractId, "AC04:RENEW:" + newContractRef,
                List.of(
                        PostingLine.forAccount("2010", Book.CONV, acct.branchId(), acct.id(), Side.D, newPrincipal),
                        PostingLine.forGl("2030", Book.CONV, acct.branchId(), Side.C, newPrincipal, LineDetailRef.contract(newContractId))
                ));
        if (!fundPost.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_ORIGINATE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, newPrincipal);
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), newContractId, ctx.correlationId(), false);
    }

    /**
     * Records an authorized early-break settlement quote for an AC04 fixed-term deposit.
     */
    public TermBreakQuoteView quoteTermBreak(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            String quoteRef,
            long quotedInterestPayoutPiastres,
            Instant expiresAt) throws SQLException {
        if (quoteRef == null || quoteRef.isBlank() || quotedInterestPayoutPiastres < 0 || expiresAt == null) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "quoteRef",
                    "quoteRef, nonnegative quotedInterestPayoutPiastres, and expiresAt are required");
        }
        if (!expiresAt.isAfter(ctx.asOf())) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "expiresAt",
                    "Quote expiry must follow ctx.asOf()");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        if (!"AC04".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Contract is not a conventional AC04 term deposit");
        }
        ScopedPrincipal approver = gov.requireHumanActor(conn, ctx);
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV, null);

        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, principal, accrued_snapshot, quoted_interest_payout, forfeited_interest,
                       expires_at, status, approver
                FROM products.term_break_quote
                WHERE run = ? AND contract = ? AND quote_ref = ?
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            ps.setString(3, quoteRef);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long qPayout = rs.getLong("quoted_interest_payout");
                    long qAccrued = rs.getLong("accrued_snapshot");
                    if (qPayout != quotedInterestPayoutPiastres || qAccrued != c.accruedIncomePiastres()) {
                        throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "quoteRef",
                                "Quote reference already exists with different terms");
                    }
                    return new TermBreakQuoteView(
                            rs.getObject("id", UUID.class), contractId, quoteRef,
                            rs.getLong("principal"), qAccrued, qPayout, rs.getLong("forfeited_interest"),
                            rs.getTimestamp("expires_at").toInstant(), rs.getString("status"),
                            rs.getObject("approver", UUID.class));
                }
            }
        }

        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Term deposit must be ACTIVE to quote early break");
        }
        if (quotedInterestPayoutPiastres > c.accruedIncomePiastres()) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "quotedInterestPayoutPiastres",
                    "Quoted break interest cannot exceed accrued interest " + c.accruedIncomePiastres());
        }

        UUID quoteId = UUID.nameUUIDFromBytes(("ac04-quote:" + ctx.runId() + ":" + contractId + ":" + quoteRef)
                .getBytes(StandardCharsets.UTF_8));
        long forfeited = c.accruedIncomePiastres() - quotedInterestPayoutPiastres;
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.term_break_quote (
                    run, id, contract, quote_ref, principal, accrued_snapshot, quoted_interest_payout,
                    forfeited_interest, expires_at, status, approver, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'QUOTED', ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, quoteId);
            ps.setObject(3, contractId);
            ps.setString(4, quoteRef);
            ps.setLong(5, c.principalPiastres());
            ps.setLong(6, c.accruedIncomePiastres());
            ps.setLong(7, quotedInterestPayoutPiastres);
            ps.setLong(8, forfeited);
            ps.setTimestamp(9, Timestamp.from(expiresAt));
            ps.setObject(10, approver.personId());
            ps.setObject(11, ctx.actorId());
            ps.setObject(12, ctx.correlationId());
            ps.executeUpdate();
        }
        return new TermBreakQuoteView(
                quoteId, contractId, quoteRef, c.principalPiastres(), c.accruedIncomePiastres(),
                quotedInterestPayoutPiastres, forfeited, expiresAt, "QUOTED", approver.personId());
    }

    /**
     * Breaks an AC04 fixed-term deposit before maturity against a persisted, unexpired quote.
     * Per PRODUCTS.md AC04: strictly rejects unscheduled break without an explicit quoted settlement!
     */
    public ContractView breakTermDeposit(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            String quoteRef) throws SQLException {
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        if (!"AC04".equals(c.productCode()) || c.book() != Book.CONV) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Contract is not a conventional AC04 term deposit");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.CONV,
                c.principalPiastres() + c.accruedIncomePiastres());

        if (quoteRef == null || quoteRef.isBlank()) {
            throw new ProductException(ProductErrorCode.UNQUOTED_BREAK_REJECTED, ctx.correlationId(), "quoteRef",
                    "Unscheduled AC04 term deposit break rejected without an approved quoted settlement (PRODUCTS.md AC04)");
        }

        UUID quoteId;
        long qPrincipal;
        long qAccruedSnapshot;
        long qPayout;
        long qForfeited;
        Instant qExpiresAt;
        String qStatus;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, principal, accrued_snapshot, quoted_interest_payout, forfeited_interest, expires_at, status
                FROM products.term_break_quote
                WHERE run = ? AND contract = ? AND quote_ref = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            ps.setString(3, quoteRef);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ProductException(ProductErrorCode.UNQUOTED_BREAK_REJECTED, ctx.correlationId(), "quoteRef",
                            "AC04 break quote " + quoteRef + " not found; unquoted break rejected");
                }
                quoteId = rs.getObject("id", UUID.class);
                qPrincipal = rs.getLong("principal");
                qAccruedSnapshot = rs.getLong("accrued_snapshot");
                qPayout = rs.getLong("quoted_interest_payout");
                qForfeited = rs.getLong("forfeited_interest");
                qExpiresAt = rs.getTimestamp("expires_at").toInstant();
                qStatus = rs.getString("status");
            }
        }

        if ("EXECUTED".equals(qStatus) && "BROKEN".equals(c.state())) {
            return c;
        }
        if ("EXPIRED".equals(qStatus) || !ctx.asOf().isBefore(qExpiresAt)) {
            throw new ProductException(ProductErrorCode.UNQUOTED_BREAK_REJECTED, ctx.correlationId(), "quoteRef",
                    "AC04 break quote " + quoteRef + " has expired at " + qExpiresAt);
        }
        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Term deposit is not ACTIVE");
        }
        if (qPrincipal != c.principalPiastres() || qAccruedSnapshot != c.accruedIncomePiastres()) {
            throw new ProductException(ProductErrorCode.UNQUOTED_BREAK_REJECTED, ctx.correlationId(), "quoteRef",
                    "AC04 break quote is stale relative to current principal/accrued balances");
        }
        gov.requireActiveAccount(conn, ctx.runId(), c.accountId(), Book.CONV, ctx.correlationId());

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        boolean anyFresh = false;
        if (qPayout > 0) {
            PostingResult payoutPost = postJ06(conn, ctx, period, "ac04:break-int:" + contractId,
                    "AC04:BREAK_INT:" + quoteRef,
                    List.of(
                            PostingLine.forGl("2040", Book.CONV, c.branchId(), Side.D, qPayout, LineDetailRef.contract(contractId)),
                            PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.C, qPayout)
                    ));
            anyFresh = anyFresh || !payoutPost.idempotentReplay();
        }
        if (qForfeited > 0) {
            PostingResult forfeitPost = postJ06(conn, ctx, period, "ac04:break-forfeit:" + contractId,
                    "AC04:BREAK_FORFEIT:" + quoteRef,
                    List.of(
                            PostingLine.forGl("2040", Book.CONV, c.branchId(), Side.D, qForfeited, LineDetailRef.contract(contractId)),
                            PostingLine.forGl("5010", Book.CONV, c.branchId(), Side.C, qForfeited, LineDetailRef.contract(contractId))
                    ));
            anyFresh = anyFresh || !forfeitPost.idempotentReplay();
        }
        PostingResult prinPost = postJ06(conn, ctx, period, "ac04:break-prin:" + contractId,
                "AC04:BREAK_PRIN:" + quoteRef,
                List.of(
                        PostingLine.forGl("2030", Book.CONV, c.branchId(), Side.D, c.principalPiastres(), LineDetailRef.contract(contractId)),
                        PostingLine.forAccount("2010", Book.CONV, c.branchId(), c.accountId(), Side.C, c.principalPiastres())
                ));
        anyFresh = anyFresh || !prinPost.idempotentReplay();
        if (anyFresh) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_SERVICING, c.principalPiastres() + qPayout);
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.term_break_quote
                SET status = 'EXECUTED', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, quoteId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET state = 'BROKEN', accrued_income = 0, version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, contractId);
            ps.executeUpdate();
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    public static long computeSimpleInterestActual365(long principalPiastres, BigDecimal annualRate, int days) {
        return BigDecimal.valueOf(principalPiastres)
                .multiply(annualRate)
                .multiply(BigDecimal.valueOf(days))
                .divide(DAYS_365, 0, RoundingMode.HALF_UP)
                .longValueExact();
    }

    private PostingResult postJ06(
            Connection conn, ProductContext ctx, PeriodRecord period, String effect, String sourceRef, List<PostingLine> lines) {
        try {
            return LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), effect, JournalKind.ORDINARY, "J06", period.id(), null, null,
                    period.businessDate(), ctx.asOf(), sourceRef, "EGP", ctx.actorId(), ctx.correlationId(), lines));
        } catch (AccountingException ex) {
            throw ProductGovernance.mapAccounting(ex, ctx.correlationId());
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

    private void updateAccruedIncome(Connection conn, ProductContext ctx, UUID contractId, long newAccrued) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET accrued_income = ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, newAccrued);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, contractId);
            ps.executeUpdate();
        }
    }

    private void validateBasicArgs(ProductContext ctx, String contractRef, BigDecimal rate, LocalDate startDate) {
        if (contractRef == null || contractRef.isBlank() || rate == null || rate.signum() < 0 || startDate == null) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "contractRef",
                    "contractRef, nonnegative annualRate and startDate are required");
        }
    }
}
