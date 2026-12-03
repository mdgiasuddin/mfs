package com.example.mfs.settlement.data;

import java.time.OffsetDateTime;

public record AgentCursor(
        long toSeq,
        OffsetDateTime cutoffAt
) {
}
