package com.example.mfs.payment;

import com.example.mfs.common.ApiException;
import com.example.mfs.ledger.AccountRepository;
import com.example.mfs.ledger.data.Account;
import com.example.mfs.payment.data.CashInRequest;
import com.example.mfs.payment.data.CashOutRequest;
import com.example.mfs.payment.data.FloatInRequest;
import com.example.mfs.payment.data.P2mRequest;
import com.example.mfs.payment.data.P2pRequest;
import com.example.mfs.payment.data.PaymentResponse;
import com.example.mfs.payment.data.RefundRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class PaymentController {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final PaymentService paymentService;
    private final AccountRepository accountRepository;
    private final JdbcClient jdbc;

    public PaymentController(PaymentService paymentService, AccountRepository accountRepository, JdbcClient jdbc) {
        this.paymentService = paymentService;
        this.accountRepository = accountRepository;
        this.jdbc = jdbc;
    }

    @PostMapping("/payments/p2p")
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentResponse p2p(@RequestHeader(IDEMPOTENCY_KEY) String key, @Valid @RequestBody P2pRequest req) {
        return paymentService.p2p(key, req);
    }

    @PostMapping("/payments/p2m")
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentResponse p2m(@RequestHeader(IDEMPOTENCY_KEY) String key, @Valid @RequestBody P2mRequest req) {
        return paymentService.p2m(key, req);
    }

    @PostMapping("/merchants/{merchantId}/refunds")
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentResponse refund(@RequestHeader(IDEMPOTENCY_KEY) String key, @PathVariable long merchantId,
                                  @Valid @RequestBody RefundRequest req) {
        return paymentService.refund(key, merchantId, req);
    }

    @PostMapping("/payments/cash-out")
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentResponse cashOut(@RequestHeader(IDEMPOTENCY_KEY) String key, @Valid @RequestBody CashOutRequest req) {
        return paymentService.cashOut(key, req);
    }

    /**
     * agentId would come from the authenticated agent in production.
     */
    @PostMapping("/agents/{agentId}/cash-in")
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentResponse cashIn(@RequestHeader(IDEMPOTENCY_KEY) String key, @PathVariable long agentId,
                                  @Valid @RequestBody CashInRequest req) {
        return paymentService.cashIn(key, agentId, req);
    }

    @PostMapping("/admin/agent-float")
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentResponse floatIn(@RequestHeader(IDEMPOTENCY_KEY) String key, @Valid @RequestBody FloatInRequest req) {
        return paymentService.floatIn(key, req);
    }

    @GetMapping("/accounts/{accountId}")
    public Account account(@PathVariable long accountId) {
        return accountRepository.findById(accountId)
                .orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "Unknown account"));
    }

    public record StatementLine(long entryId, String sourceType, UUID sourceId, String direction,
                                java.math.BigDecimal amount, java.math.BigDecimal balanceAfter,
                                java.time.OffsetDateTime createdAt) {
    }

    @GetMapping("/accounts/{accountId}/entries")
    public List<StatementLine> entries(@PathVariable long accountId) {
        return jdbc.sql("""
                        SELECT id, source_type, source_id, direction, amount, balance_after, created_at
                          FROM ledger_entries WHERE account_id = :a ORDER BY created_at DESC, id DESC LIMIT 100""")
                .param("a", accountId)
                .query((rs, i) -> new StatementLine(rs.getLong(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4),
                        rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getObject(7, java.time.OffsetDateTime.class)))
                .list();
    }
}
