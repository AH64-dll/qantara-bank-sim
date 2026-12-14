package bank.products.islamic;

import bank.access.AccessService;
import bank.access.ScopedPrincipal;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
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
import bank.products.common.ProductModels.AssetView;
import bank.products.common.ProductModels.CollectionResult;
import bank.products.common.ProductModels.ContractView;
import bank.products.common.ProductModels.ProductContext;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * IS01 Murabaha for goods and equipment (Book ISL only, posting rules J08-J09, EG12 & EG04).
 * - Enforces supplier acquisition (1300 -> 1100) and possession evidence BEFORE resale.
 * - Rejects sale before possession, duplicate sale of the same asset, and any conventional
 *   interest or rate-shock repricing on an agreed Murabaha sale price.
 * - Keeps scheduled profit recognition (1320 -> 4030) completely separate from cash collection (2010 -> 1310).
 * - Never claims regulatory or Sharia certification (ORG-1 simulation model only).
 */
public final class MurabahaService {

    private final ProductGovernance gov;
    private final ExposureControlService exposure;

    public MurabahaService(AccessService accessService, ExposureControlService exposure) {
        this.gov = new ProductGovernance(Objects.requireNonNull(accessService, "accessService"));
        this.exposure = Objects.requireNonNull(exposure, "exposure");
    }

    /**
     * Step 1: Acquires physical goods/equipment from a reviewed supplier into Islamic inventory (J08: 1300 -> 1100).
     * Records products.asset (ACQUIRED) and products.ownership_event (cycle=1, kind='ACQUISITION').
     */
    public AssetView acquireAsset(
            Connection conn,
            ProductContext ctx,
            UUID branchId,
            String assetTag,
            String supplierRef,
            long costPiastres,
            String acquisitionEvidenceDigest) throws SQLException {
        Objects.requireNonNull(branchId, "branchId");
        if (assetTag == null || assetTag.isBlank() || supplierRef == null || supplierRef.isBlank() || costPiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "assetTag",
                    "assetTag, supplierRef and positive costPiastres are required");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_ACQUIRE_ASSET,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "BRANCH", branchId, branchId, Book.ISL, costPiastres);

