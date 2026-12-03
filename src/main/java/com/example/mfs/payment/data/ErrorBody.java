package com.example.mfs.payment.data;

import java.util.UUID;

public record ErrorBody(
        String code,
        String message,
        UUID transactionId
) {
}
