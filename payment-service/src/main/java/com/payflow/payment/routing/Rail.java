package com.payflow.payment.routing;

public enum Rail {
    INTERNAL(null),
    NPP("SETTLE_NPP"),
    BECS("SETTLE_BECS"),
    RITS("SETTLE_RITS"),
    SWIFT("SETTLE_SWIFT");

    private final String settlementAccount;

    Rail(String settlementAccount) {
        this.settlementAccount = settlementAccount;
    }

    public String getSettlementAccount() { return settlementAccount; }
    public boolean isExternal() { return this != INTERNAL; }
}