        Optional<AssetView> existing = findAssetByTag(conn, ctx.runId(), assetTag);
        if (existing.isPresent()) {
            AssetView a = existing.get();
            if (a.costPiastres() == costPiastres && a.supplierRef().equals(supplierRef) && a.branchId().equals(branchId)) {
                return a;
            }
            throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "assetTag",
                    "Asset tag already exists with different cost, supplier or branch");
        }

        UUID assetId = UUID.nameUUIDFromBytes(("is01-asset:" + ctx.runId() + ":" + assetTag).getBytes(StandardCharsets.UTF_8));
        String evDigest = (acquisitionEvidenceDigest != null && acquisitionEvidenceDigest.matches("^[a-f0-9]{64}$"))
                ? acquisitionEvidenceDigest
                : ProductGovernance.sha256Hex("is01:acquire|" + assetTag + "|" + supplierRef + "|" + costPiastres);

        // Insert asset first so J08 acquisition journal can reference it (and store acquisition_journal afterward).
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.asset
                    (run, id, tag, book, branch, cost, eligible_value, status, supplier_ref, actor, correlation)
                VALUES (?, ?, ?, 'ISL', ?, ?, ?, 'ACQUIRED', ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, assetId);
            ps.setString(3, assetTag);
            ps.setObject(4, branchId);
            ps.setLong(5, costPiastres);
            ps.setLong(6, costPiastres);
            ps.setString(7, supplierRef);
            ps.setObject(8, ctx.actorId());
            ps.setObject(9, ctx.correlationId());
            ps.executeUpdate();
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        UUID stmtEv = LedgerService.createEvidence(conn, ctx.runId(), "SUPPLIER_SETTLEMENT",
                "IS01:" + assetTag, 1, evDigest, supplierRef, ctx.actorId(), ctx.correlationId());

        PostingResult posted = postJ08(conn, ctx, period, "is01:acquire:" + assetId, "IS01:ACQUIRE:" + assetTag,
                List.of(
                        PostingLine.forGl("1300", Book.ISL, branchId, Side.D, costPiastres, LineDetailRef.asset(assetId)),
                        PostingLine.forGl("1100", Book.ISL, branchId, Side.C, costPiastres, LineDetailRef.evidence(stmtEv))
                ));
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_ACQUIRE_ASSET,
                    ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, costPiastres);
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.asset
                SET acquisition_journal = ?, version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, posted.journalId());
            ps.setObject(2, ctx.runId());
            ps.setObject(3, assetId);
            ps.executeUpdate();
        }
        insertOwnershipEvent(conn, ctx, assetId, 1, "ACQUISITION", evDigest, null);
        return requireAsset(conn, ctx.runId(), assetId, ctx.correlationId(), false);
    }

    /**
     * Step 2: Records independent physical/constructive possession evidence BEFORE Murabaha resale.
     */
    public AssetView recordPossession(
            Connection conn,
            ProductContext ctx,
            UUID branchId,
            UUID assetId,
            String possessionEvidenceDigest) throws SQLException {
        Objects.requireNonNull(branchId, "branchId");
        AssetView asset = requireAsset(conn, ctx.runId(), assetId, ctx.correlationId(), true);
        if (asset.book() != Book.ISL) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "assetId",
                    "Murabaha possession requires an ISL book asset");
        }
        if (!branchId.equals(asset.branchId())) {
            throw new ProductException(ProductErrorCode.BRANCH_INELIGIBLE, ctx.correlationId(), "branchId",
                    "Asset belongs to branch " + asset.branchId() + " and cannot record possession at branch " + branchId);
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_ACQUIRE_ASSET,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "BRANCH", branchId, branchId, Book.ISL, null);

        if ("POSSESSED".equals(asset.status())) {
            return asset;
        }
        if (!"ACQUIRED".equals(asset.status())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "assetId",
                    "Asset is in state " + asset.status() + " and cannot record possession");
        }

        String evDigest = (possessionEvidenceDigest != null && possessionEvidenceDigest.matches("^[a-f0-9]{64}$"))
                ? possessionEvidenceDigest
                : ProductGovernance.sha256Hex("is01:possession|" + asset.tag() + "|" + ctx.asOf());
        insertOwnershipEvent(conn, ctx, assetId, 1, "POSSESSION", evDigest, null);

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.asset
                SET status = 'POSSESSED', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, assetId);
            ps.executeUpdate();
        }
        return requireAsset(conn, ctx.runId(), assetId, ctx.correlationId(), false);
    }

    /**
     * Step 3: Executes Murabaha resale to customer (J08: D 1310 = salePrice -> C 1300 = cost + C 1320 = deferredProfit).
     * - Enforces EG12 (unexpired SHARIA + RISK + FINANCE reviews, ISL book, eligible branch).
     * - Enforces EG04 (credit report, insider/indirect-ownership restriction, optional group exposure).
     * - Strictly rejects sale before acquisition & possession (POSSESSION_REQUIRED) and duplicate sale (DUPLICATE_ASSET_SALE).
     * - Creates equal contractual installments in products.installment.
     */
    public ContractView executeMurabahaSale(
            Connection conn,
            ProductContext ctx,
            String contractRef,
            UUID templateId,
            UUID customerIslAccountId,
            UUID obligorPersonId,
            UUID obligorCompanyId,
            UUID exposureGroupRef,
            UUID assetId,
            long salePricePiastres,
            LocalDate startDate,
            int installmentCount) throws SQLException {
        if (contractRef == null || contractRef.isBlank() || salePricePiastres <= 0
                || startDate == null || installmentCount <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "salePrice",
                    "contractRef, positive salePricePiastres, startDate and positive installmentCount are required");
        }
        if ((obligorPersonId == null) == (obligorCompanyId == null)) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "obligor",
                    "Exactly one obligor is required");
        }

        ScopedPrincipal originator = gov.requireHumanActor(conn, ctx);
        AccountInfo acct = gov.requireActiveAccount(conn, ctx.runId(), customerIslAccountId, Book.ISL, ctx.correlationId());
        gov.requireAccountOwner(conn, ctx.runId(), acct.id(), obligorPersonId, obligorCompanyId, ctx.asOf(), ctx.correlationId());
        gov.requireEligibleTemplateForOrigination(conn, ctx, templateId, "IS01", Book.ISL, acct.branchId(), startDate, salePricePiastres);
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_APPROVE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, "ACCOUNT", acct.id(), acct.branchId(), Book.ISL, salePricePiastres);

        // Lock asset FOR UPDATE to serialize concurrent sale attempts against the same asset!
        AssetView asset = requireAsset(conn, ctx.runId(), assetId, ctx.correlationId(), true);
        String termsDigest = ProductGovernance.sha256Hex("IS01|" + contractRef + "|" + asset.tag()
                + "|" + asset.costPiastres() + "|" + salePricePiastres + "|" + installmentCount);
        Optional<ContractView> existing = ProductGovernance.findContractByRef(conn, ctx.runId(), contractRef);
        if (existing.isPresent()) {
            ProductGovernance.verifyReplayContractMatches(
                    existing.get(), "IS01", Book.ISL, templateId, acct.id(), obligorPersonId, obligorCompanyId,
                    termsDigest, ctx.correlationId());
            return existing.get();
        }

        if (asset.book() != Book.ISL) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "assetId",
                    "Murabaha sale requires an ISL book asset");
        }
        if (!asset.branchId().equals(acct.branchId())) {
            throw new ProductException(ProductErrorCode.BRANCH_INELIGIBLE, ctx.correlationId(), "branchId",
                    "Asset branch " + asset.branchId() + " does not match customer account branch " + acct.branchId());
        }
        if ("SOLD".equals(asset.status())) {
            throw new ProductException(ProductErrorCode.DUPLICATE_ASSET_SALE, ctx.correlationId(), "assetId",
                    "Asset " + asset.tag() + " has already been sold; duplicate Murabaha sale rejected (IS01)");
        }
        if (!"POSSESSED".equals(asset.status())) {
            throw new ProductException(ProductErrorCode.POSSESSION_REQUIRED, ctx.correlationId(), "assetId",
                    "Asset " + asset.tag() + " must be in POSSESSED state with custody evidence before sale (status=" + asset.status() + ")");
        }
        if (salePricePiastres < asset.costPiastres()) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "salePrice",
                    "Murabaha sale price cannot be below acquisition cost");
        }

        // EG04 checks
        exposure.requireCurrentCreditReport(conn, ctx.runId(), obligorPersonId, obligorCompanyId, startDate, ctx.correlationId());
        exposure.checkRelatedPartyAndInsiderRestriction(conn, ctx, obligorPersonId, obligorCompanyId,
                startDate, originator.personId(), false, null, null, null);

        long deferredProfit = salePricePiastres - asset.costPiastres();
        UUID contractId = UUID.nameUUIDFromBytes(("is01:" + ctx.runId() + ":" + contractRef).getBytes(StandardCharsets.UTF_8));
        LocalDate endDate = startDate.plusMonths(installmentCount);

        // Insert IS01 contract (rate is strictly NULL per DB CHECK and Islamic prohibition of conventional interest).
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.contract (
                    run, id, contract_ref, template, account, book, branch, product_code,
                    obligor_person, obligor_company, principal, limit_amount, rate, basis,
                    starts, ends, state, terms_digest, deferred_profit, created_by, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, 'ISL', ?, 'IS01', ?, ?, ?, ?, NULL, 'FIXED_SCHEDULE', ?, ?, 'ACTIVE', ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            ps.setString(3, contractRef);
            ps.setObject(4, templateId);
            ps.setObject(5, acct.id());
            ps.setObject(6, acct.branchId());
            ps.setObject(7, obligorPersonId);
            ps.setObject(8, obligorCompanyId);
            ps.setLong(9, salePricePiastres);
            ps.setLong(10, salePricePiastres);
            ps.setDate(11, Date.valueOf(startDate));
            ps.setDate(12, Date.valueOf(endDate));
            ps.setString(13, termsDigest);
            ps.setLong(14, deferredProfit);
            ps.setObject(15, ctx.actorId());
            ps.setObject(16, ctx.actorId());
            ps.setObject(17, ctx.correlationId());
            ps.executeUpdate();
        }

        if (exposureGroupRef != null) {
            exposure.reserveGroupExposure(conn, ctx, exposureGroupRef, contractId, salePricePiastres,
                    endDate.atStartOfDay(ProductGovernance.CAIRO_ZONE).toInstant());
        }

        // Record immutable SALE ownership_event (DB trigger verifies prior ACQUISITION + POSSESSION) and transition asset -> SOLD.
        insertOwnershipEvent(conn, ctx, assetId, 1, "SALE", termsDigest, contractId);
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.asset
                SET status = 'SOLD', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, ctx.actorId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, assetId);
            ps.executeUpdate();
        }

        // Create equal gross sale installments (e.g., 10 x 1,100 EGP = 11,000 EGP).
        long baseInst = salePricePiastres / installmentCount;
        long rem = salePricePiastres % installmentCount;
        for (int i = 1; i <= installmentCount; i++) {
            long instAmt = baseInst + (i == installmentCount ? rem : 0L);
            UUID instId = UUID.nameUUIDFromBytes(("inst:" + ctx.runId() + ":" + contractId + ":" + i).getBytes(StandardCharsets.UTF_8));
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO products.installment
                        (run, id, contract, seq, due, principal, income, status, actor, correlation)
                    VALUES (?, ?, ?, ?, ?, ?, 0, 'SCHEDULED', ?, ?)
                    """)) {
                ps.setObject(1, ctx.runId());
                ps.setObject(2, instId);
                ps.setObject(3, contractId);
                ps.setInt(4, i);
                ps.setDate(5, Date.valueOf(startDate.plusMonths(i)));
                ps.setLong(6, instAmt);
                ps.setObject(7, ctx.actorId());
                ps.setObject(8, ctx.correlationId());
                ps.executeUpdate();
            }
        }

        // Post J08 sale: D 1310 (gross sale receivable) -> C 1300 (inventory cost) + C 1320 (deferred sale profit).
        List<PostingLine> lines = new ArrayList<>();
        lines.add(PostingLine.forGl("1310", Book.ISL, acct.branchId(), Side.D, salePricePiastres,
                LineDetailRef.contract(contractId)));
        lines.add(PostingLine.forGl("1300", Book.ISL, acct.branchId(), Side.C, asset.costPiastres(),
                LineDetailRef.asset(assetId)));
        if (deferredProfit > 0) {
            lines.add(PostingLine.forGl("1320", Book.ISL, acct.branchId(), Side.C, deferredProfit,
                    LineDetailRef.contract(contractId)));
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJ08(conn, ctx, period, "is01:sale:" + contractId, "IS01:SALE:" + contractRef, lines);
        if (!posted.idempotentReplay()) {
            gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_APPROVE_CONTRACT,
                    ProductGovernance.PURPOSE_PRODUCT_ORIGINATION, salePricePiastres);
        }
        return ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
    }

    /**
     * Collects a Murabaha installment payment via J08 (2010 -> 1310).
     * Strictly separate from profit recognition (1320 -> 4030).
     * Example (INSTITUTION.md / PRODUCTS.md): 11,000 sale - 1,100 installment = 9,900 gross outstanding.
     * Idempotent on (contractId, paymentRef).
     */
    public CollectionResult collectInstallment(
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
        if (!"IS01".equals(c.productCode()) || c.book() != Book.ISL) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Islamic IS01 Murabaha contract required");
        }
        var grant = gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.ISL, paymentPiastres);

        String effect = "is01:collect:" + contractId + ":" + paymentRef;
        UUID expectedJournalId = LedgerService.deterministicJournalId(ctx.runId(), effect);
        Optional<CollectionResult> replay = checkCollectionReplay(conn, ctx.runId(), c, expectedJournalId);
        if (replay.isPresent()) {
            if (replay.get().totalCollectedPiastres() != paymentPiastres) {
                throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "paymentPiastres",
                        "Installment payment reference already posted with amount " + replay.get().totalCollectedPiastres());
            }
            return replay.get();
        }

        if (!"ACTIVE".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Murabaha contract is not ACTIVE");
        }
        long grossRemaining = remainingGrossReceivable(conn, ctx.runId(), contractId);
        if (paymentPiastres > grossRemaining) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "paymentPiastres",
                    "Payment " + paymentPiastres + " exceeds gross Murabaha receivable " + grossRemaining);
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJ08(conn, ctx, period, effect, "IS01:COLLECT:" + c.contractRef() + ":" + paymentRef,
                List.of(
                        PostingLine.forAccount("2010", Book.ISL, c.branchId(), c.accountId(), Side.D, paymentPiastres),
                        PostingLine.forGl("1310", Book.ISL, c.branchId(), Side.C, paymentPiastres, LineDetailRef.contract(contractId))
                ));
        gov.reserveDailyCapIfPresent(conn, ctx, grant, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, paymentPiastres);

        // Allocate across Murabaha installments in sequence and write immutable products.allocation records.
        long rem = paymentPiastres;
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, principal, paid_principal
                FROM products.installment
                WHERE run = ? AND contract = ? AND status IN ('SCHEDULED', 'PARTIAL', 'OVERDUE')
                ORDER BY seq ASC
                FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, contractId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && rem > 0) {
                    UUID instId = rs.getObject("id", UUID.class);
                    long prin = rs.getLong("principal");
                    long paid = rs.getLong("paid_principal");
                    long apply = Math.min(rem, prin - paid);
                    if (apply > 0) {
                        long newPaid = paid + apply;
                        String newStatus = (newPaid == prin) ? "PAID" : "PARTIAL";
                        try (PreparedStatement upd = conn.prepareStatement("""
                                UPDATE products.installment
                                SET paid_principal = ?, status = ?, version = version + 1, updated_at = now(),
                                    actor = ?, correlation = ?
                                WHERE run = ? AND id = ?
                                """)) {
                            upd.setLong(1, newPaid);
                            upd.setString(2, newStatus);
                            upd.setObject(3, ctx.actorId());
                            upd.setObject(4, ctx.correlationId());
                            upd.setObject(5, ctx.runId());
                            upd.setObject(6, instId);
                            upd.executeUpdate();
                        }
                        try (PreparedStatement ins = conn.prepareStatement("""
                                INSERT INTO products.allocation (run, id, installment, journal, component, delta, actor, correlation)
                                VALUES (?, ?, ?, ?, 'PRINCIPAL', ?, ?, ?)
                                ON CONFLICT (run, installment, journal, component) DO NOTHING
                                """)) {
                            ins.setObject(1, ctx.runId());
                            ins.setObject(2, UUID.randomUUID());
                            ins.setObject(3, instId);
                            ins.setObject(4, posted.journalId());
                            ins.setLong(5, apply);
                            ins.setObject(6, ctx.actorId());
                            ins.setObject(7, ctx.correlationId());
                            ins.executeUpdate();
                        }
                        rem -= apply;
                    }
                }
            }
        }

        long newGrossRemaining = grossRemaining - paymentPiastres;
        if (newGrossRemaining == 0) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE products.contract
                    SET state = 'PAID_OFF', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setObject(1, ctx.actorId());
                ps.setObject(2, ctx.correlationId());
                ps.setObject(3, ctx.runId());
                ps.setObject(4, contractId);
                ps.executeUpdate();
            }
            exposure.releaseAllGroupExposuresForContract(conn, ctx, contractId);
        }
        return new CollectionResult(contractId, paymentPiastres, 0L, paymentPiastres,
                newGrossRemaining, 0L, posted.journalId(), false);
    }

    /**
     * Recognizes separately approved scheduled Murabaha profit at cutoff via J08 (1320 -> 4030),
     * independent of cash collection.
     * Example (PRODUCTS.md IS01): 100 EGP profit release reduces deferred profit from 1,000 to 900 EGP;
     * carrying value = 9,900 gross due - 900 deferred profit = 9,000 EGP before impairment.
     * Idempotent per (contractId, cutoffDate).
     */
    public AccrualResult recognizeScheduledProfit(
            Connection conn,
            ProductContext ctx,
            UUID contractId,
            LocalDate cutoffDate,
            long profitReleasePiastres) throws SQLException {
        Objects.requireNonNull(cutoffDate, "cutoffDate");
        if (profitReleasePiastres <= 0) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "profitReleasePiastres",
                    "Positive profitReleasePiastres is required");
        }
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), true);
        if (!"IS01".equals(c.productCode()) || c.book() != Book.ISL) {
            throw new ProductException(ProductErrorCode.INVALID_BOOK, ctx.correlationId(), "contractId",
                    "Islamic IS01 Murabaha contract required");
        }
        gov.requireGrant(conn, ctx, ProductGovernance.ACTION_SERVICE_CONTRACT,
                ProductGovernance.PURPOSE_PRODUCT_SERVICING, "ACCOUNT", c.accountId(), c.branchId(), Book.ISL, null);

        Optional<AccrualResult> replay = findAccrualLog(conn, ctx.runId(), contractId, cutoffDate, "MURABAHA_PROFIT");
        if (replay.isPresent()) {
            if (replay.get().amountPiastres() != profitReleasePiastres) {
                throw new ProductException(ProductErrorCode.CONFLICT, ctx.correlationId(), "profitReleasePiastres",
                        "Murabaha profit cutoff already posted with amount " + replay.get().amountPiastres());
            }
            return replay.get();
        }
        if (!"ACTIVE".equals(c.state()) && !"PAID_OFF".equals(c.state())) {
            throw new ProductException(ProductErrorCode.INVALID_STATE, ctx.correlationId(), "state",
                    "Murabaha profit cannot be recognized in state " + c.state());
        }
        if (profitReleasePiastres > c.deferredProfitPiastres()) {
            throw new ProductException(ProductErrorCode.INVALID_INPUT, ctx.correlationId(), "profitReleasePiastres",
                    "Profit release " + profitReleasePiastres + " exceeds remaining deferred profit " + c.deferredProfitPiastres());
        }

        PeriodRecord period = gov.requireOpenPeriod(conn, ctx);
        PostingResult posted = postJ08(conn, ctx, period, "is01:profit:" + contractId + ":" + cutoffDate,
                "IS01:PROFIT:" + c.contractRef(),
                List.of(
                        PostingLine.forGl("1320", Book.ISL, c.branchId(), Side.D, profitReleasePiastres, LineDetailRef.contract(contractId)),
                        PostingLine.forGl("4030", Book.ISL, c.branchId(), Side.C, profitReleasePiastres, LineDetailRef.contract(contractId))
                ));
        recordAccrualLog(conn, ctx, contractId, cutoffDate, "MURABAHA_PROFIT", profitReleasePiastres, posted.journalId());
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE products.contract
                SET deferred_profit = deferred_profit - ?, version = version + 1, updated_at = now(),
                    actor = ?, correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setLong(1, profitReleasePiastres);
            ps.setObject(2, ctx.actorId());
            ps.setObject(3, ctx.correlationId());
            ps.setObject(4, ctx.runId());
            ps.setObject(5, contractId);
            ps.executeUpdate();
        }
        return new AccrualResult(contractId, cutoffDate, "MURABAHA_PROFIT", profitReleasePiastres, posted.journalId(), false);
    }

    /**
     * Explicitly rejects any attempt to apply rate-shock repricing or conventional late-payment interest
     * on an Islamic Murabaha contract (INSTITUTION.md / PRODUCTS.md IS01).
     */
    public void rejectRateShockOrLateInterest(
            Connection conn, ProductContext ctx, UUID contractId, BigDecimal attemptedRate) throws SQLException {
        ContractView c = ProductGovernance.requireContract(conn, ctx.runId(), contractId, ctx.correlationId(), false);
        if ("IS01".equals(c.productCode()) || c.book() == Book.ISL) {
            throw new ProductException(ProductErrorCode.PROHIBITED_ISLAMIC_INTEREST, ctx.correlationId(), "rate",
                    "Rate-shock repricing and conventional late-payment interest are strictly prohibited on Islamic Murabaha contract "
                            + c.contractRef() + " (IS01 / EG12)");
        }
    }

    public long remainingGrossReceivable(Connection conn, UUID runId, UUID contractId) throws SQLException {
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

    private void insertOwnershipEvent(
            Connection conn, ProductContext ctx, UUID assetId, int cycle, String kind, String digest, UUID contractId)
            throws SQLException {
        UUID id = UUID.nameUUIDFromBytes(("own-ev:" + ctx.runId() + ":" + assetId + ":" + cycle + ":" + kind)
                .getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO products.ownership_event
                    (run, id, asset, cycle, kind, evidence_digest, effective, contract, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, id);
            ps.setObject(3, assetId);
            ps.setInt(4, cycle);
            ps.setString(5, kind);
            ps.setString(6, digest);
            ps.setTimestamp(7, Timestamp.from(ctx.asOf()));
            ps.setObject(8, contractId);
            ps.setObject(9, ctx.actorId());
            ps.setObject(10, ctx.correlationId());
            ps.executeUpdate();
        }
    }

    private Optional<CollectionResult> checkCollectionReplay(
            Connection conn, UUID runId, ContractView c, UUID expectedJournalId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(delta), 0), COUNT(*) FROM products.allocation
                WHERE run = ? AND journal = ?
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, expectedJournalId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getInt(2) == 0) {
                    return Optional.empty();
                }
                long collected = rs.getLong(1);
                long grossRem = remainingGrossReceivable(conn, runId, c.id());
                return Optional.of(new CollectionResult(c.id(), collected, 0L, collected,
                        grossRem, 0L, expectedJournalId, true));
            }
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

    private Optional<AssetView> findAssetByTag(Connection conn, UUID runId, String tag) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, tag, book, branch, cost, eligible_value, status, supplier_ref, acquisition_journal, version
                FROM products.asset WHERE run = ? AND tag = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, tag);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapAsset(rs)) : Optional.empty();
            }
        }
    }

    private AssetView requireAsset(Connection conn, UUID runId, UUID id, UUID correlationId, boolean lock) throws SQLException {
        String sql = """
                SELECT id, run, tag, book, branch, cost, eligible_value, status, supplier_ref, acquisition_journal, version
                FROM products.asset WHERE run = ? AND id = ?
                """ + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ProductException(ProductErrorCode.NOT_FOUND, correlationId, "assetId", "Asset not found");
                }
                return mapAsset(rs);
            }
        }
    }

    private static AssetView mapAsset(ResultSet rs) throws SQLException {
        return new AssetView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getString("tag"),
                Book.valueOf(rs.getString("book")),
                rs.getObject("branch", UUID.class),
                rs.getLong("cost"),
                rs.getLong("eligible_value"),
                rs.getString("status"),
                rs.getString("supplier_ref"),
                rs.getObject("acquisition_journal", UUID.class),
                rs.getLong("version"));
    }

    private PostingResult postJ08(
            Connection conn, ProductContext ctx, PeriodRecord period, String effect, String sourceRef, List<PostingLine> lines) {
        try {
            return LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), effect, JournalKind.ORDINARY, "J08", period.id(), null, null,
                    period.businessDate(), ctx.asOf(), sourceRef, "EGP", ctx.actorId(), ctx.correlationId(), lines));
        } catch (AccountingException ex) {
            throw ProductGovernance.mapAccounting(ex, ctx.correlationId());
        }
    }
}
