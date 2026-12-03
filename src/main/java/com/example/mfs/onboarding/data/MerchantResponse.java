package com.example.mfs.onboarding.data;


public record MerchantResponse(
        long merchantId,
        String merchantCode,
        long pendingHeaderAccountId,
        int pendingBuckets,
        long availableAccountId,
        long reserveAccountId
) {
}

