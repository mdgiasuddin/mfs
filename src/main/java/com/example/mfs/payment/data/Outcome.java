package com.example.mfs.payment.data;

import com.example.mfs.common.ApiException;

public record Outcome(
        PaymentResponse response,
        ApiException error
) {
}
