package com.example.mfs.balance;

import com.example.mfs.balance.BalanceService.CustomerBalance;
import com.example.mfs.balance.BalanceService.MerchantBalance;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class BalanceController {

    private final BalanceService balances;

    public BalanceController(BalanceService balances) {
        this.balances = balances;
    }

    /**
     * customerId would come from the authenticated principal in production.
     */
    @GetMapping("/customers/{customerId}/balance")
    public CustomerBalance customer(@PathVariable long customerId) {
        return balances.customer(customerId);
    }

    @GetMapping("/merchants/{merchantId}/balance")
    public MerchantBalance merchant(@PathVariable long merchantId) {
        return balances.merchant(merchantId);
    }
}
