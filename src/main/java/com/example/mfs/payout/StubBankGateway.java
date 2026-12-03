package com.example.mfs.payout;

import com.example.mfs.config.MfsProperties;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory bank used until a real integration exists. Mode is switchable for tests.
 */
@Slf4j
@Component
public class StubBankGateway implements BankGateway {

    private final Map<UUID, BankResult> submitted = new ConcurrentHashMap<>();
    @Setter
    private volatile Status mode;

    public StubBankGateway(MfsProperties props) {
        this.mode = Status.valueOf(props.payout().stubMode());
    }

    /**
     * Forgets submitted payouts (tests rebuild the database between cases).
     */
    public void reset() {
        submitted.clear();
    }

    @Override
    public BankResult submit(UUID payoutId, String bankCode, String accountNo, BigDecimal amount) {
        BankResult r = switch (mode) {
            case CONFIRMED -> new BankResult(Status.CONFIRMED, "STUB-" + payoutId, null);
            case PENDING -> new BankResult(Status.PENDING, "STUB-" + payoutId, null);
            case REJECTED -> new BankResult(Status.REJECTED, null, "Stub bank rejected the transfer");
        };
        // A rejected transfer may be retried; accepted ones are de-duplicated by payout id.
        BankResult prior = submitted.get(payoutId);
        if (prior != null && prior.status() != Status.REJECTED) {
            return status(payoutId);
        }
        submitted.put(payoutId, r);
        log.info("Stub bank: payout {} {} {} -> {}", payoutId, bankCode, amount, r.status());
        return r;
    }

    @Override
    public BankResult status(UUID payoutId) {
        BankResult r = submitted.get(payoutId);
        if (r == null) {
            return new BankResult(Status.REJECTED, null, "Unknown payout at bank");
        }
        if (r.status() == Status.PENDING && mode == Status.CONFIRMED) {
            r = new BankResult(Status.CONFIRMED, r.bankReference(), null);
            submitted.put(payoutId, r);
        }
        return r;
    }
}
