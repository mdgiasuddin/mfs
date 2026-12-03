package com.example.mfs.payment.data;

public record Stored(
        String status,
        int responseCode,
        String responseBody
) {
    public boolean completed() {
        return "COMPLETED".equals(status);
    }
}
