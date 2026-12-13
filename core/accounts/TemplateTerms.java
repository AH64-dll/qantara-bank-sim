package bank.accounts;

import bank.accounting.Book;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Validated bilateral terms stored in products.template_version.terms jsonb.
 * Explicitly encodes segment (INDIVIDUAL/COMPANY), currency (EGP), branch eligibility,
 * overdraft policy, fees, channels and Arabic/English disclosure keys (PRODUCTS.md, EG12).
 */
public record TemplateTerms(
        OwnerType ownerType,
        String currency,
        boolean allBranchesEligible,
        Set<UUID> eligibleBranchIds,
        boolean overdraftAllowed,
        long minOpeningBalancePiastres,
        long feePiastres,
        String disclosureKeyEn,
        String disclosureKeyAr,
        List<String> channels) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public TemplateTerms {
        Objects.requireNonNull(ownerType, "ownerType");
        if (!AccountPolicy.CURRENCY_EGP.equals(currency)) {
            throw new IllegalArgumentException("Only EGP currency is supported");
        }
        Objects.requireNonNull(eligibleBranchIds, "eligibleBranchIds");
        eligibleBranchIds = Collections.unmodifiableSet(new LinkedHashSet<>(eligibleBranchIds));
        if (!allBranchesEligible && eligibleBranchIds.isEmpty()) {
            throw new IllegalArgumentException(
                    "Branch eligibility must either explicitly allow all branches or specify at least one eligible branch");
        }
        if (allBranchesEligible && !eligibleBranchIds.isEmpty()) {
            throw new IllegalArgumentException(
                    "Do not combine allBranchesEligible=true with an explicit eligibleBranchIds list");
        }
        if (minOpeningBalancePiastres < 0) {
            throw new IllegalArgumentException("minOpeningBalancePiastres must be nonnegative");
        }
        if (feePiastres < 0) {
            throw new IllegalArgumentException("feePiastres must be nonnegative");
        }
        requireNonBlank(disclosureKeyEn, "disclosureKeyEn");
        requireNonBlank(disclosureKeyAr, "disclosureKeyAr");
        Objects.requireNonNull(channels, "channels");
        if (channels.isEmpty()) {
            throw new IllegalArgumentException("At least one eligible channel is required");
        }
        List<String> cleanChannels = new ArrayList<>(channels.size());
        for (String ch : channels) {
            requireNonBlank(ch, "channel");
            cleanChannels.add(ch.trim());
        }
        channels = List.copyOf(cleanChannels);
    }

    /** Convenience factory for standard D1 current account terms (zero fee, zero minimum opening, no overdraft). */
    public static TemplateTerms currentAccount(
            OwnerType ownerType,
            boolean allBranchesEligible,
            Set<UUID> eligibleBranchIds,
            String disclosureKeyEn,
            String disclosureKeyAr,
            List<String> channels) {
        return new TemplateTerms(
                ownerType,
                AccountPolicy.CURRENCY_EGP,
                allBranchesEligible,
                eligibleBranchIds == null ? Set.of() : eligibleBranchIds,
                false,
                0L,
                0L,
                disclosureKeyEn,
                disclosureKeyAr,
                channels);
    }

    public boolean isBranchEligible(UUID branchId) {
        Objects.requireNonNull(branchId, "branchId");
        return allBranchesEligible || eligibleBranchIds.contains(branchId);
    }

    public void validateForBook(Book book, String productCode, UUID correlationId) {
        Objects.requireNonNull(book, "book");
        if (book == Book.ISL && overdraftAllowed) {
            throw new AccountException(
                    AccountErrorCode.INVALID_REQUEST,
                    correlationId,
                    "terms.overdraftAllowed",
                    "Conventional overdraft cannot be enabled on an ISL product template");
        }
        if (AccountPolicy.PRODUCT_INDIVIDUAL_CURRENT.equals(productCode) && ownerType != OwnerType.INDIVIDUAL) {
            throw new AccountException(
                    AccountErrorCode.TEMPLATE_SEGMENT_MISMATCH,
                    correlationId,
                    "terms.ownerType",
                    "AC01 template requires INDIVIDUAL ownerType");
        }
        if (AccountPolicy.PRODUCT_COMPANY_CURRENT.equals(productCode) && ownerType != OwnerType.COMPANY) {
            throw new AccountException(
                    AccountErrorCode.TEMPLATE_SEGMENT_MISMATCH,
                    correlationId,
                    "terms.ownerType",
                    "AC02 template requires COMPANY ownerType");
        }
    }

    public String toJson() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("ownerType", ownerType.name());
        root.put("currency", currency);
        root.put("allBranchesEligible", allBranchesEligible);
        ArrayNode branches = root.putArray("eligibleBranchIds");
        List<String> sortedIds = eligibleBranchIds.stream().map(UUID::toString).sorted().toList();
        for (String id : sortedIds) {
            branches.add(id);
        }
        root.put("overdraftAllowed", overdraftAllowed);
        root.put("minOpeningBalancePiastres", minOpeningBalancePiastres);
        root.put("feePiastres", feePiastres);
        ObjectNode disclosures = root.putObject("disclosures");
        disclosures.put("en", disclosureKeyEn);
        disclosures.put("ar", disclosureKeyAr);
        ArrayNode chArray = root.putArray("channels");
        for (String ch : channels) {
            chArray.add(ch);
        }
        try {
            return MAPPER.writeValueAsString(root);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize TemplateTerms", ex);
        }
    }

    public static TemplateTerms fromJson(String json, UUID correlationId) {
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !root.isObject()) {
                throw new AccountException(
                        AccountErrorCode.INVALID_REQUEST,
                        correlationId,
                        "terms",
                        "Template terms JSON must be an object");
            }
            OwnerType ownerType = OwnerType.valueOf(root.path("ownerType").asText(""));
            String currency = root.path("currency").asText("");
            boolean allBranches = root.path("allBranchesEligible").asBoolean(false);
            Set<UUID> branchIds = new LinkedHashSet<>();
            JsonNode branchesNode = root.path("eligibleBranchIds");
            if (branchesNode.isArray()) {
                for (JsonNode n : branchesNode) {
                    branchIds.add(UUID.fromString(n.asText()));
                }
            }
            boolean overdraft = root.path("overdraftAllowed").asBoolean(false);
            long minOpen = root.path("minOpeningBalancePiastres").asLong(0L);
            long fee = root.path("feePiastres").asLong(0L);
            JsonNode disc = root.path("disclosures");
            String en = disc.path("en").asText("");
            String ar = disc.path("ar").asText("");
            List<String> channels = new ArrayList<>();
            JsonNode chNode = root.path("channels");
            if (chNode.isArray()) {
                for (JsonNode n : chNode) {
                    channels.add(n.asText());
                }
            }
            return new TemplateTerms(ownerType, currency, allBranches, branchIds, overdraft, minOpen, fee, en, ar, channels);
        } catch (AccountException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AccountException(
                    AccountErrorCode.INVALID_REQUEST,
                    correlationId,
                    "terms",
                    "Invalid template terms JSON structure",
                    ex);
        }
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must be non-blank");
        }
    }
}
