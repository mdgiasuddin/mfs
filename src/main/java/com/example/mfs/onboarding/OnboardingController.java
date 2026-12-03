package com.example.mfs.onboarding;

import com.example.mfs.onboarding.data.AgentResponse;
import com.example.mfs.onboarding.data.CreateAgentRequest;
import com.example.mfs.onboarding.data.CreateCashOutFeeRuleRequest;
import com.example.mfs.onboarding.data.CreateCustomerRequest;
import com.example.mfs.onboarding.data.CreateFeeRuleRequest;
import com.example.mfs.onboarding.data.CreateMerchantRequest;
import com.example.mfs.onboarding.data.CustomerResponse;
import com.example.mfs.onboarding.data.FeeRuleResponse;
import com.example.mfs.onboarding.data.MerchantResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.http.HttpStatus.CREATED;

@RestController
@RequestMapping("/api/v1")
public class OnboardingController {

    private final OnboardingService onboardingService;

    public OnboardingController(OnboardingService onboardingService) {
        this.onboardingService = onboardingService;
    }

    @PostMapping("/customers")
    @ResponseStatus(CREATED)
    public CustomerResponse createCustomer(@Valid @RequestBody CreateCustomerRequest req) {
        return onboardingService.createCustomer(req);
    }

    @PostMapping("/merchants")
    @ResponseStatus(CREATED)
    public MerchantResponse createMerchant(@Valid @RequestBody CreateMerchantRequest req) {
        return onboardingService.createMerchant(req);
    }

    @PostMapping("/agents")
    @ResponseStatus(CREATED)
    public AgentResponse createAgent(@Valid @RequestBody CreateAgentRequest req) {
        return onboardingService.createAgent(req);
    }

    @PostMapping("/admin/cash-out-fee-rules")
    @ResponseStatus(CREATED)
    public FeeRuleResponse addCashOutFeeRule(@Valid @RequestBody CreateCashOutFeeRuleRequest req) {
        return onboardingService.addCashOutFeeRule(req);
    }

    @PostMapping("/merchants/{merchantId}/fee-rules")
    @ResponseStatus(CREATED)
    public FeeRuleResponse addFeeRule(@PathVariable long merchantId, @Valid @RequestBody CreateFeeRuleRequest req) {
        return onboardingService.addFeeRule(merchantId, req);
    }
}
