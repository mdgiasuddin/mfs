package com.example.mfs.payout;

import com.example.mfs.config.MfsProperties;
import com.example.mfs.payout.data.BankResult;
import com.example.mfs.payout.data.Status;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.example.mfs.payout.data.Status.CONFIRMED;
import static com.example.mfs.payout.data.Status.PENDING;
import static com.example.mfs.payout.data.Status.REJECTED;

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
        BankResult result = switch (mode) {
            case CONFIRMED -> new BankResult(CONFIRMED, "STUB-" + payoutId, null);
            case PENDING -> new BankResult(PENDING, "STUB-" + payoutId, null);
            case REJECTED -> new BankResult(REJECTED, null, "Stub bank rejected the transfer");
        };
        // A rejected transfer may be retried; accepted ones are de-duplicated by payout id.
        BankResult prior = submitted.get(payoutId);
        if (prior != null && prior.status() != REJECTED) {
            return status(payoutId);
        }
        submitted.put(payoutId, result);
        log.info("Stub bank: payout {} {} {} -> {}", payoutId, bankCode, amount, result.status());
        return result;
    }

    @Override
    public BankResult status(UUID payoutId) {
        BankResult result = submitted.get(payoutId);
        if (result == null) {
            return new BankResult(REJECTED, null, "Unknown payout at bank");
        }
        if (result.status() == PENDING && mode == CONFIRMED) {
            result = new BankResult(CONFIRMED, result.bankReference(), null);
            submitted.put(payoutId, result);
        }
        return result;
    }
}
