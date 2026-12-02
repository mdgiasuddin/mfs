package com.example.mfs.settlement;

import com.example.mfs.common.Money;

import java.math.BigDecimal;

/**
 * Settlement arithmetic, rounded once per merchant-day (half-up, 2dp):
 * <pre>
 *   fee     = gross * mdr_bps / 10000 + fixed_fee * sale_count     (MDR on sales; not refunded)
 *   tax     = fee * tax_bps / 10000
 *   reserve = max(0, gross - refund - fee - tax) * reserve_bps / 10000
 *   net     = gross - refund - fee - tax - reserve
 * </pre>
 * A negative net means the merchant owes money for the period; the caller HOLDs it.
 */
public final class FeeCalculator {

    private FeeCalculator() {
    }

    public record Breakdown(BigDecimal gross, BigDecimal refund, BigDecimal fee, BigDecimal tax,
                            BigDecimal reserve, BigDecimal net) {
        public boolean negative() {
            return net.signum() < 0;
        }
    }

    public static Breakdown compute(BigDecimal gross, int saleCount, BigDecimal refund, FeeRule rule, int reserveBps) {
        BigDecimal fee = Money.bps(gross, rule.mdrBps())
                .add(rule.fixedFee().multiply(BigDecimal.valueOf(saleCount)))
                .setScale(Money.SCALE);
        BigDecimal tax = Money.bps(fee, rule.taxBps());
        BigDecimal beforeReserve = gross.subtract(refund).subtract(fee).subtract(tax);
        BigDecimal reserve = beforeReserve.signum() > 0 ? Money.bps(beforeReserve, reserveBps) : Money.zero();
        BigDecimal net = beforeReserve.subtract(reserve);
        return new Breakdown(gross.setScale(Money.SCALE), refund.setScale(Money.SCALE), fee, tax, reserve, net);
    }
}
