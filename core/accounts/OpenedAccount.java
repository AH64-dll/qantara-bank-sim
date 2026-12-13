package bank.accounts;

import bank.accounting.AccountPosition;
import java.util.List;

/** Composite result of opening an individual (AC01) or company (AC02) current account in one transaction. */
public record OpenedAccount(
        AccountRecord account,
        AccountPosition position,
        PartyLinkRecord ownerLink,
        List<PartyLinkRecord> beneficialOwnerLinks) {

    public OpenedAccount {
        beneficialOwnerLinks = beneficialOwnerLinks == null ? List.of() : List.copyOf(beneficialOwnerLinks);
    }
}
