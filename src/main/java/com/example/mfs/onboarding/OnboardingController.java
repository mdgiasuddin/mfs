package com.example.mfs.onboarding;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import com.example.mfs.onboarding.OnboardingDtos.CreateCustomerRequest;
import com.example.mfs.onboarding.OnboardingDtos.CreateFeeRuleRequest;
import com.example.mfs.onboarding.OnboardingDtos.CreateMerchantRequest;
import com.example.mfs.onboarding.OnboardingDtos.CustomerResponse;
import com.example.mfs.onboarding.OnboardingDtos.FeeRuleResponse;
import com.example.mfs.onboarding.OnboardingDtos.MerchantResponse;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1")
public class OnboardingController {

    private final OnboardingService service;

    public OnboardingController(OnboardingService service) {
        this.service = service;
    }

    @PostMapping("/customers")
    @ResponseStatus(HttpStatus.CREATED)
    public CustomerResponse createCustomer(@Valid @RequestBody CreateCustomerRequest req) {
        return service.createCustomer(req);
    }

    @PostMapping("/merchants")
    @ResponseStatus(HttpStatus.CREATED)
    public MerchantResponse createMerchant(@Valid @RequestBody CreateMerchantRequest req) {
        return service.createMerchant(req);
    }

    @PostMapping("/merchants/{merchantId}/fee-rules")
    @ResponseStatus(HttpStatus.CREATED)
    public FeeRuleResponse addFeeRule(@PathVariable long merchantId, @Valid @RequestBody CreateFeeRuleRequest req) {
        return service.addFeeRule(merchantId, req);
    }
}
