package bank.access;

import java.math.BigDecimal;
import java.util.UUID;

/** Resolved natural-person beneficial ownership share (direct + indirect). */
public record BeneficialOwner(UUID personId, BigDecimal effectiveShare) {}
