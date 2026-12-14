package bank.treasury;

import bank.access.AccessDenialCode;
import bank.access.AccessDeniedException;
import bank.access.AccessRequest;
import bank.access.AccessService;
import bank.access.ScopedPrincipal;
import bank.accounting.AccountingException;
import bank.accounting.Book;
import bank.accounting.JournalKind;
import bank.accounting.LedgerService;
import bank.accounting.LineDetailRef;
import bank.accounting.PeriodRecord;
import bank.accounting.PeriodService;
import bank.accounting.PostingLine;
import bank.accounting.PostingRequest;
import bank.accounting.PostingResult;
import bank.accounting.Side;
import bank.treasury.TreasuryModels.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Institutional Treasury and Collateral Service (J01 capital/funding, J10 interbank placements,
 * securities, secured borrowing, collateral lock/unlock, funding/yield accruals, and dual-book maturity ladder).
 */
public final class TreasuryService {

    public static final String ACTION_RECORD_CAPITAL = "SUBMIT_CAPITAL_CONTRIBUTION";
    public static final String ACTION_REGISTER_COLLATERAL = "SUBMIT_COLLATERAL_ASSET";
    public static final String ACTION_ORIGINATE_FUNDING = "SUBMIT_TREASURY_FUNDING";
    public static final String ACTION_APPROVE_FUNDING = "APPROVE_TREASURY_FUNDING";
    public static final String ACTION_REPAY_FUNDING = "POST_FUNDING_SETTLEMENT";
    public static final String ACTION_UNLOCK_COLLATERAL = "POST_COLLATERAL_RELEASE";
    public static final String ACTION_POST_TREASURY_ACCRUAL = "POST_TREASURY_ACCRUAL";
    public static final String ACTION_PLACE_FUNDS = "SUBMIT_TREASURY_PLACEMENT";
    public static final String ACTION_REDEEM_PLACEMENT = "POST_PLACEMENT_REDEMPTION";
    public static final String PURPOSE_TREASURY = "TREASURY_OPERATIONS";

    private static final List<String> LADDER_BUCKETS = List.of(
            "OVERNIGHT", "D2_7", "D8_30", "D31_90", "D91_365", "OVER_1Y");

    private final AccessService accessService;

    public TreasuryService(AccessService accessService) {
        this.accessService = Objects.requireNonNull(accessService, "accessService");
    }

