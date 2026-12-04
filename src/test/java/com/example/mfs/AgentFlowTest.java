package com.example.mfs;

import com.example.mfs.balance.BalanceService;
import com.example.mfs.balance.data.AgentBalance;
import com.example.mfs.common.ApiException;
import com.example.mfs.onboarding.data.AgentResponse;
import com.example.mfs.onboarding.data.CustomerResponse;
import com.example.mfs.payment.data.CashInRequest;
import com.example.mfs.payment.data.CashOutRequest;
import com.example.mfs.payment.data.PaymentResponse;
import com.example.mfs.settlement.SettlementService;
import com.example.mfs.settlement.data.CheckResult;
import com.example.mfs.settlement.data.RunSummary;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.assertj.MockMvcTester;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.example.mfs.ledger.data.AccountType.FEE_REVENUE;
import static com.example.mfs.ledger.data.AccountType.FLOAT;
import static com.example.mfs.settlement.data.Result.POSTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@AutoConfigureMockMvc
class AgentFlowTest extends IntegrationTest {

    @Autowired
    SettlementService settlementService;
    @Autowired
    BalanceService balanceService;
    @Autowired
    MockMvcTester mvc;

    private BigDecimal agentWallet(AgentResponse a) {
        return balance(a.walletAccountId());
    }

    private BigDecimal feePending(AgentResponse a) {
        return balance(a.feePendingAccountId());
    }

    private PaymentResponse cashOut(CustomerResponse c, AgentResponse a, String amount) {
        return paymentService.cashOut(key(), new CashOutRequest(c.customerId(), a.agentCode(), amt(amount)));
    }

