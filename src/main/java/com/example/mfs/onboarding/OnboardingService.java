package com.example.mfs.onboarding;

import com.example.mfs.MfsProperties;
import com.example.mfs.common.ApiException;
import com.example.mfs.common.Money;
import com.example.mfs.ledger.AccountRepository;
import com.example.mfs.ledger.AccountType;
import com.example.mfs.onboarding.OnboardingDtos.CreateCustomerRequest;
import com.example.mfs.onboarding.OnboardingDtos.CreateFeeRuleRequest;
import com.example.mfs.onboarding.OnboardingDtos.CreateMerchantRequest;
import com.example.mfs.onboarding.OnboardingDtos.CustomerResponse;
import com.example.mfs.onboarding.OnboardingDtos.FeeRuleResponse;
import com.example.mfs.onboarding.OnboardingDtos.MerchantResponse;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Objects;

@Service
public class OnboardingService {

    private final JdbcClient jdbc;
    private final AccountRepository accounts;
    private final MerchantRepository merchants;
    private final String currency;

    public OnboardingService(JdbcClient jdbc, AccountRepository accounts, MerchantRepository merchants,
                             MfsProperties props) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.merchants = merchants;
        this.currency = props.currency();
    }

    @Transactional
    public CustomerResponse createCustomer(CreateCustomerRequest req) {
        long customerId;
        try {
            customerId = jdbc.sql("""
                            INSERT INTO customers (msisdn, full_name, kyc_level) VALUES (:m, :n, :k) RETURNING id""")
                    .param("m", req.msisdn()).param("n", req.fullName())
                    .param("k", Objects.requireNonNullElse(req.kycLevel(), 1))
                    .query(Long.class).single();
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("CUSTOMER_EXISTS", "MSISDN already registered");
        }
        long wallet = accounts.insert("CUSTOMER", customerId, null, AccountType.WALLET, null, null, currency, false);
        return new CustomerResponse(customerId, req.msisdn(), wallet);
    }

    @Transactional
    public MerchantResponse createMerchant(CreateMerchantRequest req) {
        int buckets = Objects.requireNonNullElse(req.pendingBuckets(), 4);
        long merchantId;
        try {
            merchantId = jdbc.sql("""
                            INSERT INTO merchants (merchant_code, legal_name, settlement_cycle, payout_bank_code,
                                                   payout_account_no, min_payout_amount, reserve_bps, pending_buckets)
                            VALUES (:code, :name, :cycle, :bank, :acc, :min, :res, :b) RETURNING id""")
                    .param("code", req.merchantCode()).param("name", req.legalName())
                    .param("cycle", Objects.requireNonNullElse(req.settlementCycle(), "T+1"))
                    .param("bank", req.payoutBankCode()).param("acc", req.payoutAccountNo())
                    .param("min", Objects.requireNonNullElse(req.minPayoutAmount(), BigDecimal.ZERO))
                    .param("res", Objects.requireNonNullElse(req.reserveBps(), 0))
                    .param("b", buckets)
                    .query(Long.class).single();
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("MERCHANT_EXISTS", "Merchant code already registered");
        }
        // Header row groups the buckets and is never posted to.
        long header = accounts.insert("MERCHANT", null, merchantId, AccountType.MERCHANT_PENDING, null, null, currency, false);
        for (int b = 0; b < buckets; b++) {
            // Buckets may go negative: a refund after settlement debits pending, and the
            // merchant-level net (sum of buckets) is what settlement nets and HOLDs on.
            accounts.insert("MERCHANT", null, merchantId, AccountType.MERCHANT_PENDING, header, b, currency, true);
        }
        long available = accounts.insert("MERCHANT", null, merchantId, AccountType.MERCHANT_AVAILABLE, null, null, currency, false);
        long reserve = accounts.insert("MERCHANT", null, merchantId, AccountType.MERCHANT_RESERVE, null, null, currency, false);
        return new MerchantResponse(merchantId, req.merchantCode(), header, buckets, available, reserve);
    }

    @Transactional
    public FeeRuleResponse addFeeRule(long merchantId, CreateFeeRuleRequest req) {
        merchants.findById(merchantId)
                .orElseThrow(() -> ApiException.notFound("MERCHANT_NOT_FOUND", "Unknown merchant " + merchantId));
        BigDecimal fixed = Objects.requireNonNullElse(req.fixedFee(), Money.zero());
        try {
            long id = jdbc.sql("""
                            INSERT INTO merchant_fee_rules (merchant_id, effective_from, effective_to, mdr_bps, fixed_fee, tax_bps)
                            VALUES (:m, :from, :to, :mdr, :fixed, :tax) RETURNING id""")
                    .param("m", merchantId).param("from", req.effectiveFrom()).param("to", req.effectiveTo())
                    .param("mdr", req.mdrBps()).param("fixed", fixed)
                    .param("tax", Objects.requireNonNullElse(req.taxBps(), 0))
                    .query(Long.class).single();
            return new FeeRuleResponse(id);
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("FEE_RULE_OVERLAP", "Fee rule overlaps an existing rule or is invalid");
        }
    }
}
