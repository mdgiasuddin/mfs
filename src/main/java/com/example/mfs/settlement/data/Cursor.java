package com.example.mfs.settlement.data;

import java.time.OffsetDateTime;

public record Cursor(
        long toSeq,
        OffsetDateTime cutoffAt
) {
}
