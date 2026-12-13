package bank.access;

import java.time.Instant;
import java.util.UUID;

/** Persisted controls.case_record row. */
public record CaseRecord(
        UUID runId,
        UUID id,
        String category,
        UUID subjectRef,
        UUID ownerActorId,
        String purpose,
        String status,
        Instant opened,
        Instant due,
        long version) {}
