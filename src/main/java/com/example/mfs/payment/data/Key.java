package com.example.mfs.payment.data;

public record Key(
        String clientType,
        long clientId,
        String idempotencyKey
) {
}
