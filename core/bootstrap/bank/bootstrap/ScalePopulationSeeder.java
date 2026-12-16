package bank.bootstrap;

import bank.access.*;
import bank.accounting.*;
import bank.accounting.Book;
import bank.accounts.AccountPolicy;
import bank.payments.day.PaymentContext;
import bank.payments.day.PaymentModels.*;
import bank.payments.day.PaymentService;
import bank.payments.rails.CardService;
import bank.payments.rails.RailsModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Idempotent, restartable scaled population seeder for Milestone R1 (SCALE.md Workload Profiles).
 * Expands an existing InstitutionalSeeder run with configurable branches, employees, customer
 * subledgers (CONV/ISL split), CD01 debit cards, branch teller tills, and balanced J04 opening
 * funding without duplicating GL 3010 Paid-in Capital (exact 5B EGP invariant).
 */
public final class ScalePopulationSeeder {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final LocalDate START_DATE = LocalDate.of(2026, 1, 1);
    private static final Instant SEED_INSTANT = Instant.parse("2026-01-01T05:00:00Z");
    private static final Instant START_CLOCK = Instant.parse("2026-01-01T08:00:00Z");
    private static final long INITIAL_DEPOSIT_DEFAULT = 1_000_000L; // 10,000.00 EGP
    private static final long TILL_FLOAT_PIASTRES = 50_000_000L;   // 500,000.00 EGP per till
    private static final int FUNDING_BATCH_SIZE = 100;

    private record CustomerSeedRow(
            int index,
            UUID personId,
            UUID actorId,
            UUID accountId,
            UUID partyLinkId,
            UUID branchId,
            Book book,
            UUID templateId,
            String subject,
            String alias,
            String syntheticRef,
            String accountRef,
            String username,
            String password) {}

    private ScalePopulationSeeder() {}

    public static void main(String[] args) throws Exception {
        Path seedFile = null;
        Path scaleUsersFile = null;
        Path outFile = null;
        int branches = 5;
        int customers = 10_000;
        int employees = 200;
        long depositPiastres = INITIAL_DEPOSIT_DEFAULT;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--seed-file" -> seedFile = Path.of(args[++i]);
                case "--scale-users-file" -> scaleUsersFile = Path.of(args[++i]);
                case "--out-file" -> outFile = Path.of(args[++i]);
                case "--branches" -> branches = Integer.parseInt(args[++i]);
                case "--customers" -> customers = Integer.parseInt(args[++i]);
                case "--employees" -> employees = Integer.parseInt(args[++i]);
                case "--deposit-piastres" -> depositPiastres = Long.parseLong(args[++i]);
                case "--profile" -> {
                    String p = args[++i];
                    switch (p) {
                        case "smoke" -> { branches = 1; customers = 100; employees = 10; }
                        case "small" -> { branches = 5; customers = 10_000; employees = 200; }
                        case "medium" -> { branches = 50; customers = 500_000; employees = 2_000; }
                        default -> throw new IllegalArgumentException("Unsupported profile: " + p);
                    }
                }
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }
        if (seedFile == null || outFile == null || branches < 1 || customers < 1 || employees < 1 || depositPiastres <= 0) {
            System.err.println("Usage: ScalePopulationSeeder --seed-file <seed.json> --out-file <out.json> "
                    + "[--scale-users-file <users.json>] [--profile smoke|small] [--branches N --customers N --employees N]");
            System.exit(2);
        }

        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(requireEnv("BANK_DB_URL"));
        ds.setUser(requireEnv("BANK_DB_USER"));
        ds.setPassword(requireEnv("BANK_DB_PASSWORD"));
        ds.setReWriteBatchedInserts(true);

