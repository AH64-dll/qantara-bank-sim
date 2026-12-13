package bank.access;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Transaction-participating PostgreSQL JDBC repository for organization.* and controls.case_record.
 * All methods require a caller-supplied Connection and enforce run-scoped isolation.
 */
public final class OrganizationService {

    private static final ZoneId CAIRO_ZONE = ZoneId.of("Africa/Cairo");

    record OverlappingGrantAction(String role, String action, String purpose) {}

    record OverlappingAuthority(
            Set<String> roles,
            List<OverlappingGrantAction> grantActions,
            boolean hasOverlappingMandate) {}

    public UUID createPerson(
            Connection conn,
            UUID runId,
            UUID personId,
            String alias,
            String status,
            String syntheticRef) throws SQLException {
        String sql = """
                INSERT INTO organization.person (run, id, alias, status, synthetic_ref)
                VALUES (?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, personId);
            ps.setString(3, alias);
            ps.setString(4, status);
            ps.setString(5, syntheticRef);
            ps.executeUpdate();
            return personId;
        }
    }

    public void updatePersonStatus(Connection conn, UUID runId, UUID personId, String status)
            throws SQLException {
        String sql = """
                UPDATE organization.person
                SET status = ?, version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status);
            ps.setObject(2, runId);
            ps.setObject(3, personId);
            if (ps.executeUpdate() != 1) {
                throw new IllegalArgumentException("Person not found in run: " + personId);
            }
        }
    }

    public UUID createActor(
            Connection conn,
            UUID runId,
            UUID actorId,
            String subject,
            UUID personId,
            ActorKind kind,
            String status) throws SQLException {
        String sql = """
                INSERT INTO organization.actor (run, id, subject, person, kind, status)
                VALUES (?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, actorId);
            ps.setString(3, subject);
            if (personId != null) {
                ps.setObject(4, personId);
            } else {
                ps.setNull(4, Types.OTHER);
            }
            ps.setString(5, kind.name());
            ps.setString(6, status);
            ps.executeUpdate();
            return actorId;
        }
    }

    public void updateActorStatus(Connection conn, UUID runId, UUID actorId, String status)
            throws SQLException {
        String sql = """
                UPDATE organization.actor
                SET status = ?, version = version + 1, updated_at = now()
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, status);
            ps.setObject(2, runId);
            ps.setObject(3, actorId);
            if (ps.executeUpdate() != 1) {
                throw new IllegalArgumentException("Actor not found in run: " + actorId);
            }
        }
    }

    public Optional<ScopedPrincipal> resolveActorBySubject(
            Connection conn, UUID runId, String subject, String sessionId) throws SQLException {
        String sql = """
                SELECT a.run, a.id, a.subject, a.person, a.kind, a.status, p.status
                FROM organization.actor a
                LEFT JOIN organization.person p ON p.run = a.run AND p.id = a.person
                WHERE a.run = ? AND a.subject = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setString(2, subject);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapPrincipal(rs, sessionId));
            }
        }
    }

    public Optional<ScopedPrincipal> resolveActorById(
            Connection conn, UUID runId, UUID actorId, String sessionId) throws SQLException {
        String sql = """
                SELECT a.run, a.id, a.subject, a.person, a.kind, a.status, p.status
                FROM organization.actor a
                LEFT JOIN organization.person p ON p.run = a.run AND p.id = a.person
                WHERE a.run = ? AND a.id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, actorId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapPrincipal(rs, sessionId));
            }
        }
    }

    public UUID createBranch(
            Connection conn,
            UUID runId,
            UUID branchId,
            String code,
            String region,
            UUID parentBranchId,
            String status) throws SQLException {
        String sql = """
                INSERT INTO organization.branch (run, id, code, region, parent, status)
                VALUES (?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, branchId);
            ps.setString(3, code);
            ps.setString(4, region);
            if (parentBranchId != null) {
                ps.setObject(5, parentBranchId);
            } else {
                ps.setNull(5, Types.OTHER);
            }
            ps.setString(6, status);
            ps.executeUpdate();
            return branchId;
        }
    }

    public UUID createCompany(
            Connection conn,
            UUID runId,
            UUID companyId,
            String registryRef,
            String name,
            String status) throws SQLException {
        String sql = """
                INSERT INTO organization.company (run, id, registry_ref, name, status)
                VALUES (?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, companyId);
            ps.setString(3, registryRef);
            ps.setString(4, name);
            ps.setString(5, status);
            ps.executeUpdate();
            return companyId;
        }
    }

    public UUID recordPersonOwnership(
            Connection conn,
            UUID runId,
            UUID ownershipId,
            UUID companyId,
            UUID ownerPersonId,
            BigDecimal share,
            LocalDate effective,
            LocalDate until) throws SQLException {
        String sql = """
                INSERT INTO organization.ownership (run, id, company, owner, parent, share, effective, until)
                VALUES (?, ?, ?, ?, NULL, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, ownershipId);
            ps.setObject(3, companyId);
            ps.setObject(4, ownerPersonId);
            ps.setBigDecimal(5, share);
            ps.setDate(6, Date.valueOf(effective));
            if (until != null) {
                ps.setDate(7, Date.valueOf(until));
            } else {
                ps.setNull(7, Types.DATE);
            }
            ps.executeUpdate();
            return ownershipId;
        }
    }

    public UUID recordCompanyOwnership(
            Connection conn,
            UUID runId,
            UUID ownershipId,
            UUID companyId,
            UUID parentCompanyId,
            BigDecimal share,
            LocalDate effective,
            LocalDate until) throws SQLException {
        String sql = """
                INSERT INTO organization.ownership (run, id, company, owner, parent, share, effective, until)
                VALUES (?, ?, ?, NULL, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, ownershipId);
            ps.setObject(3, companyId);
            ps.setObject(4, parentCompanyId);
            ps.setBigDecimal(5, share);
            ps.setDate(6, Date.valueOf(effective));
            if (until != null) {
                ps.setDate(7, Date.valueOf(until));
            } else {
                ps.setNull(7, Types.DATE);
            }
            ps.executeUpdate();
            return ownershipId;
        }
    }

    /**
     * Resolves direct and indirect natural-person beneficial owners of a company at a given date (EG05 / EG09).
     */
    public List<BeneficialOwner> resolveBeneficialOwners(
            Connection conn, UUID runId, UUID companyId, LocalDate asOf) throws SQLException {
        String sql = """
                WITH RECURSIVE ownership_chain(company_id, owner_person, parent_company, eff_share, depth) AS (
                    SELECT o.company, o.owner, o.parent, o.share::numeric, 1
                    FROM organization.ownership o
                    WHERE o.run = ?
                      AND o.company = ?
                      AND o.effective <= ?
                      AND (o.until IS NULL OR o.until >= ?)
                    UNION ALL
                    SELECT o.company, o.owner, o.parent, (oc.eff_share * o.share)::numeric, oc.depth + 1
                    FROM organization.ownership o
                    JOIN ownership_chain oc
                      ON o.run = ?
                     AND o.company = oc.parent_company
                    WHERE oc.parent_company IS NOT NULL
                      AND o.effective <= ?
                      AND (o.until IS NULL OR o.until >= ?)
                )
                SELECT owner_person, SUM(eff_share) AS total_share
                FROM ownership_chain
                WHERE owner_person IS NOT NULL
                GROUP BY owner_person
                ORDER BY total_share DESC, owner_person ASC
                """;
        List<BeneficialOwner> result = new ArrayList<>();
        Date sqlDate = Date.valueOf(asOf);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, companyId);
            ps.setDate(3, sqlDate);
            ps.setDate(4, sqlDate);
            ps.setObject(5, runId);
            ps.setDate(6, sqlDate);
            ps.setDate(7, sqlDate);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new BeneficialOwner(
                            rs.getObject(1, UUID.class),
                            rs.getBigDecimal(2)
                    ));
                }
            }
        }
        return result;
    }

    /** Returns true if personId holds any direct or indirect ownership stake in companyId at asOf. */
    public boolean hasShareholderConflict(
            Connection conn, UUID runId, UUID personId, UUID companyId, LocalDate asOf) throws SQLException {
        for (BeneficialOwner bo : resolveBeneficialOwners(conn, runId, companyId, asOf)) {
            if (bo.personId().equals(personId) && bo.effectiveShare().compareTo(BigDecimal.ZERO) > 0) {
                return true;
            }
        }
        return false;
    }

    public UUID createCommittee(
            Connection conn,
            UUID runId,
            UUID committeeId,
            String code,
            String mandateVersion,
            int quorum) throws SQLException {
        String sql = """
                INSERT INTO organization.committee (run, id, code, mandate_version, quorum)
                VALUES (?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, committeeId);
            ps.setString(3, code);
            ps.setString(4, mandateVersion);
            ps.setInt(5, quorum);
            ps.executeUpdate();
            return committeeId;
        }
    }

    public UUID addMembership(
            Connection conn,
            UUID runId,
            UUID membershipId,
            UUID committeeId,
            UUID personId,
            String role,
            LocalDate starts,
            LocalDate ends) throws SQLException {
        if (!AccessPolicy.isKnownRole(role)) {
            throw new AccessDeniedException(
                    AccessDenialCode.INVALID_INPUT, UUID.randomUUID(), "role",
                    "Unknown or non-canonical role");
        }
        if (starts == null || ends == null || ends.isBefore(starts)) {
            throw new AccessDeniedException(
                    AccessDenialCode.INVALID_INPUT, UUID.randomUUID(), "window",
                    "Membership end date must be on or after start date");
        }

        // Serialize concurrent authority changes for this person.
        String personStatus = null;
        try (PreparedStatement lock = conn.prepareStatement(
                "SELECT status FROM organization.person WHERE run = ? AND id = ? FOR NO KEY UPDATE")) {
            lock.setObject(1, runId);
            lock.setObject(2, personId);
            try (ResultSet rs = lock.executeQuery()) {
                if (rs.next()) {
                    personStatus = rs.getString(1);
                }
            }
        }
        if (personStatus != null && !"ACTIVE".equals(personStatus)) {
            throw new AccessDeniedException(
                    AccessDenialCode.PERSON_INACTIVE, UUID.randomUUID(), "person",
                    "Committee member person is not active");
        }

        if (personStatus != null) {
            Instant windowStart = starts.atStartOfDay(CAIRO_ZONE).toInstant();
            Instant windowEnd = ends.plusDays(1).atStartOfDay(CAIRO_ZONE).toInstant();
            OverlappingAuthority existing = loadOverlappingAuthority(conn, runId, personId, windowStart, windowEnd);
            if (AccessPolicy.hasUnknownRole(existing.roles())) {
                throw new AccessDeniedException(
                        AccessDenialCode.INVALID_INPUT, UUID.randomUUID(), "role",
                        "Existing authority contains unknown or non-canonical role");
            }
            if (AccessPolicy.hasRoleConflict(role, existing.roles())) {
                throw new AccessDeniedException(
                        AccessDenialCode.CONFLICT_OF_INTEREST, UUID.randomUUID(), "role",
                        "Membership role conflicts with overlapping authority held by the person");
            }
            for (OverlappingGrantAction ga : existing.grantActions()) {
                if (AccessPolicy.isActionProhibitedForRoles(ga.action(), ga.purpose(), Set.of(role))) {
                    throw new AccessDeniedException(
                            AccessDenialCode.CONFLICT_OF_INTEREST, UUID.randomUUID(), "role",
                            "Membership role conflicts with overlapping operational grant action");
                }
            }
            if (AccessPolicy.isPrivilegedNonPaymentRole(role) && existing.hasOverlappingMandate()) {
                throw new AccessDeniedException(
                        AccessDenialCode.CONFLICT_OF_INTEREST, UUID.randomUUID(), "role",
                        "Privileged role conflicts with overlapping signatory mandate");
            }
        }

        String sql = """
                INSERT INTO organization.membership (run, id, committee, person, role, starts, ends, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE')
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, membershipId);
            ps.setObject(3, committeeId);
            ps.setObject(4, personId);
            ps.setString(5, role);
            ps.setDate(6, Date.valueOf(starts));
            ps.setDate(7, Date.valueOf(ends));
            ps.executeUpdate();
            return membershipId;
        }
    }

    static OverlappingAuthority loadOverlappingAuthority(
            Connection conn, UUID runId, UUID personId, Instant effective, Instant until) throws SQLException {
        Set<String> roles = new HashSet<>();
        List<OverlappingGrantAction> grantActions = new ArrayList<>();
        String grantSql = """
                WITH RECURSIVE chain(root_id, cur_id, delegated_from, node_live, node_effective, node_until, depth) AS (
                    SELECT g.id, g.id, g.delegated_from,
                           (g.effect = 'ALLOW' AND g.revoked IS NULL),
                           g.effective,
                           COALESCE(g.until, 'infinity'::timestamptz),
                           0
                    FROM organization.role_grant g
                    WHERE g.run = ? AND g.person = ?
                    UNION ALL
                    SELECT c.root_id, parent.id, parent.delegated_from,
                           (c.node_live AND parent.effect = 'ALLOW' AND parent.revoked IS NULL),
                           parent.effective,
                           COALESCE(parent.until, 'infinity'::timestamptz),
                           c.depth + 1
                    FROM chain c
                    JOIN organization.role_grant parent
                      ON parent.run = ? AND parent.id = c.delegated_from
                    WHERE c.delegated_from IS NOT NULL AND c.depth < 64
                ),
                summary AS (
                    SELECT root_id,
                           BOOL_AND(node_live) AS all_live,
                           MAX(node_effective) AS eff_start,
                           MIN(node_until) AS eff_end
                    FROM chain
                    GROUP BY root_id
                )
                SELECT g.role, g.action, g.purpose
                FROM organization.role_grant g
                JOIN summary s ON s.root_id = g.id
                WHERE g.run = ? AND g.person = ?
                  AND s.all_live
                  AND s.eff_start < s.eff_end
                  AND s.eff_start < COALESCE(CAST(? AS timestamptz), 'infinity'::timestamptz)
                  AND ? < s.eff_end
                """;
        Timestamp effTs = Timestamp.from(effective);
        try (PreparedStatement ps = conn.prepareStatement(grantSql)) {
            ps.setObject(1, runId);
            ps.setObject(2, personId);
            ps.setObject(3, runId);
            ps.setObject(4, runId);
            ps.setObject(5, personId);
            if (until != null) {
                ps.setTimestamp(6, Timestamp.from(until));
            } else {
                ps.setNull(6, Types.TIMESTAMP_WITH_TIMEZONE);
            }
            ps.setTimestamp(7, effTs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String r = rs.getString(1);
                    roles.add(r);
                    grantActions.add(new OverlappingGrantAction(r, rs.getString(2), rs.getString(3)));
                }
            }
        }

        String memberSql = """
                SELECT DISTINCT m.role
                FROM organization.membership m
                WHERE m.run = ? AND m.person = ? AND m.status = 'ACTIVE'
                  AND (m.starts::timestamp AT TIME ZONE 'Africa/Cairo') < COALESCE(CAST(? AS timestamptz), 'infinity'::timestamptz)
                  AND ((m.ends + 1)::timestamp AT TIME ZONE 'Africa/Cairo') > ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
            ps.setObject(1, runId);
            ps.setObject(2, personId);
            if (until != null) {
                ps.setTimestamp(3, Timestamp.from(until));
            } else {
                ps.setNull(3, Types.TIMESTAMP_WITH_TIMEZONE);
            }
            ps.setTimestamp(4, effTs);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    roles.add(rs.getString(1));
                }
            }
        }

        boolean hasMandate;
        String mandateSql = """
                SELECT 1
                FROM organization.mandate m
                WHERE m.run = ? AND m.person = ? AND m.revoked IS NULL
                  AND m.effective < COALESCE(CAST(? AS timestamptz), 'infinity'::timestamptz)
                  AND COALESCE(m.until, 'infinity'::timestamptz) > ?
                LIMIT 1
                """;
        try (PreparedStatement ps = conn.prepareStatement(mandateSql)) {
            ps.setObject(1, runId);
            ps.setObject(2, personId);
            if (until != null) {
                ps.setTimestamp(3, Timestamp.from(until));
            } else {
                ps.setNull(3, Types.TIMESTAMP_WITH_TIMEZONE);
            }
            ps.setTimestamp(4, effTs);
            try (ResultSet rs = ps.executeQuery()) {
                hasMandate = rs.next();
            }
        }

        return new OverlappingAuthority(Set.copyOf(roles), List.copyOf(grantActions), hasMandate);
    }

    public UUID recordMeeting(
            Connection conn,
            UUID runId,
            UUID meetingId,
            UUID committeeId,
            Instant convened,
            String minutesDigest,
            String resolution,
            UUID actorId,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO organization.meeting (
                    run, id, committee, convened, minutes_digest, resolution, actor, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, meetingId);
            ps.setObject(3, committeeId);
            ps.setTimestamp(4, Timestamp.from(convened));
            ps.setString(5, minutesDigest);
            ps.setString(6, resolution);
            if (actorId != null) {
                ps.setObject(7, actorId);
            } else {
                ps.setNull(7, Types.OTHER);
            }
            ps.setObject(8, correlationId);
            ps.executeUpdate();
            return meetingId;
        }
    }

    public UUID recordVote(
            Connection conn,
            UUID runId,
            UUID voteId,
            UUID meetingId,
            UUID personId,
            String capacity,
            boolean conflict,
            String decision,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO organization.vote (
                    run, id, meeting, person, capacity, conflict, decision, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, voteId);
            ps.setObject(3, meetingId);
            ps.setObject(4, personId);
            ps.setString(5, capacity);
            ps.setBoolean(6, conflict);
            ps.setString(7, decision);
            ps.setObject(8, correlationId);
            ps.executeUpdate();
            return voteId;
        }
    }

    public CaseRecord openCase(
            Connection conn,
            UUID runId,
            UUID caseId,
            String category,
            UUID subjectRef,
            UUID ownerActorId,
            String purpose,
            String status,
            Instant opened,
            Instant due,
            UUID correlationId) throws SQLException {
        String sql = """
                INSERT INTO controls.case_record (
                    run, id, category, subject_ref, owner, purpose, status, opened, due, correlation
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, caseId);
            ps.setString(3, category);
            ps.setObject(4, subjectRef);
            ps.setObject(5, ownerActorId);
            ps.setString(6, purpose);
            ps.setString(7, status);
            ps.setTimestamp(8, Timestamp.from(opened));
            if (due != null) {
                ps.setTimestamp(9, Timestamp.from(due));
            } else {
                ps.setNull(9, Types.TIMESTAMP_WITH_TIMEZONE);
            }
            ps.setObject(10, correlationId);
            ps.executeUpdate();
            return new CaseRecord(runId, caseId, category, subjectRef, ownerActorId, purpose, status, opened, due, 1L);
        }
    }

    public Optional<CaseRecord> findCase(Connection conn, UUID runId, UUID caseId) throws SQLException {
        String sql = """
                SELECT run, id, category, subject_ref, owner, purpose, status, opened, due, version
                FROM controls.case_record
                WHERE run = ? AND id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, runId);
            ps.setObject(2, caseId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Timestamp dueTs = rs.getTimestamp(9);
                return Optional.of(new CaseRecord(
                        rs.getObject(1, UUID.class),
                        rs.getObject(2, UUID.class),
                        rs.getString(3),
                        rs.getObject(4, UUID.class),
                        rs.getObject(5, UUID.class),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getTimestamp(8).toInstant(),
                        dueTs != null ? dueTs.toInstant() : null,
                        rs.getLong(10)
                ));
            }
        }
    }

    private static ScopedPrincipal mapPrincipal(ResultSet rs, String sessionId) throws SQLException {
        return new ScopedPrincipal(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                rs.getObject(4, UUID.class),
                ActorKind.valueOf(rs.getString(5)),
                rs.getString(6),
                rs.getString(7),
                sessionId
        );
    }
}