    @Test
    void floatInAndCashInMoveEmoneyWithoutCharge() {
        AgentResponse agent = agent();
        CustomerResponse alice = customer("0");
        floatIn(agent, "5000.00");
        assertThat(agentWallet(agent)).isEqualByComparingTo("5000.00");
        assertThat(systemBalance(FLOAT)).isEqualByComparingTo("-5000.00");

        String k = key();
        PaymentResponse in = paymentService.cashIn(k, agent.agentId(), new CashInRequest(alice.msisdn(), amt("1200.00")));
        PaymentResponse replay = paymentService.cashIn(k, agent.agentId(), new CashInRequest(alice.msisdn(), amt("1200.00")));

        assertThat(replay.transactionId()).isEqualTo(in.transactionId());
        assertThat(in.txnType()).isEqualTo("CASH_IN");
        assertThat(in.fee()).isEqualByComparingTo("0");
        assertThat(in.totalAmount()).isEqualByComparingTo("1200.00");
        assertThat(in.agentId()).isEqualTo(agent.agentId());
        assertThat(agentWallet(agent)).isEqualByComparingTo("3800.00");
        assertThat(walletBalance(alice.customerId())).isEqualByComparingTo("1200.00");
        assertThat(systemBalance(FEE_REVENUE)).isEqualByComparingTo("0");

        // The agent can't hand out more e-money than its float.
        assertThatThrownBy(() -> paymentService.cashIn(key(), agent.agentId(), new CashInRequest(alice.msisdn(), amt("3800.01"))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("INSUFFICIENT_FUNDS");
        assertLedgerConsistent();
    }

    @Test
    void cashOutChargesCustomerPaysAgentAtOnceAndSettlementSplitsTheCharge() {
        cashOutRule(185, "0", 4000);   // 1.85% charge, 40% of it to the agent
        AgentResponse agent = agent();
        CustomerResponse alice = customer("2000.00");

        PaymentResponse out = cashOut(alice, agent, "1000.00");

        // charge = 18.50; commission = 7.40; system = 11.10
        assertThat(out.txnType()).isEqualTo("CASH_OUT");
        assertThat(out.amount()).isEqualByComparingTo("1000.00");
        assertThat(out.fee()).isEqualByComparingTo("18.50");
        assertThat(out.totalAmount()).isEqualByComparingTo("1018.50");
        assertThat(walletBalance(alice.customerId())).isEqualByComparingTo("981.50");
        assertThat(agentWallet(agent)).isEqualByComparingTo("1000.00");         // base amount, instantly
        assertThat(feePending(agent)).isEqualByComparingTo("18.50");
        assertThat(jdbc.sql("SELECT agent_commission FROM transactions WHERE id = :id")
                .param("id", out.transactionId()).query(BigDecimal.class).single()).isEqualByComparingTo("7.40");

        AgentBalance before = balanceService.agent(agent.agentId());
        assertThat(before.balance()).isEqualByComparingTo("1000.00");
        assertThat(before.unsettledCharges()).isEqualByComparingTo("18.50");
        assertThat(before.pendingCommission()).isEqualByComparingTo("7.40");

        RunSummary summary = settlementService.run(today());

        assertThat(summary.agentOutcomes()).containsEntry(POSTED, 1);
        assertThat(summary.run().status()).isEqualTo("COMPLETED");
        assertThat(summary.run().agentsDone()).isEqualTo(1);
        assertThat(summary.run().agentChargeTotal()).isEqualByComparingTo("18.50");
        assertThat(summary.checks()).hasSize(9).allMatch(CheckResult::passed);
        Map<String, Object> row = jdbc.sql("SELECT * FROM agent_settlements WHERE agent_id = :a")
                .param("a", agent.agentId()).query().singleRow();
        assertThat(row.get("txn_count")).isEqualTo(1);
        assertThat((BigDecimal) row.get("cash_out_amount")).isEqualByComparingTo("1000.00");
        assertThat((BigDecimal) row.get("charge_amount")).isEqualByComparingTo("18.50");
        assertThat((BigDecimal) row.get("agent_commission")).isEqualByComparingTo("7.40");
        assertThat((BigDecimal) row.get("system_amount")).isEqualByComparingTo("11.10");

        assertThat(feePending(agent)).isEqualByComparingTo("0");
        assertThat(agentWallet(agent)).isEqualByComparingTo("1007.40");
        assertThat(systemBalance(FEE_REVENUE)).isEqualByComparingTo("11.10");
        AgentBalance after = balanceService.agent(agent.agentId());
        assertThat(after.unsettledCharges()).isEqualByComparingTo("0");
        assertThat(after.pendingCommission()).isEqualByComparingTo("0");

        // Rerun is a no-op.
        RunSummary again = settlementService.run(today());
        assertThat(again.agentOutcomes()).isEmpty();
        assertThat(agentWallet(agent)).isEqualByComparingTo("1007.40");

        // A later cash-out is settled by the next run, in a range that starts where this one ended.
        cashOut(alice, agent, "500.00");          // charge 9.25 -> agent 3.70, system 5.55
        RunSummary tomorrow = settlementService.run(today().plusDays(1));
        assertThat(tomorrow.agentOutcomes()).containsEntry(POSTED, 1);
        assertThat(tomorrow.checks()).allMatch(CheckResult::passed);
        assertThat(agentWallet(agent)).isEqualByComparingTo("1511.10");    // 1007.40 + 500 + 3.70
        assertThat(systemBalance(FEE_REVENUE)).isEqualByComparingTo("16.65");
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM agent_settlements a JOIN agent_settlements b
                          ON b.agent_id = a.agent_id AND b.from_seq = a.to_seq""")
                .query(Long.class).single()).isEqualTo(1);
        assertLedgerConsistent();
    }

    @Test
    void cashOutNeedsAmountPlusCharge() {
        cashOutRule(185, "0", 4000);
        AgentResponse agent = agent();
        CustomerResponse alice = customer("1000.00");

        // 1000 + 18.50 > 1000: declined, recorded, replayed.
        String k = key();
        CashOutRequest req = new CashOutRequest(alice.customerId(), agent.agentCode(), amt("1000.00"));
        assertThatThrownBy(() -> paymentService.cashOut(k, req))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("INSUFFICIENT_FUNDS");
        assertThatThrownBy(() -> paymentService.cashOut(k, req))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM transactions WHERE txn_type = 'CASH_OUT' AND status = 'FAILED'")
                .query(Long.class).single()).isEqualTo(1);

        // 981 + 18.15 (18.1485 rounded half-up) fits.
        PaymentResponse ok = cashOut(alice, agent, "981.00");
        assertThat(ok.fee()).isEqualByComparingTo("18.15");
        assertThat(walletBalance(alice.customerId())).isEqualByComparingTo("0.85");
        assertThat(feePending(agent)).isEqualByComparingTo("18.15");

        // The failed row is not settled.
        RunSummary summary = settlementService.run(today());
        assertThat(summary.checks()).allMatch(CheckResult::passed);
        assertThat(jdbc.sql("SELECT txn_count FROM agent_settlements").query(Integer.class).single()).isEqualTo(1);
        assertLedgerConsistent();
    }

    @Test
    void fixedChargeAndZeroAgentShare() {
        cashOutRule(0, "10.00", 0);
        AgentResponse agent = agent();
        CustomerResponse alice = customer("100.00");

        assertThat(cashOut(alice, agent, "50.00").fee()).isEqualByComparingTo("10.00");
        settlementService.run(today());

        assertThat(agentWallet(agent)).isEqualByComparingTo("50.00");
        assertThat(systemBalance(FEE_REVENUE)).isEqualByComparingTo("10.00");
        assertLedgerConsistent();
    }

    @Test
    void cashOutWithoutFeeRuleIsRejectedAndNotRecorded() {
        AgentResponse agent = agent();
        CustomerResponse alice = customer("100.00");

        assertThatThrownBy(() -> cashOut(alice, agent, "10.00"))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("NO_CASH_OUT_FEE_RULE");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM transactions WHERE txn_type = 'CASH_OUT'")
                .query(Long.class).single()).isZero();
    }

    @Test
    void unknownAndInactiveAgents() {
        cashOutRule(185, "0", 4000);
        AgentResponse agent = agent();
        CustomerResponse alice = customer("100.00");
        jdbc.sql("UPDATE agents SET status = 'SUSPENDED' WHERE id = :a").param("a", agent.agentId()).update();

        assertThatThrownBy(() -> cashOut(alice, agent, "10.00"))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("AGENT_NOT_ACTIVE");
        assertThatThrownBy(() -> paymentService.cashIn(key(), agent.agentId(), new CashInRequest(alice.msisdn(), amt("1"))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("AGENT_NOT_ACTIVE");
        assertThatThrownBy(() -> paymentService.cashOut(key(), new CashOutRequest(alice.customerId(), "NOPE", amt("1"))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("AGENT_NOT_FOUND");
    }

    @Test
    void concurrentCashOutsAtOneAgent() throws Exception {
        cashOutRule(185, "0", 4000);
        AgentResponse agent = agent();
        List<CustomerResponse> customers = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            customers.add(customer("200.00"));
        }
        List<Callable<PaymentResponse>> tasks = customers.stream()
                .<Callable<PaymentResponse>>map(c -> () -> cashOut(c, agent, "100.00")).toList();
        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            for (Future<PaymentResponse> f : pool.invokeAll(tasks)) {
                assertThat(f.get().status()).isEqualTo("SUCCESS");
            }
        }

        assertThat(agentWallet(agent)).isEqualByComparingTo("1000.00");
        assertThat(feePending(agent)).isEqualByComparingTo("18.50");   // 10 x 1.85
        RunSummary summary = settlementService.run(today());
        assertThat(summary.checks()).allMatch(CheckResult::passed);
        assertThat(agentWallet(agent)).isEqualByComparingTo("1007.40");
        assertLedgerConsistent();
    }

    @Test
    void cashOutsDuringSettlementAreSettledExactlyOnceWithoutDeadlock() throws Exception {
        cashOutRule(185, "0", 4000);
        AgentResponse agent = agent();
        List<CustomerResponse> customers = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            customers.add(customer("200.00"));
        }
        List<Callable<Object>> tasks = new ArrayList<>();
        for (int i = 0; i < customers.size(); i++) {
            CustomerResponse c = customers.get(i);
            tasks.add(() -> cashOut(c, agent, "100.00"));
            if (i == 10) {
                tasks.add(() -> settlementService.run(today()));
            }
        }
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (Future<Object> f : pool.invokeAll(tasks)) {
                f.get();   // rethrows a deadlock / serialization failure, if any
            }
        }
        // Whatever today's run did not cover is picked up by the next one.
        RunSummary next = settlementService.run(today().plusDays(1));
        assertThat(next.checks()).allMatch(CheckResult::passed);

        assertThat(feePending(agent)).isEqualByComparingTo("0");
        assertThat(agentWallet(agent)).isEqualByComparingTo("2014.80");                 // 20 x (100 + 0.74)
        assertThat(systemBalance(FEE_REVENUE)).isEqualByComparingTo("22.20"); // 20 x 1.11
        assertThat(jdbc.sql("SELECT COALESCE(SUM(txn_count), 0) FROM agent_settlements").query(Long.class).single())
                .isEqualTo(20);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM reconciliation_reports WHERE NOT passed").query(Long.class).single())
                .isZero();
        assertLedgerConsistent();
    }

    @Test
    void feePendingMismatchFailsTheAgentAndMovesNothing() {
        cashOutRule(185, "0", 4000);
        AgentResponse agent = agent();
        CustomerResponse alice = customer("2000.00");
        cashOut(alice, agent, "1000.00");
        // Simulate drift: a balance edit outside the ledger.
        jdbc.sql("UPDATE accounts SET balance = balance + 1 WHERE id = :id").param("id", agent.feePendingAccountId()).update();

        RunSummary summary = settlementService.run(today());

        assertThat(summary.run().status()).isEqualTo("PARTIAL");
        assertThat(summary.run().agentsFailed()).isEqualTo(1);
        assertThat(summary.failures()).singleElement().asString()
                .startsWith("agent " + agent.agentId()).contains("AGENT_FEE_PENDING holds 19.50");
        assertThat(feePending(agent)).isEqualByComparingTo("19.50");
        assertThat(agentWallet(agent)).isEqualByComparingTo("1000.00");
        assertThat(jdbc.sql("SELECT COUNT(*) FROM agent_settlements").query(Long.class).single()).isZero();
    }

    @Test
    void databaseRejectsCashOutThatDoesNotPayTheAgentWallet() {
        AgentResponse agent = agent();
        CustomerResponse alice = customer("0");
        CustomerResponse bob = customer("0");

        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO transactions (id, txn_ref, txn_type, status, payer_account_id, payee_account_id,
                                                  agent_id, amount, fee_amount, agent_commission)
                        VALUES (uuidv7(), 'X', 'CASH_OUT', 'SUCCESS', :payer, :payee, :a, 10, 1, 0.5)""")
                .param("payer", alice.walletAccountId()).param("payee", bob.walletAccountId())
                .param("a", agent.agentId()).update())
                .hasMessageContaining("CASH_OUT must pay the wallet of agent");
        // Charges only on cash-outs.
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO transactions (id, txn_ref, txn_type, status, payer_account_id, payee_account_id,
                                                  amount, fee_amount)
                        VALUES (uuidv7(), 'X', 'P2P', 'SUCCESS', :payer, :payee, 10, 1)""")
                .param("payer", alice.walletAccountId()).param("payee", bob.walletAccountId()).update())
                .hasMessageContaining("check");
    }

    @Test
    void agentEndpointsOverHttp() {
        String json = MediaType.APPLICATION_JSON_VALUE;
        assertThat(mvc.post().uri("/api/v1/admin/cash-out-fee-rules").contentType(json)
                .content("{\"effectiveFrom\":\"2020-01-01\",\"feeBps\":185,\"agentShareBps\":4000}"))
                .hasStatus(CREATED);
        assertThat(mvc.post().uri("/api/v1/agents").contentType(json)
                .content("{\"agentCode\":\"AG1\",\"msisdn\":\"01900000001\",\"name\":\"Agent One\"}"))
                .hasStatus(CREATED);
        long agentId = jdbc.sql("SELECT id FROM agents WHERE agent_code = 'AG1'").query(Long.class).single();
        CustomerResponse alice = customer("0");

        assertThat(mvc.post().uri("/api/v1/admin/agent-float").contentType(json).header("Idempotency-Key", "f-1")
                .content("{\"agentId\":" + agentId + ",\"amount\":5000}"))
                .hasStatus(CREATED);
        assertThat(mvc.post().uri("/api/v1/agents/{id}/cash-in", agentId).contentType(json)
                .header("Idempotency-Key", "ci-1")
                .content("{\"customerMsisdn\":\"" + alice.msisdn() + "\",\"amount\":2000}"))
                .hasStatus(CREATED);
        assertThat(mvc.post().uri("/api/v1/payments/cash-out").contentType(json).header("Idempotency-Key", "co-1")
                .content("{\"payerCustomerId\":" + alice.customerId() + ",\"agentCode\":\"AG1\",\"amount\":1000}"))
                .hasStatus(CREATED).bodyJson()
                .hasPathSatisfying("$.fee", v -> v.assertThat().isEqualTo(18.5))
                .hasPathSatisfying("$.totalAmount", v -> v.assertThat().isEqualTo(1018.5));

        assertThat(mvc.get().uri("/api/v1/agents/{id}/balance", agentId)).hasStatusOk().bodyJson()
                .hasPathSatisfying("$.agentCode", v -> v.assertThat().isEqualTo("AG1"))
                .hasPathSatisfying("$.balance", v -> v.assertThat().isEqualTo(4000.0))   // 5000 - 2000 + 1000
                .hasPathSatisfying("$.unsettledCharges", v -> v.assertThat().isEqualTo(18.5))
                .hasPathSatisfying("$.pendingCommission", v -> v.assertThat().isEqualTo(7.4));
        assertThat(mvc.get().uri("/api/v1/agents/999999/balance")).hasStatus(NOT_FOUND)
                .bodyJson().hasPathSatisfying("$.code", v -> v.assertThat().isEqualTo("AGENT_NOT_FOUND"));
        assertThat(mvc.post().uri("/api/v1/agents").contentType(json)
                .content("{\"agentCode\":\"AG1\",\"msisdn\":\"01900000002\",\"name\":\"Dup\"}"))
                .hasStatus(CONFLICT);
        assertLedgerConsistent();
    }
}
