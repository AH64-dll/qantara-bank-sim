package bank.accounting;

public enum Side {
    D,
    C;

    public Side opposite() {
        return this == D ? C : D;
    }
}
