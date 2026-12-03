package com.example.mfs.payout.data;

public record ProcessSummary(
        int claimed,
        int confirmed,
        int pending,
        int failed,
        int cancelled
) {
}
