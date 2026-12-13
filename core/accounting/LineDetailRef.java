package bank.accounting;

import java.util.Objects;
import java.util.UUID;

public record LineDetailRef(
    String role,
    TargetKind targetKind,
    UUID targetId
) {
    public enum TargetKind {
        PAIR,
        CONTRACT,
        ASSET,
        CASE,
        INSTRUCTION,
        EVIDENCE
    }

    public LineDetailRef {
        if (role == null || role.isBlank()) {
            throw new AccountingException(AccountingException.ErrorCode.INVALID_REQUEST, "line detail role is required");
        }
        Objects.requireNonNull(targetKind, "targetKind");
        Objects.requireNonNull(targetId, "targetId");
    }

    public static LineDetailRef pair(UUID pairId) {
        return new LineDetailRef("RECIPROCAL_PAIR", TargetKind.PAIR, pairId);
    }

    public static LineDetailRef contract(UUID contractId) {
        return new LineDetailRef("CONTRACT", TargetKind.CONTRACT, contractId);
    }

    public static LineDetailRef facility(UUID facilityId) {
        return new LineDetailRef("FACILITY", TargetKind.CONTRACT, facilityId);
    }

    public static LineDetailRef asset(UUID assetId) {
        return new LineDetailRef("ASSET", TargetKind.ASSET, assetId);
    }

    public static LineDetailRef caseRef(UUID caseId) {
        return new LineDetailRef("CASE", TargetKind.CASE, caseId);
    }

    public static LineDetailRef instruction(UUID instructionId) {
        return new LineDetailRef("INSTRUCTION", TargetKind.INSTRUCTION, instructionId);
    }

    public static LineDetailRef evidence(UUID evidenceId) {
        return new LineDetailRef("EVIDENCE", TargetKind.EVIDENCE, evidenceId);
    }
}
