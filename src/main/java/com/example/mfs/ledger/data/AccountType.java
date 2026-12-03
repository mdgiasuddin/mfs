package com.example.mfs.ledger.data;

public final class AccountType {
    public static final String WALLET = "WALLET";
    public static final String MERCHANT_PENDING = "MERCHANT_PENDING";
    public static final String MERCHANT_AVAILABLE = "MERCHANT_AVAILABLE";
    public static final String MERCHANT_RESERVE = "MERCHANT_RESERVE";
    public static final String AGENT_WALLET = "AGENT_WALLET";
    public static final String AGENT_FEE_PENDING = "AGENT_FEE_PENDING";
    public static final String FEE_REVENUE = "FEE_REVENUE";
    public static final String TAX_PAYABLE = "TAX_PAYABLE";
    public static final String BANK_PAYOUT_CLEARING = "BANK_PAYOUT_CLEARING";
    public static final String FLOAT = "FLOAT";

    private AccountType() {
    }
}
