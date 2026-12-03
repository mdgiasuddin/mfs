package com.example.mfs.payment.data;

import com.example.mfs.common.Money;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * What a flow resolved: who pays whom, and how the row is classified.
 * <p>
 * A charged flow (CASH_OUT) also names the account that collects the fee: the payer is
 * debited amount + fee, the payee credited amount, feeAccountId credited fee.
 */
public record Plan(
        String txnType,
        long payerAccountId,
        long payeeAccountId,
        Long merchantId,
        Long agentId,
        UUID relatedTxnId,
        BigDecimal fee,
        BigDecimal agentCommission,
        Long feeAccountId,
        String eventType
) {

    public static Plan merchant(String txnType, long payer, long payee, Long merchantId, UUID relatedTxnId,
                                String eventType) {
        return new Plan(txnType, payer, payee, merchantId, null, relatedTxnId, Money.zero(), Money.zero(), null,
                eventType);
    }

    public static Plan agent(String txnType, long payer, long payee, long agentId, String eventType) {
        return new Plan(txnType, payer, payee, null, agentId, null, Money.zero(), Money.zero(), null, eventType);
    }

    public boolean charged() {
        return feeAccountId != null;
    }
}
