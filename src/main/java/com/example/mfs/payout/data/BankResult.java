package com.example.mfs.payout.data;

public record BankResult(
        Status status,
        String bankReference,
        String error
) {
}