        seedPopulation(ds, seedFile, scaleUsersFile, outFile, branches, customers, employees, depositPiastres);
    }

    public static ObjectNode seedPopulation(
            javax.sql.DataSource ds,
            Path seedFile,
            Path scaleUsersFile,
            Path outFile,
            int targetBranches,
            int targetCustomers,
            int targetEmployees,
            long depositPiastres) throws Exception {
        JsonNode seed = MAPPER.readTree(seedFile.toFile());
        JsonNode scaleUsers = (scaleUsersFile != null && Files.isRegularFile(scaleUsersFile))
                ? MAPPER.readTree(scaleUsersFile.toFile())
                : MAPPER.createObjectNode();

        UUID runId = UUID.fromString(seed.path("runId").asText());
        UUID periodId = UUID.fromString(seed.path("periodId").asText());
        UUID branchA = UUID.fromString(seed.path("branchAId").asText());
        UUID branchB = UUID.fromString(seed.path("branchBId").asText());
        UUID branchC = UUID.fromString(seed.path("branchCId").asText());
        UUID issuerPerson = UUID.fromString(seed.path("grantIssuerPerson").asText());
        UUID grantReviewer = UUID.fromString(seed.path("grantReviewerPerson").asText());
        UUID tplAc01Conv = UUID.fromString(seed.path("templates").path("ac01Conv").asText());
        UUID tplAc01Isl = UUID.fromString(seed.path("templates").path("ac01Isl").asText());
        UUID staffOpsActor = UUID.fromString(seed.path("actors").path("staffOps").asText());
        UUID corr = deterministicUuid(runId, "scale:correlation");
        Instant eff = SEED_INSTANT.minusSeconds(3600);

        AccessService access = new AccessService(ds::getConnection);
        OrganizationService org = access.organization();
        UUID systemActorId;

        List<UUID> branchIds = new ArrayList<>();
        branchIds.add(branchA);
        if (targetBranches >= 2) branchIds.add(branchB);
        if (targetBranches >= 3) branchIds.add(branchC);

        List<JsonNode> kcCustomers = new ArrayList<>();
        scaleUsers.path("customers").forEach(kcCustomers::add);
        List<JsonNode> kcTellers = new ArrayList<>();
        scaleUsers.path("tellers").forEach(kcTellers::add);

        List<UUID> tellerActorIds = new ArrayList<>();
        List<UUID> tellerPersonIds = new ArrayList<>();

        // 1. Branches + Employees
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id FROM organization.actor WHERE run = ? AND kind = 'SYSTEM' LIMIT 1")) {
                    ps.setObject(1, runId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) throw new IllegalStateException("Missing SYSTEM actor in run " + runId);
                        systemActorId = (UUID) rs.getObject(1);
                    }
                }

                String[] regions = { "CAIRO", "ALEX", "GIZA", "DELTA", "UPPER_EG" };
                for (int b = 4; b <= targetBranches; b++) {
                    UUID brId = deterministicUuid(runId, "scale:branch:" + b);
                    String code = String.format("BR-%04d", b);
                    String region = regions[(b - 1) % regions.length];
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO organization.branch (run, id, code, region, parent, status)
                            VALUES (?, ?, ?, ?, ?, 'ACTIVE')
                            ON CONFLICT (run, code) DO NOTHING
                            """)) {
                        ps.setObject(1, runId);
                        ps.setObject(2, brId);
                        ps.setString(3, code);
                        ps.setString(4, region);
                        ps.setObject(5, branchA);
                        ps.executeUpdate();
                    }
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT id FROM organization.branch WHERE run = ? AND code = ?")) {
                        ps.setObject(1, runId);
                        ps.setString(2, code);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) brId = (UUID) rs.getObject(1);
                        }
                    }
                    branchIds.add(brId);
                }

                // Ensure staffOps can issue/activate cards and approve transfers on every added branch too
                UUID staffOpsPersonId;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT person FROM organization.actor WHERE run = ? AND id = ?")) {
                    ps.setObject(1, runId);
                    ps.setObject(2, staffOpsActor);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        staffOpsPersonId = (UUID) rs.getObject(1);
                    }
                }
                for (UUID br : branchIds) {
                    grantBranchIdempotent(access, conn, runId, staffOpsPersonId, "RELATIONSHIP_OFFICER",
                            AccountPolicy.ACTION_OPEN_ACCOUNT, AccountPolicy.PURPOSE_ACCOUNT_ONBOARDING, br, eff, issuerPerson, grantReviewer, corr);
                }

                try (PreparedStatement pIns = conn.prepareStatement("""
                        INSERT INTO organization.person (run, id, alias, status, synthetic_ref)
                        VALUES (?, ?, ?, 'ACTIVE', ?)
                        ON CONFLICT (run, synthetic_ref) DO NOTHING
                        """);
                     PreparedStatement aIns = conn.prepareStatement("""
                        INSERT INTO organization.actor (run, id, subject, person, kind, status)
                        VALUES (?, ?, ?, ?, 'HUMAN', 'ACTIVE')
                        ON CONFLICT (run, subject) DO NOTHING
                        """)) {
                    for (int e = 0; e < targetEmployees; e++) {
                        UUID pId = deterministicUuid(runId, "scale:emp-person:" + e);
                        UUID aId = deterministicUuid(runId, "scale:emp-actor:" + e);
                        String synRef = String.format("SYN-SEMP-%05d", e);
                        String alias = String.format("Staff Member S%05d", e);
                        String sub = e < kcTellers.size()
                                ? kcTellers.get(e).path("subject").asText()
                                : "scale:emp:" + runId + ":" + e;
                        pIns.setObject(1, runId);
                        pIns.setObject(2, pId);
                        pIns.setString(3, alias);
                        pIns.setString(4, synRef);
                        pIns.addBatch();

                        aIns.setObject(1, runId);
                        aIns.setObject(2, aId);
                        aIns.setString(3, sub);
                        aIns.setObject(4, pId);
                        aIns.addBatch();

                        if (e < kcTellers.size()) {
                            tellerPersonIds.add(pId);
                            tellerActorIds.add(aId);
                        }
                    }
                    pIns.executeBatch();
                    aIns.executeBatch();
                }

                // Grant teller permissions to active Keycloak tellers
                for (int t = 0; t < tellerPersonIds.size(); t++) {
                    UUID tp = tellerPersonIds.get(t);
                    UUID br = branchIds.get(t % branchIds.size());
                    for (String act : List.of("OPEN_CASH_UNIT", "VIEW_CASH_UNIT", "CASH_DEPOSIT", "CASH_WITHDRAWAL", "RECORD_CASH_COUNT")) {
                        grantBranchIdempotent(access, conn, runId, tp, "HEAD_TELLER", act, "BRANCH_CASH_OPERATIONS",
                                br, eff, issuerPerson, grantReviewer, corr);
                    }
                    grantInstIdempotent(access, conn, runId, tp, "HEAD_TELLER", "VIEW_ACCOUNT", "ACCOUNT_READ",
                            eff, issuerPerson, grantReviewer, corr);
                    grantInstIdempotent(access, conn, runId, tp, "HEAD_TELLER", "VIEW_INSTRUCTION", "PAYMENT_READ",
                            eff, issuerPerson, grantReviewer, corr);
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        // 2. Open and fund dedicated CONV & ISL tills per active teller from GL 1100 (NEVER 3010!)
        PaymentService payments = new PaymentService(ds, access);
        ArrayNode tillsJson = MAPPER.createArrayNode();
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try {
                for (int t = 0; t < tellerActorIds.size(); t++) {
                    UUID tActor = tellerActorIds.get(t);
                    UUID br = branchIds.get(t % branchIds.size());
                    JsonNode kcT = kcTellers.get(t);
                    for (Book bk : List.of(Book.CONV, Book.ISL)) {
                        String code = String.format("TILL-ST%03d-%s", t, bk.name());
                        UUID existingUnit = findCashUnitByCode(conn, runId, br, code, bk);
                        UUID unitId;
                        if (existingUnit == null) {
                            conn.commit();
                            unitId = payments.openCashUnit(
                                    PaymentContext.of(runId, tActor, START_CLOCK, "scale:open:" + code),
                                    new OpenCashUnitRequest(br, CashUnitKind.TILL, code, bk, tActor)).id();
                            conn.setAutoCommit(false);
                        } else {
                            unitId = existingUnit;
                        }
                        allocateCashFromSettlement(conn, runId, periodId, br, bk, "1020", unitId,
                                TILL_FLOAT_PIASTRES, "scale:cash:" + code, systemActorId, corr);
                        tillsJson.addObject()
                                .put("tillId", unitId.toString())
                                .put("code", code)
                                .put("branchId", br.toString())
                                .put("book", bk.name())
                                .put("custodianActorId", tActor.toString())
                                .put("username", kcT.path("username").asText())
                                .put("password", kcT.path("password").asText());
                    }
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        // 3. Batch-insert customers, actors, accounts (~70% CONV / ~30% ISL), party links, and positions
        List<CustomerSeedRow> allCustomers = new ArrayList<>(targetCustomers);
        for (int i = 0; i < targetCustomers; i++) {
            Book bk = (i % 10 < 7) ? Book.CONV : Book.ISL;
            UUID tplId = bk == Book.CONV ? tplAc01Conv : tplAc01Isl;
            UUID brId = branchIds.get(i % branchIds.size());
            boolean isKc = i < kcCustomers.size();
            String uname = isKc ? kcCustomers.get(i).path("username").asText() : "";
            String pass = isKc ? kcCustomers.get(i).path("password").asText() : "";
            String sub = isKc ? kcCustomers.get(i).path("subject").asText() : "scale:cust:" + runId + ":" + i;
            allCustomers.add(new CustomerSeedRow(
                    i,
                    deterministicUuid(runId, "scale:cust-person:" + i),
                    deterministicUuid(runId, "scale:cust-actor:" + i),
                    deterministicUuid(runId, "scale:cust-acct:" + i),
                    deterministicUuid(runId, "scale:cust-plink:" + i),
                    brId,
                    bk,
                    tplId,
                    sub,
                    String.format("Customer S%06d", i),
                    String.format("SYN-SCUST-%06d", i),
                    String.format("scust-%06d-%s", i, bk.name().toLowerCase()),
                    uname,
                    pass));
        }

        final int chunkSize = 1000;
        for (int offset = 0; offset < allCustomers.size(); offset += chunkSize) {
            List<CustomerSeedRow> slice = allCustomers.subList(offset, Math.min(offset + chunkSize, allCustomers.size()));
            try (Connection conn = ds.getConnection()) {
                conn.setAutoCommit(false);
                try {
                    try (PreparedStatement pPs = conn.prepareStatement("""
                            INSERT INTO organization.person (run, id, alias, status, synthetic_ref)
                            VALUES (?, ?, ?, 'ACTIVE', ?)
                            ON CONFLICT (run, synthetic_ref) DO NOTHING
                            """);
                         PreparedStatement aPs = conn.prepareStatement("""
                            INSERT INTO organization.actor (run, id, subject, person, kind, status)
                            VALUES (?, ?, ?, ?, 'HUMAN', 'ACTIVE')
                            ON CONFLICT (run, subject) DO NOTHING
                            """);
                         PreparedStatement accPs = conn.prepareStatement("""
                            INSERT INTO accounts.account
                                (run, id, reference, branch, book, currency, template, status, opened, closed, actor, correlation)
                            VALUES (?, ?, ?, ?, ?, 'EGP', ?, 'ACTIVE', ?, NULL, ?, ?)
                            ON CONFLICT (run, reference) DO NOTHING
                            """);
                         PreparedStatement plPs = conn.prepareStatement("""
                            INSERT INTO accounts.party_link
                                (run, id, account, person, company, capacity, effective, actor, correlation)
                            VALUES (?, ?, ?, ?, NULL, 'OWNER', ?, ?, ?)
                            ON CONFLICT DO NOTHING
                            """);
                         PreparedStatement posPs = conn.prepareStatement("""
                            INSERT INTO accounts.position
                                (run, account, book, currency, booked, reserved, overdraft_limit, overdraft_utilized, last_seq, actor, correlation)
                            VALUES (?, ?, ?, 'EGP', 0, 0, 0, 0, 0, ?, ?)
                            ON CONFLICT (run, account) DO NOTHING
                            """)) {
                        for (CustomerSeedRow c : slice) {
                            pPs.setObject(1, runId);
                            pPs.setObject(2, c.personId());
                            pPs.setString(3, c.alias());
                            pPs.setString(4, c.syntheticRef());
                            pPs.addBatch();

                            aPs.setObject(1, runId);
                            aPs.setObject(2, c.actorId());
                            aPs.setString(3, c.subject());
                            aPs.setObject(4, c.personId());
                            aPs.addBatch();

                            accPs.setObject(1, runId);
                            accPs.setObject(2, c.accountId());
                            accPs.setString(3, c.accountRef());
                            accPs.setObject(4, c.branchId());
                            accPs.setString(5, c.book().name());
                            accPs.setObject(6, c.templateId());
                            accPs.setDate(7, Date.valueOf(START_DATE));
                            accPs.setObject(8, systemActorId);
                            accPs.setObject(9, corr);
                            accPs.addBatch();

                            plPs.setObject(1, runId);
                            plPs.setObject(2, c.partyLinkId());
                            plPs.setObject(3, c.accountId());
                            plPs.setObject(4, c.personId());
                            plPs.setTimestamp(5, Timestamp.from(SEED_INSTANT));
                            plPs.setObject(6, systemActorId);
                            plPs.setObject(7, corr);
                            plPs.addBatch();

                            posPs.setObject(1, runId);
                            posPs.setObject(2, c.accountId());
                            posPs.setString(3, c.book().name());
                            posPs.setObject(4, systemActorId);
                            posPs.setObject(5, corr);
                            posPs.addBatch();
                        }
                        pPs.executeBatch();
                        aPs.executeBatch();
                        accPs.executeBatch();
                        plPs.executeBatch();
                        posPs.executeBatch();
                    }
                    conn.commit();
                } catch (Exception ex) {
                    conn.rollback();
                    throw ex;
                }
            }
        }

        // 4. Balanced J04 batch deposit funding grouped strictly by (branchId, book)
        Map<String, List<CustomerSeedRow>> byBranchBook = new LinkedHashMap<>();
        for (CustomerSeedRow c : allCustomers) {
            String key = c.branchId() + "|" + c.book().name();
            byBranchBook.computeIfAbsent(key, k -> new ArrayList<>()).add(c);
        }
        String evDigest = sha256Hex(("r1-scale-funding:" + runId + ":" + targetCustomers).getBytes(StandardCharsets.UTF_8));
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try {
                UUID fundEv = findOrCreateEvidence(conn, runId, "SETTLEMENT_FUNDING", "R1-SCALE-DEPS", evDigest, systemActorId, corr);
                int batchCounter = 0;
                for (Map.Entry<String, List<CustomerSeedRow>> entry : byBranchBook.entrySet()) {
                    List<CustomerSeedRow> bucket = entry.getValue();
                    for (int pos = 0; pos < bucket.size(); pos += FUNDING_BATCH_SIZE) {
                        List<CustomerSeedRow> sub = bucket.subList(pos, Math.min(pos + FUNDING_BATCH_SIZE, bucket.size()));
                        UUID brId = sub.get(0).branchId();
                        Book bk = sub.get(0).book();
                        List<PostingLine> lines = new ArrayList<>(sub.size() + 1);
                        long total = 0L;
                        for (CustomerSeedRow c : sub) {
                            lines.add(PostingLine.forAccount("2010", bk, brId, c.accountId(), Side.C, depositPiastres));
                            total += depositPiastres;
                        }
                        lines.add(PostingLine.forGl("1100", bk, brId, Side.D, total, LineDetailRef.evidence(fundEv)));
                        String effect = String.format("r1:fund:%s:%05d", bk.name(), batchCounter++);
                        LedgerService.post(conn, new PostingRequest(
                                runId, effect, JournalKind.ORDINARY, "J04", periodId, null, null,
                                START_DATE, START_CLOCK, "FUND:SCALE:" + batchCounter, "EGP", systemActorId, corr, lines));
                    }
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        // 5. Issue scoped grants + CD01 active debit cards for the active Keycloak customer cohort
        CardService cards = new CardService(access);
        ArrayNode activeCustJson = MAPPER.createArrayNode();
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            try {
                int activeLimit = Math.min(kcCustomers.size(), allCustomers.size());
                for (int i = 0; i < activeLimit; i++) {
                    CustomerSeedRow c = allCustomers.get(i);
                    grantAccountIdempotent(access, conn, runId, c.personId(), "INDIVIDUAL_CUSTOMER",
                            "VIEW_ACCOUNT", "ACCOUNT_READ", c.accountId(), null, null, eff, issuerPerson, grantReviewer, corr);
                    grantAccountIdempotent(access, conn, runId, c.personId(), "INDIVIDUAL_CUSTOMER",
                            "VIEW_INSTRUCTION", "PAYMENT_READ", c.accountId(), null, null, eff, issuerPerson, grantReviewer, corr);
                    grantAccountIdempotent(access, conn, runId, c.personId(), "INDIVIDUAL_CUSTOMER",
                            "SUBMIT_TRANSFER", "CUSTOMER_PAYMENTS", c.accountId(), 50_000_000L, null, eff, issuerPerson, grantReviewer, corr);
                    grantAccountIdempotent(access, conn, runId, c.personId(), "INDIVIDUAL_CUSTOMER",
                            "AUTHORIZE_CARD_HOLD", "PAYMENT_OPERATIONS", c.accountId(), 50_000_000L, null, eff, issuerPerson, grantReviewer, corr);
                    grantAccountIdempotent(access, conn, runId, c.personId(), "INDIVIDUAL_CUSTOMER",
                            "CAPTURE_CARD_HOLD", "PAYMENT_OPERATIONS", c.accountId(), 50_000_000L, null, eff, issuerPerson, grantReviewer, corr);
                    grantAccountIdempotent(access, conn, runId, c.personId(), "INDIVIDUAL_CUSTOMER",
                            "RELEASE_CARD_HOLD", "PAYMENT_OPERATIONS", c.accountId(), 50_000_000L, null, eff, issuerPerson, grantReviewer, corr);
                    grantAccountIdempotent(access, conn, runId, c.personId(), "INDIVIDUAL_CUSTOMER",
                            "SUBMIT_EXTERNAL_PAYMENT", "PAYMENT_OPERATIONS", c.accountId(), 50_000_000L, null, eff, issuerPerson, grantReviewer, corr);

                    String cardToken = String.format("SIM-CARD-SC-%06d", i);
                    RailsContext cardCtx = new RailsContext(runId, staffOpsActor, corr, "scale-card-" + i, "ORG-1", START_CLOCK);
                    CardInstrument card = cards.issueCard(conn, cardCtx, c.accountId(), CardKind.VIRTUAL_DEBIT,
                            cardToken, START_DATE.plusYears(2), 25_000_000L);
                    if (card.status() != CardStatus.ACTIVE) {
                        card = cards.activateCard(conn, cardCtx, card.id());
                    }

                    activeCustJson.addObject()
                            .put("index", c.index())
                            .put("username", c.username())
                            .put("password", c.password())
                            .put("personId", c.personId().toString())
                            .put("actorId", c.actorId().toString())
                            .put("accountId", c.accountId().toString())
                            .put("accountRef", c.accountRef())
                            .put("book", c.book().name())
                            .put("branchId", c.branchId().toString())
                            .put("cardId", card.id().toString())
                            .put("cardToken", cardToken);
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        // 6. Verify strict ledger & capital invariants before emitting manifest
        long gl3010Total = 0L;
        int unbalancedBuckets = 0;
        long totalBranchesDb;
        long totalAccountsDb;
        try (Connection conn = ds.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT COALESCE(SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE -l.amount END), 0)
                    FROM ledger.line l
                    JOIN ledger.gl_account g ON g.run = l.run AND g.id = l.gl AND g.book = l.book
                    WHERE l.run = ? AND g.code = '3010'
                    """)) {
                ps.setObject(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) gl3010Total = rs.getLong(1);
                }
            }
            if (gl3010Total != 500_000_000_000L) {
                throw new IllegalStateException("EG02 invariant violated: GL 3010 = " + gl3010Total);
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    SELECT COUNT(*) FROM (
                        SELECT l.book, l.branch,
                               SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE 0 END) AS d,
                               SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE 0 END) AS c
                        FROM ledger.line l WHERE l.run = ? GROUP BY l.book, l.branch
                        HAVING SUM(CASE WHEN l.side = 'D' THEN l.amount ELSE 0 END)
                            <> SUM(CASE WHEN l.side = 'C' THEN l.amount ELSE 0 END)
                    ) bad
                    """)) {
                ps.setObject(1, runId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) unbalancedBuckets = rs.getInt(1);
                }
            }
            if (unbalancedBuckets != 0) {
                throw new IllegalStateException("Unbalanced (book, branch) buckets detected: " + unbalancedBuckets);
            }
            totalBranchesDb = countRows(conn, "SELECT COUNT(*) FROM organization.branch WHERE run = ?", runId);
            totalAccountsDb = countRows(conn, "SELECT COUNT(*) FROM accounts.account WHERE run = ?", runId);
        }

        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("runId", runId.toString());
        manifest.put("periodId", periodId.toString());
        manifest.put("businessDate", START_DATE.toString());
        manifest.put("targetBranches", targetBranches);
        manifest.put("targetCustomers", targetCustomers);
        manifest.put("targetEmployees", targetEmployees);
        manifest.put("dbBranches", totalBranchesDb);
        manifest.put("dbAccounts", totalAccountsDb);
        manifest.put("gl3010CapitalPiastres", Long.toString(gl3010Total));
        manifest.put("unbalancedBuckets", unbalancedBuckets);
        manifest.set("branchIds", MAPPER.valueToTree(branchIds.stream().map(UUID::toString).toList()));
        manifest.set("tills", tillsJson);
        manifest.set("activeCustomers", activeCustJson);
        // Contention/hotspot account (hh02Conv or first non-kc customer) for single-balance race tests
        CustomerSeedRow passive = allCustomers.get(allCustomers.size() - 1);
        manifest.putObject("hotspotTarget")
                .put("branchId", branchIds.get(0).toString())
                .put("passiveAccountId", passive.accountId().toString())
                .put("passiveAccountRef", passive.accountRef());

        Files.createDirectories(outFile.toAbsolutePath().getParent());
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(outFile.toFile(), manifest);
        try {
            Files.setPosixFilePermissions(outFile, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {}

        System.out.println("SCALE_SEED_OK run=" + runId + " branches=" + totalBranchesDb
                + " accounts=" + totalAccountsDb + " activeKc=" + activeCustJson.size()
                + " gl3010=" + gl3010Total);
        return manifest;
    }

    private static long countRows(Connection conn, String sql, UUID runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static UUID findOrCreateEvidence(
            Connection conn, UUID runId, String kind, String extKey, String digest, UUID actor, UUID corr)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM ledger.evidence_item WHERE run = ? AND kind = ? AND external_key = ? AND version_no = 1")) {
            ps.setObject(1, runId);
            ps.setString(2, kind);
            ps.setString(3, extKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return (UUID) rs.getObject(1);
            }
        }
        return LedgerService.createEvidence(conn, runId, kind, extKey, 1, digest, "SIM", actor, corr);
    }

    private static UUID findCashUnitByCode(Connection conn, UUID runId, UUID branchId, String code, Book book)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM payments.cash_unit WHERE run = ? AND branch = ? AND code = ? AND book = ?")) {
            ps.setObject(1, runId);
            ps.setObject(2, branchId);
            ps.setString(3, code);
            ps.setString(4, book.name());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? (UUID) rs.getObject(1) : null;
            }
        }
    }

    private static void allocateCashFromSettlement(
            Connection conn, UUID runId, UUID periodId, UUID branchId, Book book,
            String cashGl, UUID cashUnitId, long amountPiastres, String effect,
            UUID actorId, UUID corr) throws SQLException {
        UUID evId = findOrCreateEvidence(conn, runId, "CASH_ALLOCATION", effect,
                sha256Hex(effect.getBytes(StandardCharsets.UTF_8)), actorId, corr);
        PostingResult res = LedgerService.post(conn, new PostingRequest(
                runId, effect, JournalKind.ORDINARY, "J01", periodId, null, null,
                START_DATE, START_CLOCK, "J01:CASH:" + effect, "EGP", actorId, corr,
                List.of(
                        PostingLine.forCashUnit(cashGl, book, branchId, cashUnitId, Side.D, amountPiastres),
                        PostingLine.forGl("1100", book, branchId, Side.C, amountPiastres, LineDetailRef.evidence(evId))
                )));
        if (!res.idempotentReplay()) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE payments.cash_unit
                    SET balance = balance + ?, version = version + 1, updated_at = now(), actor = ?, correlation = ?
                    WHERE run = ? AND id = ?
                    """)) {
                ps.setLong(1, amountPiastres);
                ps.setObject(2, actorId);
                ps.setObject(3, corr);
                ps.setObject(4, runId);
                ps.setObject(5, cashUnitId);
                ps.executeUpdate();
            }
        }
    }

    private static void grantInstIdempotent(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, Instant eff, UUID issuer, UUID reviewer, UUID corr)
            throws SQLException {
        UUID grantId = deterministicUuid(runId, "scale:grant:" + personId + ":" + action + ":" + purpose);
        if (grantExists(conn, runId, grantId)) return;
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, grantId, personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.INSTITUTION, null, null, null, null, null,
                false, null, eff, null, issuer, reviewer, corr, null));
    }

    private static void grantBranchIdempotent(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, UUID branchId, Instant eff, UUID issuer, UUID reviewer, UUID corr)
            throws SQLException {
        UUID grantId = deterministicUuid(runId, "scale:grant:" + personId + ":" + action + ":" + purpose + ":" + branchId);
        if (grantExists(conn, runId, grantId)) return;
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, grantId, personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.BRANCH, branchId, null, null, null, null,
                false, null, eff, null, issuer, reviewer, corr, null));
    }

    private static void grantAccountIdempotent(
            AccessService access, Connection conn, UUID runId, UUID personId,
            String role, String action, String purpose, UUID accountId,
            Long perTx, Long dailyCap, Instant eff, UUID issuer, UUID reviewer, UUID corr) throws SQLException {
        UUID grantId = deterministicUuid(runId, "scale:grant:" + personId + ":" + action + ":" + purpose + ":" + accountId);
        if (grantExists(conn, runId, grantId)) return;
        access.issueRoleGrant(conn, new RoleGrantSpec(
                runId, grantId, personId, role, action, purpose, AccessPolicy.POLICY_ORG_1,
                GrantEffect.ALLOW, ScopeKind.ACCOUNT, null, null, accountId, perTx, dailyCap,
                false, null, eff, null, issuer, reviewer, corr, null));
    }

    private static boolean grantExists(Connection conn, UUID runId, UUID grantId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM organization.role_grant WHERE run = ? AND id = ?")) {
            ps.setObject(1, runId);
            ps.setObject(2, grantId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static UUID deterministicUuid(UUID runId, String name) {
        return UUID.nameUUIDFromBytes((runId + ":" + name).getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String requireEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) throw new IllegalStateException("Missing env " + name);
        return val;
    }
}
