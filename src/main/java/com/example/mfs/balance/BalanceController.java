package com.example.mfs.balance;

import com.example.mfs.balance.data.AgentBalance;
import com.example.mfs.balance.data.CustomerBalance;
import com.example.mfs.balance.data.MerchantBalance;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class BalanceController {

    private final BalanceService balanceService;

    public BalanceController(BalanceService balanceService) {
        this.balanceService = balanceService;
    }

    /**
     * customerId would come from the authenticated principal in production.
     */
    @GetMapping("/customers/{customerId}/balance")
    public CustomerBalance customer(@PathVariable long customerId) {
        return balanceService.customer(customerId);
    }

    @GetMapping("/merchants/{merchantId}/balance")
    public MerchantBalance merchant(@PathVariable long merchantId) {
        return balanceService.merchant(merchantId);
    }

    @GetMapping("/agents/{agentId}/balance")
    public AgentBalance agent(@PathVariable long agentId) {
        return balanceService.agent(agentId);
    }
}