    /**
     * Records institutional capital allocation via J01 (D 1100 -> C 3010/3020/3030).
     */
    public CapitalContributionView recordCapitalContribution(
            Connection conn,
            TreasuryContext ctx,
            UUID companyId,
            UUID branchId,
            Book book,
            String equityGl,
            String contributionRef,
            long amountPiastres) throws SQLException {
        Objects.requireNonNull(companyId, "companyId");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(book, "book");
        if (contributionRef == null || contributionRef.isBlank() || amountPiastres <= 0
                || (!"3010".equals(equityGl) && !"3020".equals(equityGl) && !"3030".equals(equityGl))) {
            throw new TreasuryException(TreasuryErrorCode.INVALID_INPUT, ctx.correlationId(), "contributionRef",
                    "Positive amount, valid contributionRef, and equity GL 3010/3020/3030 required");
        }

        authorize(conn, ctx, ACTION_RECORD_CAPITAL, "RUN", ctx.runId(), branchId, book, amountPiastres);
        PeriodRecord period = requireOpenPeriod(conn, ctx);

        Optional<CapitalContributionView> existing = findCapitalByRef(conn, ctx.runId(), contributionRef);
        if (existing.isPresent()) {
            CapitalContributionView c = existing.get();
            if (c.book() != book || !c.branchId().equals(branchId) || !c.equityGl().equals(equityGl)
                    || c.amountPiastres() != amountPiastres || !c.companyId().equals(companyId)) {
                throw new TreasuryException(TreasuryErrorCode.DUPLICATE_CONFLICT, ctx.correlationId(), "contributionRef",
                        "Capital contribution already exists with different economic parameters");
            }
            return c;
        }

        String digest = sha256Hex("cap|" + ctx.runId() + "|" + contributionRef + "|" + book.name() + "|" + equityGl + "|" + amountPiastres);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "CAPITAL_RESOLUTION", contributionRef, 1,
                digest, "TREASURY", ctx.actorId(), ctx.correlationId());

        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), "i1:j01:cap:" + contributionRef, JournalKind.ORDINARY, "J01",
                    period.id(), null, null, period.businessDate(), ctx.asOf(),
                    "J01:CAP:" + contributionRef, "EGP", ctx.actorId(), ctx.correlationId(),
                    List.of(
                            PostingLine.forGl("1100", book, branchId, Side.D, amountPiastres, LineDetailRef.evidence(evId)),
                            PostingLine.forGl(equityGl, book, branchId, Side.C, amountPiastres, LineDetailRef.evidence(evId))
                    )));
        } catch (AccountingException ex) {
            throw TreasuryException.mapAccounting(ex, ctx.correlationId());
        }

        UUID id = UUID.nameUUIDFromBytes(("cap-contrib:" + ctx.runId() + ":" + contributionRef).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.capital_contribution
                    (run, id, company, branch, book, equity_gl, amount, contribution_ref, value_date, journal, evidence, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (run, contribution_ref) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, id);
            ps.setObject(3, companyId);
            ps.setObject(4, branchId);
            ps.setString(5, book.name());
            ps.setString(6, equityGl);
            ps.setLong(7, amountPiastres);
            ps.setString(8, contributionRef);
            ps.setDate(9, Date.valueOf(period.businessDate()));
            ps.setObject(10, posted.journalId());
            ps.setObject(11, evId);
            ps.setObject(12, ctx.actorId());
            ps.setObject(13, ctx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw TreasuryException.fromSql(ex, ctx.correlationId(), "recordCapitalContribution");
        }
        return findCapitalByRef(conn, ctx.runId(), contributionRef).orElseThrow();
    }

    /**
     * Registers an eligible collateral asset in controls.collateral_asset (status AVAILABLE).
     */
    public CollateralAssetView registerCollateralAsset(
            Connection conn,
            TreasuryContext ctx,
            String assetRef,
            Book book,
            UUID branchId,
            CollateralKind kind,
            long faceValuePiastres,
            int haircutBps,
            LocalDate maturityDate) throws SQLException {
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(maturityDate, "maturityDate");
        if (assetRef == null || assetRef.isBlank() || faceValuePiastres <= 0 || haircutBps < 0 || haircutBps > 10000) {
            throw new TreasuryException(TreasuryErrorCode.INVALID_INPUT, ctx.correlationId(), "assetRef",
                    "assetRef, positive faceValue, and haircutBps in [0..10000] required");
        }
        if (book == Book.CONV && kind == CollateralKind.SUKUK) {
            throw new TreasuryException(TreasuryErrorCode.BOOK_INELIGIBLE, ctx.correlationId(), "kind",
                    "SUKUK collateral belongs strictly to ISL book");
        }
        if (book == Book.ISL && kind == CollateralKind.GOVERNMENT_SECURITY) {
            throw new TreasuryException(TreasuryErrorCode.BOOK_INELIGIBLE, ctx.correlationId(), "kind",
                    "Conventional government bond belongs strictly to CONV book");
        }

        authorize(conn, ctx, ACTION_REGISTER_COLLATERAL, "RUN", ctx.runId(), branchId, book, faceValuePiastres);
        long eligibleValue = BigDecimal.valueOf(faceValuePiastres)
                .multiply(BigDecimal.valueOf(10_000L - haircutBps))
                .divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.DOWN)
                .longValueExact();
        if (eligibleValue <= 0) {
            throw new TreasuryException(TreasuryErrorCode.INVALID_INPUT, ctx.correlationId(), "haircutBps",
                    "Haircut leaves zero eligible collateral value");
        }

        Optional<CollateralAssetView> existing = findCollateralAssetByRef(conn, ctx.runId(), assetRef);
        if (existing.isPresent()) {
            CollateralAssetView a = existing.get();
            if (a.book() != book || a.kind() != kind || a.faceValuePiastres() != faceValuePiastres
                    || a.haircutBps() != haircutBps || !a.maturityDate().equals(maturityDate)) {
                throw new TreasuryException(TreasuryErrorCode.DUPLICATE_CONFLICT, ctx.correlationId(), "assetRef",
                        "Collateral asset already exists with different parameters");
            }
            return a;
        }

        String digest = sha256Hex("coll-asset|" + ctx.runId() + "|" + assetRef + "|" + book.name() + "|" + kind.name()
                + "|" + faceValuePiastres + "|" + haircutBps + "|" + maturityDate);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "COLLATERAL_VALUATION", assetRef, 1,
                digest, "TREASURY", ctx.actorId(), ctx.correlationId());
        UUID id = UUID.nameUUIDFromBytes(("coll-asset:" + ctx.runId() + ":" + assetRef).getBytes(StandardCharsets.UTF_8));

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.collateral_asset
                    (run, id, asset_ref, book, branch, kind, face_value, eligible_value, haircut_bps,
                     maturity_date, status, evidence, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'AVAILABLE', ?, ?, ?)
                ON CONFLICT (run, asset_ref) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, id);
            ps.setString(3, assetRef);
            ps.setString(4, book.name());
            ps.setObject(5, branchId);
            ps.setString(6, kind.name());
            ps.setLong(7, faceValuePiastres);
            ps.setLong(8, eligibleValue);
            ps.setInt(9, haircutBps);
            ps.setDate(10, Date.valueOf(maturityDate));
            ps.setObject(11, evId);
            ps.setObject(12, ctx.actorId());
            ps.setObject(13, ctx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw TreasuryException.fromSql(ex, ctx.correlationId(), "registerCollateralAsset");
        }
        return findCollateralAssetByRef(conn, ctx.runId(), assetRef).orElseThrow();
    }

    /**
     * Executes dual-control secured/interbank borrowing via J10 (D 1100 -> C 2200).
     * Requires SECURED_BORROWING to lock sufficient AVAILABLE collateral in controls.collateral_pledge
     * and enforces Maker != Checker across all logins.
     */
    public TreasuryFundingView drawFunding(
            Connection conn,
            TreasuryContext makerCtx,
            TreasuryContext checkerCtx,
            String fundingRef,
            Book book,
            UUID branchId,
            FundingKind kind,
            String counterpartyRef,
            long principalPiastres,
            BigDecimal annualRate,
            LocalDate maturityDate,
            List<UUID> collateralAssetIds) throws SQLException {
        Objects.requireNonNull(checkerCtx, "checkerCtx");
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(maturityDate, "maturityDate");
        if (fundingRef == null || fundingRef.isBlank() || counterpartyRef == null || counterpartyRef.isBlank()
                || principalPiastres <= 0 || annualRate == null || annualRate.signum() < 0) {
            throw new TreasuryException(TreasuryErrorCode.INVALID_INPUT, makerCtx.correlationId(), "principalPiastres",
                    "fundingRef, counterpartyRef, positive principal, and nonnegative annualRate required");
        }
        if (book != Book.CONV) {
            throw new TreasuryException(TreasuryErrorCode.BOOK_INELIGIBLE, makerCtx.correlationId(), "book",
                    "Treasury interbank/secured borrowing (GL 2200) is strictly permitted in CONV book only (CHART.md)");
        }

        ScopedPrincipal maker = requireActiveHuman(conn, makerCtx);
        ScopedPrincipal checker = requireActiveHuman(conn, checkerCtx);
        if (maker.personId().equals(checker.personId())) {
            throw new TreasuryException(TreasuryErrorCode.CONFLICT_OF_INTEREST, makerCtx.correlationId(), "checker",
                    "Treasury funding maker and checker must be distinct natural persons across all logins");
        }
        authorize(conn, makerCtx, ACTION_ORIGINATE_FUNDING, "RUN", makerCtx.runId(), branchId, book, principalPiastres);
        authorize(conn, checkerCtx, ACTION_APPROVE_FUNDING, "RUN", checkerCtx.runId(), branchId, book, principalPiastres);

        PeriodRecord period = requireOpenPeriod(conn, makerCtx);
        if (maturityDate.isBefore(period.businessDate())) {
            throw new TreasuryException(TreasuryErrorCode.INVALID_INPUT, makerCtx.correlationId(), "maturityDate",
                    "Funding maturityDate cannot precede current business date");
        }

        Optional<TreasuryFundingView> existing = findFundingByRef(conn, makerCtx.runId(), fundingRef);
        if (existing.isPresent()) {
            TreasuryFundingView f = existing.get();
            if (f.book() != book || f.kind() != kind || f.principalPiastres() != principalPiastres
                    || f.annualRate().compareTo(annualRate) != 0 || !f.maturityDate().equals(maturityDate)) {
                throw new TreasuryException(TreasuryErrorCode.DUPLICATE_CONFLICT, makerCtx.correlationId(), "fundingRef",
                        "Treasury funding reference already exists with mismatched terms");
            }
            return f;
        }

        List<UUID> rawAssets = collateralAssetIds == null ? List.of() : List.copyOf(collateralAssetIds);
        if (rawAssets.stream().distinct().count() != rawAssets.size()) {
            throw new TreasuryException(TreasuryErrorCode.INVALID_INPUT, makerCtx.correlationId(), "collateralAssetIds",
                    "Duplicate collateral asset IDs are not permitted");
        }
        if (kind == FundingKind.SECURED_BORROWING && rawAssets.isEmpty()) {
            throw new TreasuryException(TreasuryErrorCode.INSUFFICIENT_COLLATERAL, makerCtx.correlationId(), "collateral",
                    "SECURED_BORROWING requires pledged eligible collateral");
        }

        List<UUID> assetsToLock = rawAssets.stream().sorted().toList();
        List<CollateralAssetView> lockedAssets = new ArrayList<>(assetsToLock.size());
        long totalEligibleCollateral = 0L;
        for (UUID assetId : assetsToLock) {
            CollateralAssetView asset = lockAvailableCollateralAsset(conn, makerCtx, assetId, book);
            lockedAssets.add(asset);
            totalEligibleCollateral += asset.eligibleValuePiastres();
        }
        if (kind == FundingKind.SECURED_BORROWING && totalEligibleCollateral < principalPiastres) {
            throw new TreasuryException(TreasuryErrorCode.INSUFFICIENT_COLLATERAL, makerCtx.correlationId(), "collateral",
                    "Eligible collateral (" + totalEligibleCollateral + ") is below secured borrowing (" + principalPiastres + ")");
        }

        String evDigest = sha256Hex("j10:fund|" + makerCtx.runId() + "|" + fundingRef + "|" + kind.name()
                + "|" + counterpartyRef + "|" + principalPiastres + "|" + annualRate.stripTrailingZeros() + "|" + maturityDate);
        UUID evId = LedgerService.createEvidence(conn, makerCtx.runId(), "TREASURY_FUNDING", fundingRef, 1,
                evDigest, "TREASURY", checkerCtx.actorId(), makerCtx.correlationId());

        String glCode = "2200";
        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    makerCtx.runId(), "i1:j10:fund:" + fundingRef, JournalKind.ORDINARY, "J10",
                    period.id(), null, null, period.businessDate(), makerCtx.asOf(),
                    "J10:FUND:" + fundingRef, "EGP", checkerCtx.actorId(), makerCtx.correlationId(),
                    List.of(
                            PostingLine.forGl("1100", book, branchId, Side.D, principalPiastres, LineDetailRef.evidence(evId)),
                            PostingLine.forGl(glCode, book, branchId, Side.C, principalPiastres, LineDetailRef.evidence(evId))
                    )));
        } catch (AccountingException ex) {
            throw TreasuryException.mapAccounting(ex, makerCtx.correlationId());
        }

        UUID fundingId = UUID.nameUUIDFromBytes(("treasury-funding:" + makerCtx.runId() + ":" + fundingRef).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.treasury_funding
                    (run, id, funding_ref, book, branch, kind, gl_code, counterparty_ref, principal, accrued_cost,
                     annual_rate, value_date, maturity_date, status, evidence, journal,
                     maker_actor, checker_actor, maker_person, checker_person, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (run, funding_ref) DO NOTHING
                """)) {
            ps.setObject(1, makerCtx.runId());
            ps.setObject(2, fundingId);
            ps.setString(3, fundingRef);
            ps.setString(4, book.name());
            ps.setObject(5, branchId);
            ps.setString(6, kind.name());
            ps.setString(7, glCode);
            ps.setString(8, counterpartyRef);
            ps.setLong(9, principalPiastres);
            ps.setBigDecimal(10, annualRate);
            ps.setDate(11, Date.valueOf(period.businessDate()));
            ps.setDate(12, Date.valueOf(maturityDate));
            ps.setObject(13, evId);
            ps.setObject(14, posted.journalId());
            ps.setObject(15, makerCtx.actorId());
            ps.setObject(16, checkerCtx.actorId());
            ps.setObject(17, maker.personId());
            ps.setObject(18, checker.personId());
            ps.setObject(19, makerCtx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw TreasuryException.fromSql(ex, makerCtx.correlationId(), "drawFunding.insert");
        }

        for (int i = 0; i < lockedAssets.size(); i++) {
            CollateralAssetView asset = lockedAssets.get(i);
            UUID assetId = asset.id();
            String pledgeRef = fundingRef + ":PLEDGE:" + (i + 1);
            UUID pledgeId = UUID.nameUUIDFromBytes(("pledge:" + makerCtx.runId() + ":" + pledgeRef).getBytes(StandardCharsets.UTF_8));
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO controls.collateral_pledge
                        (run, id, pledge_ref, contract, funding, asset, product_asset, eligible_value,
                         pledged, status, actor, correlation)
                    VALUES (?, ?, ?, NULL, ?, ?, NULL, ?, ?, 'PLEDGED', ?, ?)
                    """)) {
                ps.setObject(1, makerCtx.runId());
                ps.setObject(2, pledgeId);
                ps.setString(3, pledgeRef);
                ps.setObject(4, fundingId);
                ps.setObject(5, assetId);
                ps.setLong(6, asset.eligibleValuePiastres());
                ps.setTimestamp(7, Timestamp.from(makerCtx.asOf()));
                ps.setObject(8, checkerCtx.actorId());
                ps.setObject(9, makerCtx.correlationId());
                ps.executeUpdate();
            } catch (SQLException ex) {
                throw TreasuryException.fromSql(ex, makerCtx.correlationId(), "drawFunding.pledge");
            }
            try (PreparedStatement upd = conn.prepareStatement("""
                    UPDATE controls.collateral_asset
                    SET status = 'LOCKED', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                upd.setObject(1, checkerCtx.actorId());
                upd.setObject(2, makerCtx.correlationId());
                upd.setObject(3, makerCtx.runId());
                upd.setObject(4, assetId);
                upd.executeUpdate();
            } catch (SQLException ex) {
                throw TreasuryException.fromSql(ex, makerCtx.correlationId(), "drawFunding.lockAsset");
            }
        }

        return findFundingByRef(conn, makerCtx.runId(), fundingRef).orElseThrow();
    }

    /**
     * Explicitly attempts to unlock a collateral pledge.
     * Always throws COLLATERAL_STILL_ENCUMBERED if the linked funding is still ACTIVE or contract unsettled.
     */
    public CollateralPledgeView releaseCollateralPledge(
            Connection conn,
            TreasuryContext ctx,
            UUID pledgeId,
            UUID optionalSettlementJournalId) throws SQLException {
        Objects.requireNonNull(pledgeId, "pledgeId");
        authorize(conn, ctx, ACTION_UNLOCK_COLLATERAL, "RUN", ctx.runId(), null, null, null);

        CollateralPledgeView pledge = requirePledgeForUpdate(conn, ctx.runId(), pledgeId, ctx.correlationId());
        if ("RELEASED".equals(pledge.status())) {
            return pledge;
        }
        try (PreparedStatement upd = conn.prepareStatement("""
                UPDATE controls.collateral_pledge
                SET status = 'RELEASED', released = ?, release_journal = ?, release_actor = ?,
                    version = version + 1, updated_at = now(), correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            upd.setTimestamp(1, Timestamp.from(ctx.asOf()));
            upd.setObject(2, optionalSettlementJournalId);
            upd.setObject(3, ctx.actorId());
            upd.setObject(4, ctx.correlationId());
            upd.setObject(5, ctx.runId());
            upd.setObject(6, pledgeId);
            upd.executeUpdate();
        } catch (SQLException ex) {
            throw TreasuryException.fromSql(ex, ctx.correlationId(), "releaseCollateralPledge");
        }

        if (pledge.assetId() != null) {
            try (PreparedStatement updAsset = conn.prepareStatement("""
                    UPDATE controls.collateral_asset
                    SET status = 'AVAILABLE', version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                updAsset.setObject(1, ctx.actorId());
                updAsset.setObject(2, ctx.correlationId());
                updAsset.setObject(3, ctx.runId());
                updAsset.setObject(4, pledge.assetId());
                updAsset.executeUpdate();
            }
        }
        return requirePledgeForUpdate(conn, ctx.runId(), pledgeId, ctx.correlationId());
    }

    /**
     * Accrues ACTUAL/365 funding expense on an ACTIVE borrowing (J10: D 5020 -> C 2210).
     */
    public long accrueFundingCost(
            Connection conn,
            TreasuryContext ctx,
            UUID fundingId,
            String accrualRef,
            int days) throws SQLException {
        Objects.requireNonNull(fundingId, "fundingId");
        if (accrualRef == null || accrualRef.isBlank() || days <= 0) {
            throw new TreasuryException(TreasuryErrorCode.INVALID_INPUT, ctx.correlationId(), "days",
                    "accrualRef and positive days required");
        }
        TreasuryFundingView funding = requireFundingForUpdate(conn, ctx.runId(), fundingId, ctx.correlationId());
        authorize(conn, ctx, ACTION_POST_TREASURY_ACCRUAL, "RUN", ctx.runId(), funding.branchId(), funding.book(), null);
        if (!"ACTIVE".equals(funding.status())) {
            throw new TreasuryException(TreasuryErrorCode.FUNDING_NOT_ACTIVE, ctx.correlationId(), "status",
                    "Cannot accrue cost on REPAID funding");
        }
        PeriodRecord period = requireOpenPeriod(conn, ctx);
        long accrualPiastres = BigDecimal.valueOf(funding.principalPiastres())
                .multiply(funding.annualRate())
                .multiply(BigDecimal.valueOf(days))
                .divide(BigDecimal.valueOf(365L), 0, RoundingMode.HALF_UP)
                .longValueExact();
        if (accrualPiastres <= 0) {
            return 0L;
        }

        String digest = sha256Hex("j10:fund-accr|" + fundingId + "|" + accrualRef + "|" + days + "|" + accrualPiastres);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "FUNDING_ACCRUAL", funding.fundingRef() + ":" + accrualRef,
                1, digest, "TREASURY", ctx.actorId(), ctx.correlationId());

        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), "i1:j10:fund-accr:" + fundingId + ":" + accrualRef,
                    JournalKind.ORDINARY, "J10", period.id(), null, null,
                    period.businessDate(), ctx.asOf(), "J10:ACCR:" + funding.fundingRef(), "EGP",
                    ctx.actorId(), ctx.correlationId(),
                    List.of(
                            PostingLine.forGl("5020", funding.book(), funding.branchId(), Side.D, accrualPiastres, LineDetailRef.evidence(evId)),
                            PostingLine.forGl("2210", funding.book(), funding.branchId(), Side.C, accrualPiastres, LineDetailRef.evidence(evId))
                    )));
        } catch (AccountingException ex) {
            throw TreasuryException.mapAccounting(ex, ctx.correlationId());
        }

        if (!posted.idempotentReplay()) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE controls.treasury_funding
                    SET accrued_cost = accrued_cost + ?, version = version + 1, updated_at = now(), correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setLong(1, accrualPiastres);
                ps.setObject(2, ctx.correlationId());
                ps.setObject(3, ctx.runId());
                ps.setObject(4, fundingId);
                ps.executeUpdate();
            }
        }
        return accrualPiastres;
    }

    /**
     * Repays full principal and accrued cost of an ACTIVE borrowing (J10: D 2200 + D 2210 -> C 1100),
     * transitions funding to REPAID, and automatically unlocks every linked collateral pledge.
     */
    public TreasuryFundingView repayFunding(
            Connection conn,
            TreasuryContext ctx,
            UUID fundingId) throws SQLException {
        Objects.requireNonNull(fundingId, "fundingId");
        TreasuryFundingView funding = requireFundingForUpdate(conn, ctx.runId(), fundingId, ctx.correlationId());
        long totalPayoff = funding.principalPiastres() + funding.accruedCostPiastres();
        authorize(conn, ctx, ACTION_REPAY_FUNDING, "RUN", ctx.runId(), funding.branchId(), funding.book(), totalPayoff);

        if ("REPAID".equals(funding.status())) {
            return funding;
        }
        PeriodRecord period = requireOpenPeriod(conn, ctx);
        String digest = sha256Hex("j10:repay|" + fundingId + "|" + totalPayoff);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "TREASURY_PAYOFF", funding.fundingRef(), 1,
                digest, "TREASURY", ctx.actorId(), ctx.correlationId());

        List<PostingLine> lines = new ArrayList<>();
        lines.add(PostingLine.forGl(funding.glCode(), funding.book(), funding.branchId(), Side.D,
                funding.principalPiastres(), LineDetailRef.evidence(evId)));
        if (funding.accruedCostPiastres() > 0) {
            lines.add(PostingLine.forGl("2210", funding.book(), funding.branchId(), Side.D,
                    funding.accruedCostPiastres(), LineDetailRef.evidence(evId)));
        }
        lines.add(PostingLine.forGl("1100", funding.book(), funding.branchId(), Side.C,
                totalPayoff, LineDetailRef.evidence(evId)));

        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), "i1:j10:repay:" + fundingId,
                    JournalKind.ORDINARY, "J10", period.id(), null, null,
                    period.businessDate(), ctx.asOf(), "J10:REPAY:" + funding.fundingRef(), "EGP",
                    ctx.actorId(), ctx.correlationId(), lines));
        } catch (AccountingException ex) {
            throw TreasuryException.mapAccounting(ex, ctx.correlationId());
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.treasury_funding
                SET status = 'REPAID', accrued_cost = 0, repayment_journal = ?, version = version + 1,
                    updated_at = now(), correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, posted.journalId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, fundingId);
            ps.executeUpdate();
        }

        // Now unlock every pledged collateral row linked to this REPAID funding.
        List<UUID> pledgeIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id FROM controls.collateral_pledge
                WHERE run = ? AND funding = ? AND status = 'PLEDGED'
                ORDER BY pledge_ref ASC
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, fundingId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    pledgeIds.add(rs.getObject(1, UUID.class));
                }
            }
        }
        for (UUID pid : pledgeIds) {
            releaseCollateralPledge(conn, ctx, pid, posted.journalId());
        }
        return requireFundingForUpdate(conn, ctx.runId(), fundingId, ctx.correlationId());
    }

    /**
     * Originates a treasury placement or security purchase (J10: D 1130/1140/1150 -> C 1100 in CONV).
     */
    public TreasuryPlacementView originatePlacement(
            Connection conn,
            TreasuryContext ctx,
            String placementRef,
            Book book,
            UUID branchId,
            PlacementKind kind,
            String counterpartyRef,
            long principalPiastres,
            long faceValuePiastres,
            BigDecimal annualRate,
            LocalDate maturityDate) throws SQLException {
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(branchId, "branchId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(maturityDate, "maturityDate");
        if (placementRef == null || placementRef.isBlank() || counterpartyRef == null || counterpartyRef.isBlank()
                || principalPiastres <= 0 || faceValuePiastres <= 0 || annualRate == null || annualRate.signum() < 0) {
            throw new TreasuryException(TreasuryErrorCode.INVALID_INPUT, ctx.correlationId(), "principalPiastres",
                    "Valid placementRef, counterpartyRef, positive principal/faceValue and nonnegative rate required");
        }
        if (book != Book.CONV) {
            throw new TreasuryException(TreasuryErrorCode.BOOK_INELIGIBLE, ctx.correlationId(), "book",
                    "Conventional interbank placements/securities (1130/1140) are CONV only");
        }

        authorize(conn, ctx, ACTION_PLACE_FUNDS, "RUN", ctx.runId(), branchId, book, principalPiastres);
        PeriodRecord period = requireOpenPeriod(conn, ctx);
        if (maturityDate.isBefore(period.businessDate())) {
            throw new TreasuryException(TreasuryErrorCode.INVALID_INPUT, ctx.correlationId(), "maturityDate",
                    "Placement maturityDate cannot precede current business date");
        }

        Optional<TreasuryPlacementView> existing = findPlacementByRef(conn, ctx.runId(), placementRef);
        if (existing.isPresent()) {
            TreasuryPlacementView p = existing.get();
            if (p.kind() != kind || p.principalPiastres() != principalPiastres
                    || !p.maturityDate().equals(maturityDate)) {
                throw new TreasuryException(TreasuryErrorCode.DUPLICATE_CONFLICT, ctx.correlationId(), "placementRef",
                        "Placement already exists with different terms");
            }
            return p;
        }

        String glCode = switch (kind) {
            case INTERBANK_PLACEMENT -> "1130";
            case GOV_SECURITY, INVESTMENT_SECURITY -> "1140";
            case SUKUK_HOLDING -> throw new TreasuryException(TreasuryErrorCode.BOOK_INELIGIBLE, ctx.correlationId(), "kind",
                    "Use ISL book asset workflow for SUKUK_HOLDING");
        };

        String digest = sha256Hex("j10:place|" + ctx.runId() + "|" + placementRef + "|" + glCode + "|" + principalPiastres);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "TREASURY_PLACEMENT", placementRef, 1,
                digest, "TREASURY", ctx.actorId(), ctx.correlationId());
        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), "i1:j10:place:" + placementRef, JournalKind.ORDINARY, "J10",
                    period.id(), null, null, period.businessDate(), ctx.asOf(),
                    "J10:PLACE:" + placementRef, "EGP", ctx.actorId(), ctx.correlationId(),
                    List.of(
                            PostingLine.forGl(glCode, book, branchId, Side.D, principalPiastres, LineDetailRef.evidence(evId)),
                            PostingLine.forGl("1100", book, branchId, Side.C, principalPiastres, LineDetailRef.evidence(evId))
                    )));
        } catch (AccountingException ex) {
            throw TreasuryException.mapAccounting(ex, ctx.correlationId());
        }

        UUID placementId = UUID.nameUUIDFromBytes(("placement:" + ctx.runId() + ":" + placementRef).getBytes(StandardCharsets.UTF_8));
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO controls.treasury_placement
                    (run, id, placement_ref, book, branch, kind, gl_code, counterparty_ref, principal, face_value,
                     accrued_yield, annual_rate, value_date, maturity_date, status, evidence, journal, actor, correlation)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?)
                ON CONFLICT (run, placement_ref) DO NOTHING
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, placementId);
            ps.setString(3, placementRef);
            ps.setString(4, book.name());
            ps.setObject(5, branchId);
            ps.setString(6, kind.name());
            ps.setString(7, glCode);
            ps.setString(8, counterpartyRef);
            ps.setLong(9, principalPiastres);
            ps.setLong(10, faceValuePiastres);
            ps.setBigDecimal(11, annualRate);
            ps.setDate(12, Date.valueOf(period.businessDate()));
            ps.setDate(13, Date.valueOf(maturityDate));
            ps.setObject(14, evId);
            ps.setObject(15, posted.journalId());
            ps.setObject(16, ctx.actorId());
            ps.setObject(17, ctx.correlationId());
            ps.executeUpdate();
        } catch (SQLException ex) {
            throw TreasuryException.fromSql(ex, ctx.correlationId(), "originatePlacement");
        }
        return findPlacementByRef(conn, ctx.runId(), placementRef).orElseThrow();
    }

    /**
     * Accrues ACTUAL/365 yield on an ACTIVE treasury placement/security (J10: D 1150 -> C 4020).
     */
    public long accruePlacementYield(
            Connection conn,
            TreasuryContext ctx,
            UUID placementId,
            String accrualRef,
            int days) throws SQLException {
        Objects.requireNonNull(placementId, "placementId");
        if (accrualRef == null || accrualRef.isBlank() || days <= 0) {
            throw new TreasuryException(TreasuryErrorCode.INVALID_INPUT, ctx.correlationId(), "days",
                    "accrualRef and positive days required");
        }
        TreasuryPlacementView p = requirePlacementForUpdate(conn, ctx.runId(), placementId, ctx.correlationId());
        authorize(conn, ctx, ACTION_POST_TREASURY_ACCRUAL, "RUN", ctx.runId(), p.branchId(), p.book(), null);
        if (!"ACTIVE".equals(p.status())) {
            throw new TreasuryException(TreasuryErrorCode.PLACEMENT_NOT_ACTIVE, ctx.correlationId(), "status",
                    "Cannot accrue yield on REDEEMED placement");
        }
        PeriodRecord period = requireOpenPeriod(conn, ctx);
        long yieldPiastres = BigDecimal.valueOf(p.principalPiastres())
                .multiply(p.annualRate())
                .multiply(BigDecimal.valueOf(days))
                .divide(BigDecimal.valueOf(365L), 0, RoundingMode.HALF_UP)
                .longValueExact();
        if (yieldPiastres <= 0) {
            return 0L;
        }

        String digest = sha256Hex("j10:yield-accr|" + placementId + "|" + accrualRef + "|" + days + "|" + yieldPiastres);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "TREASURY_YIELD_ACCRUAL",
                p.placementRef() + ":" + accrualRef, 1, digest, "TREASURY", ctx.actorId(), ctx.correlationId());

        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), "i1:j10:yield-accr:" + placementId + ":" + accrualRef,
                    JournalKind.ORDINARY, "J10", period.id(), null, null,
                    period.businessDate(), ctx.asOf(), "J10:YIELD:" + p.placementRef(), "EGP",
                    ctx.actorId(), ctx.correlationId(),
                    List.of(
                            PostingLine.forGl("1150", p.book(), p.branchId(), Side.D, yieldPiastres, LineDetailRef.evidence(evId)),
                            PostingLine.forGl("4020", p.book(), p.branchId(), Side.C, yieldPiastres, LineDetailRef.evidence(evId))
                    )));
        } catch (AccountingException ex) {
            throw TreasuryException.mapAccounting(ex, ctx.correlationId());
        }

        if (!posted.idempotentReplay()) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE controls.treasury_placement
                    SET accrued_yield = accrued_yield + ?, version = version + 1, updated_at = now(), correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setLong(1, yieldPiastres);
                ps.setObject(2, ctx.correlationId());
                ps.setObject(3, ctx.runId());
                ps.setObject(4, placementId);
                ps.executeUpdate();
            }
        }
        return yieldPiastres;
    }

    /**
     * Redeems an ACTIVE treasury placement/security at par + accrued yield (J10: D 1100 -> C principalGl + C 1150).
     */
    public TreasuryPlacementView redeemPlacementAtPar(
            Connection conn,
            TreasuryContext ctx,
            UUID placementId) throws SQLException {
        Objects.requireNonNull(placementId, "placementId");
        TreasuryPlacementView p = requirePlacementForUpdate(conn, ctx.runId(), placementId, ctx.correlationId());
        authorize(conn, ctx, ACTION_REDEEM_PLACEMENT, "RUN", ctx.runId(), p.branchId(), p.book(),
                p.principalPiastres() + p.accruedYieldPiastres());
        if ("REDEEMED".equals(p.status())) {
            return p;
        }

        PeriodRecord period = requireOpenPeriod(conn, ctx);
        long totalCash = p.principalPiastres() + p.accruedYieldPiastres();
        String digest = sha256Hex("j10:redeem|" + placementId + "|" + totalCash);
        UUID evId = LedgerService.createEvidence(conn, ctx.runId(), "TREASURY_REDEMPTION", p.placementRef(), 1,
                digest, "TREASURY", ctx.actorId(), ctx.correlationId());

        List<PostingLine> lines = new ArrayList<>();
        lines.add(PostingLine.forGl("1100", p.book(), p.branchId(), Side.D, totalCash, LineDetailRef.evidence(evId)));
        lines.add(PostingLine.forGl(p.glCode(), p.book(), p.branchId(), Side.C, p.principalPiastres(), LineDetailRef.evidence(evId)));
        if (p.accruedYieldPiastres() > 0) {
            lines.add(PostingLine.forGl("1150", p.book(), p.branchId(), Side.C, p.accruedYieldPiastres(), LineDetailRef.evidence(evId)));
        }

        PostingResult posted;
        try {
            posted = LedgerService.post(conn, new PostingRequest(
                    ctx.runId(), "i1:j10:redeem:" + placementId, JournalKind.ORDINARY, "J10",
                    period.id(), null, null, period.businessDate(), ctx.asOf(),
                    "J10:REDEEM:" + p.placementRef(), "EGP", ctx.actorId(), ctx.correlationId(), lines));
        } catch (AccountingException ex) {
            throw TreasuryException.mapAccounting(ex, ctx.correlationId());
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE controls.treasury_placement
                SET status = 'REDEEMED', accrued_yield = 0, redemption_journal = ?, version = version + 1,
                    updated_at = now(), correlation = ?
                WHERE run = ? AND id = ?
                """)) {
            ps.setObject(1, posted.journalId());
            ps.setObject(2, ctx.correlationId());
            ps.setObject(3, ctx.runId());
            ps.setObject(4, placementId);
            ps.executeUpdate();
        }
        return requirePlacementForUpdate(conn, ctx.runId(), placementId, ctx.correlationId());
    }

    /**
     * Computes exact dual-book and consolidated contractual maturity ladder as of businessDate
     * exclusively from dated ledger journals and active product/treasury contracts (never mutable balances).
     */
    public TreasuryMaturityLadder computeMaturityLadder(Connection conn, UUID runId, LocalDate asOfDate)
            throws SQLException {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(asOfDate, "asOfDate");

        Map<String, long[]> bucketsByBookAndBucket = new LinkedHashMap<>();
        for (String bk : List.of("CONV", "ISL", "CONSOLIDATED")) {
            for (String b : LADDER_BUCKETS) {
                bucketsByBookAndBucket.put(bk + ":" + b, new long[] {0L, 0L});
            }
        }

        // 1. Liquid cash (1010, 1020, 1030, 1100, 1110) through asOfDate -> OVERNIGHT inflows.
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT l.book,
                       COALESCE(SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE -l.amount END), 0) AS net_amt
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                WHERE l.run = ? AND p.business_date <= ?
                  AND g.code IN ('1010', '1020', '1030', '1100', '1110')
                GROUP BY l.book
                """)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(asOfDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long net = rs.getLong("net_amt");
                    if (net > 0) {
                        addFlow(bucketsByBookAndBucket, rs.getString("book"), "OVERNIGHT", net, 0L);
                    }
                }
            }
        }

        // 2. Customer demand liabilities (2010) through asOfDate -> OVERNIGHT outflows.
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT l.book,
                       COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE -l.amount END), 0) AS net_amt
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                JOIN ledger.journal j ON j.run = l.run AND j.id = l.journal
                JOIN ledger.period p ON p.run = j.run AND p.id = j.period
                WHERE l.run = ? AND p.business_date <= ?
                  AND g.code IN ('2010', '2110', '2310')
                GROUP BY l.book
                """)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(asOfDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long net = rs.getLong("net_amt");
                    if (net > 0) {
                        addFlow(bucketsByBookAndBucket, rs.getString("book"), "OVERNIGHT", 0L, net);
                    }
                }
            }
        }

        // 3. Active treasury placements -> contractual maturity inflows.
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT book, principal + accrued_yield AS amt, maturity_date
                FROM controls.treasury_placement
                WHERE run = ? AND status = 'ACTIVE' AND value_date <= ?
                """)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(asOfDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String bucket = classifyBucket(asOfDate, rs.getDate("maturity_date").toLocalDate());
                    addFlow(bucketsByBookAndBucket, rs.getString("book"), bucket, rs.getLong("amt"), 0L);
                }
            }
        }

        // 4. Active treasury borrowings -> contractual maturity outflows.
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT book, principal + accrued_cost AS amt, maturity_date
                FROM controls.treasury_funding
                WHERE run = ? AND status = 'ACTIVE' AND value_date <= ?
                """)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(asOfDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String bucket = classifyBucket(asOfDate, rs.getDate("maturity_date").toLocalDate());
                    addFlow(bucketsByBookAndBucket, rs.getString("book"), bucket, 0L, rs.getLong("amt"));
                }
            }
        }

        // 5. Active credit/deposit installments and contracts from products.* (inflows from loans/Murabaha, outflows from term deposits).
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT c.book, c.product_code, i.due,
                       (i.principal - i.paid_principal) + (i.income - i.paid_income) AS remaining
                FROM products.installment i
                JOIN products.contract c ON c.run = i.run AND c.id = i.contract
                WHERE c.run = ? AND c.starts <= ?
                  AND c.state = 'ACTIVE'
                  AND i.status IN ('SCHEDULED', 'PARTIAL', 'OVERDUE')
                """)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(asOfDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long rem = rs.getLong("remaining");
                    if (rem <= 0) {
                        continue;
                    }
                    String bucket = classifyBucket(asOfDate, rs.getDate("due").toLocalDate());
                    String code = rs.getString("product_code");
                    if ("AC04".equals(code) || "AC03".equals(code)) {
                        addFlow(bucketsByBookAndBucket, rs.getString("book"), bucket, 0L, rem);
                    } else {
                        addFlow(bucketsByBookAndBucket, rs.getString("book"), bucket, rem, 0L);
                    }
                }
            }
        }

        // Also capture AC04 term deposits without installments directly from products.contract.ends.
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT c.book, c.principal, c.accrued_income, COALESCE(c.ends, c.starts) AS mat_date
                FROM products.contract c
                WHERE c.run = ? AND c.starts <= ? AND c.state = 'ACTIVE' AND c.product_code = 'AC04'
                  AND NOT EXISTS (
                      SELECT 1 FROM products.installment i WHERE i.run = c.run AND i.contract = c.id
                  )
                """)) {
            ps.setObject(1, runId);
            ps.setDate(2, Date.valueOf(asOfDate));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long amt = rs.getLong("principal") + rs.getLong("accrued_income");
                    String bucket = classifyBucket(asOfDate, rs.getDate("mat_date").toLocalDate());
                    addFlow(bucketsByBookAndBucket, rs.getString("book"), bucket, 0L, amt);
                }
            }
        }

        List<MaturityLadderBucket> result = new ArrayList<>();
        for (String bk : List.of("CONV", "ISL", "CONSOLIDATED")) {
            long cumulative = 0L;
            Book bookEnum = "CONSOLIDATED".equals(bk) ? null : Book.valueOf(bk);
            for (String b : LADDER_BUCKETS) {
                long[] pair = bucketsByBookAndBucket.get(bk + ":" + b);
                long net = pair[0] - pair[1];
                cumulative += net;
                result.add(new MaturityLadderBucket(bookEnum, bk, b, pair[0], pair[1], net, cumulative));
            }
        }
        return new TreasuryMaturityLadder(runId, asOfDate, List.copyOf(result));
    }

    public static String classifyBucket(LocalDate asOfDate, LocalDate dueOrMaturityDate) {
        long days = ChronoUnit.DAYS.between(asOfDate, dueOrMaturityDate);
        if (days <= 1) {
            return "OVERNIGHT";
        }
        if (days <= 7) {
            return "D2_7";
        }
        if (days <= 30) {
            return "D8_30";
        }
        if (days <= 90) {
            return "D31_90";
        }
        if (days <= 365) {
            return "D91_365";
        }
        return "OVER_1Y";
    }

    public static long totalPaidUpCapitalPiastres(Connection conn, UUID runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE -l.amount END), 0)
                FROM ledger.line l
                JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                WHERE l.run = ? AND g.code = '3010'
                """)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static void addFlow(Map<String, long[]> map, String book, String bucket, long inflow, long outflow) {
        long[] bookEntry = map.get(book + ":" + bucket);
        if (bookEntry != null) {
            bookEntry[0] += inflow;
            bookEntry[1] += outflow;
        }
        long[] consEntry = map.get("CONSOLIDATED:" + bucket);
        if (consEntry != null) {
            consEntry[0] += inflow;
            consEntry[1] += outflow;
        }
    }

    private void authorize(
            Connection conn,
            TreasuryContext ctx,
            String action,
            String resourceType,
            UUID resourceId,
            UUID branchId,
            Book book,
            Long amountPiastres) throws SQLException {
        try {
            accessService.requireCommandAuthority(conn, AccessRequest.of(
                    ctx.runId(), ctx.actorId(), action, PURPOSE_TREASURY, ctx.policy(),
                    resourceType, resourceId, branchId,
                    book == null ? null : bank.access.Book.valueOf(book.name()),
                    amountPiastres, ctx.asOf(),
                    ctx.correlationId(), false));
        } catch (AccessDeniedException ex) {
            throw TreasuryException.mapAccess(ex, ctx.correlationId());
        }
    }

    private ScopedPrincipal requireActiveHuman(Connection conn, TreasuryContext ctx) throws SQLException {
        Optional<ScopedPrincipal> opt = accessService.organization().resolveActorById(conn, ctx.runId(), ctx.actorId(), null);
        if (opt.isEmpty() || !opt.get().isActive() || opt.get().personId() == null) {
            throw new TreasuryException(TreasuryErrorCode.UNAUTHORIZED, ctx.correlationId(), "actorId",
                    "Active human actor with valid person identity required");
        }
        return opt.get();
    }

    private PeriodRecord requireOpenPeriod(Connection conn, TreasuryContext ctx) {
        return PeriodService.getOpenPeriod(conn, ctx.runId())
                .orElseThrow(() -> new TreasuryException(TreasuryErrorCode.PERIOD_NOT_OPEN, ctx.correlationId(),
                        "period", "No open accounting period in run " + ctx.runId()));
    }

    private CollateralAssetView lockAvailableCollateralAsset(
            Connection conn, TreasuryContext ctx, UUID assetId, Book book) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, asset_ref, book, branch, kind, face_value, eligible_value, haircut_bps,
                       maturity_date, status, evidence, version
                FROM controls.collateral_asset
                WHERE run = ? AND id = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, ctx.runId());
            ps.setObject(2, assetId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new TreasuryException(TreasuryErrorCode.NOT_FOUND, ctx.correlationId(), "collateralAssetId",
                            "Collateral asset not found: " + assetId);
                }
                CollateralAssetView asset = mapCollateralAsset(rs);
                if (asset.book() != book) {
                    throw new TreasuryException(TreasuryErrorCode.BOOK_INELIGIBLE, ctx.correlationId(), "book",
                            "Collateral asset book " + asset.book() + " does not match funding book " + book);
                }
                if (!"AVAILABLE".equals(asset.status())) {
                    throw new TreasuryException(TreasuryErrorCode.ASSET_NOT_AVAILABLE, ctx.correlationId(), "status",
                            "Collateral asset " + asset.assetRef() + " is not AVAILABLE (status=" + asset.status() + ")");
                }
                return asset;
            }
        }
    }

    private Optional<CapitalContributionView> findCapitalByRef(Connection conn, UUID runId, String ref) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, company, branch, book, equity_gl, amount, contribution_ref, value_date, journal, evidence
                FROM controls.capital_contribution
                WHERE run = ? AND contribution_ref = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, ref);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new CapitalContributionView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("run", UUID.class),
                        rs.getObject("company", UUID.class),
                        rs.getObject("branch", UUID.class),
                        Book.valueOf(rs.getString("book")),
                        rs.getString("equity_gl"),
                        rs.getLong("amount"),
                        rs.getString("contribution_ref"),
                        rs.getDate("value_date").toLocalDate(),
                        rs.getObject("journal", UUID.class),
                        rs.getObject("evidence", UUID.class)));
            }
        }
    }

    private Optional<CollateralAssetView> findCollateralAssetByRef(Connection conn, UUID runId, String ref) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, asset_ref, book, branch, kind, face_value, eligible_value, haircut_bps,
                       maturity_date, status, evidence, version
                FROM controls.collateral_asset
                WHERE run = ? AND asset_ref = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, ref);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapCollateralAsset(rs)) : Optional.empty();
            }
        }
    }

    private Optional<TreasuryFundingView> findFundingByRef(Connection conn, UUID runId, String ref) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, funding_ref, book, branch, kind, gl_code, counterparty_ref, principal, accrued_cost,
                       annual_rate, value_date, maturity_date, status, journal, repayment_journal, version
                FROM controls.treasury_funding
                WHERE run = ? AND funding_ref = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, ref);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapFunding(rs)) : Optional.empty();
            }
        }
    }

    private TreasuryFundingView requireFundingForUpdate(Connection conn, UUID runId, UUID fundingId, UUID corr)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, funding_ref, book, branch, kind, gl_code, counterparty_ref, principal, accrued_cost,
                       annual_rate, value_date, maturity_date, status, journal, repayment_journal, version
                FROM controls.treasury_funding
                WHERE run = ? AND id = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, fundingId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new TreasuryException(TreasuryErrorCode.NOT_FOUND, corr, "fundingId",
                            "Treasury funding not found: " + fundingId);
                }
                return mapFunding(rs);
            }
        }
    }

    private CollateralPledgeView requirePledgeForUpdate(Connection conn, UUID runId, UUID pledgeId, UUID corr)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, pledge_ref, contract, funding, asset, product_asset, eligible_value,
                       pledged, released, release_journal, status, version
                FROM controls.collateral_pledge
                WHERE run = ? AND id = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, pledgeId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new TreasuryException(TreasuryErrorCode.NOT_FOUND, corr, "pledgeId",
                            "Collateral pledge not found: " + pledgeId);
                }
                Timestamp relTs = rs.getTimestamp("released");
                return new CollateralPledgeView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("run", UUID.class),
                        rs.getString("pledge_ref"),
                        rs.getObject("contract", UUID.class),
                        rs.getObject("funding", UUID.class),
                        rs.getObject("asset", UUID.class),
                        rs.getObject("product_asset", UUID.class),
                        rs.getLong("eligible_value"),
                        rs.getTimestamp("pledged").toInstant(),
                        relTs != null ? relTs.toInstant() : null,
                        rs.getObject("release_journal", UUID.class),
                        rs.getString("status"),
                        rs.getLong("version"));
            }
        }
    }

    private Optional<TreasuryPlacementView> findPlacementByRef(Connection conn, UUID runId, String ref)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, placement_ref, book, branch, kind, gl_code, counterparty_ref, principal, face_value,
                       accrued_yield, annual_rate, value_date, maturity_date, status, journal, redemption_journal, version
                FROM controls.treasury_placement
                WHERE run = ? AND placement_ref = ?
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, ref);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapPlacement(rs)) : Optional.empty();
            }
        }
    }

    private TreasuryPlacementView requirePlacementForUpdate(Connection conn, UUID runId, UUID placementId, UUID corr)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, run, placement_ref, book, branch, kind, gl_code, counterparty_ref, principal, face_value,
                       accrued_yield, annual_rate, value_date, maturity_date, status, journal, redemption_journal, version
                FROM controls.treasury_placement
                WHERE run = ? AND id = ?
                FOR UPDATE
                """)) {
            ps.setObject(1, runId);
            ps.setObject(2, placementId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new TreasuryException(TreasuryErrorCode.NOT_FOUND, corr, "placementId",
                            "Treasury placement not found: " + placementId);
                }
                return mapPlacement(rs);
            }
        }
    }

    private static CollateralAssetView mapCollateralAsset(ResultSet rs) throws SQLException {
        return new CollateralAssetView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getString("asset_ref"),
                Book.valueOf(rs.getString("book")),
                rs.getObject("branch", UUID.class),
                CollateralKind.valueOf(rs.getString("kind")),
                rs.getLong("face_value"),
                rs.getLong("eligible_value"),
                rs.getInt("haircut_bps"),
                rs.getDate("maturity_date").toLocalDate(),
                rs.getString("status"),
                rs.getObject("evidence", UUID.class),
                rs.getLong("version"));
    }

    private static TreasuryFundingView mapFunding(ResultSet rs) throws SQLException {
        return new TreasuryFundingView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getString("funding_ref"),
                Book.valueOf(rs.getString("book")),
                rs.getObject("branch", UUID.class),
                FundingKind.valueOf(rs.getString("kind")),
                rs.getString("gl_code"),
                rs.getString("counterparty_ref"),
                rs.getLong("principal"),
                rs.getLong("accrued_cost"),
                rs.getBigDecimal("annual_rate"),
                rs.getDate("value_date").toLocalDate(),
                rs.getDate("maturity_date").toLocalDate(),
                rs.getString("status"),
                rs.getObject("journal", UUID.class),
                rs.getObject("repayment_journal", UUID.class),
                rs.getLong("version"));
    }

    private static TreasuryPlacementView mapPlacement(ResultSet rs) throws SQLException {
        return new TreasuryPlacementView(
                rs.getObject("id", UUID.class),
                rs.getObject("run", UUID.class),
                rs.getString("placement_ref"),
                Book.valueOf(rs.getString("book")),
                rs.getObject("branch", UUID.class),
                PlacementKind.valueOf(rs.getString("kind")),
                rs.getString("gl_code"),
                rs.getString("counterparty_ref"),
                rs.getLong("principal"),
                rs.getLong("face_value"),
                rs.getLong("accrued_yield"),
                rs.getBigDecimal("annual_rate"),
                rs.getDate("value_date").toLocalDate(),
                rs.getDate("maturity_date").toLocalDate(),
                rs.getString("status"),
                rs.getObject("journal", UUID.class),
                rs.getObject("redemption_journal", UUID.class),
                rs.getLong("version"));
    }

    public static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
