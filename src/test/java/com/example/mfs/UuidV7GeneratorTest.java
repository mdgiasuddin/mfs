package com.example.mfs;

import com.example.mfs.common.UuidV7Generator;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UuidV7GeneratorTest {

    private final UuidV7Generator uuidV7Generator = new UuidV7Generator();

    /**
     * PostgreSQL orders uuids byte-wise, i.e. as unsigned 128-bit numbers.
     */
    private static int pgCompare(UUID a, UUID b) {
        int c = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return c != 0 ? c : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
    }

    @Test
    void versionAndVariant() {
        UUID id = uuidV7Generator.nextId();
        assertThat(id.version()).isEqualTo(7);
        assertThat(id.variant()).isEqualTo(2);
    }

    @Test
    void strictlyIncreasingAndUniqueWithinOneJvm() {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 100_000; i++) {   // many per millisecond: exercises the counter and its overflow
            ids.add(uuidV7Generator.nextId());
        }
        for (int i = 1; i < ids.size(); i++) {
            assertThat(pgCompare(ids.get(i - 1), ids.get(i))).isNegative();
        }
        assertThat(new HashSet<>(ids)).hasSize(ids.size());
    }

    @Test
    void timestampAndLowerBound() {
        Instant before = Instant.now();
        UUID id = uuidV7Generator.nextId();
        Instant ts = UuidV7Generator.timestamp(id);

        assertThat(ts).isBetween(before.minusMillis(1), Instant.now().plusMillis(5));
        assertThat(pgCompare(UuidV7Generator.lowerBound(ts), id)).isNegative();
        assertThat(pgCompare(UuidV7Generator.lowerBound(ts.plusMillis(1)), id)).isPositive();
        assertThatThrownBy(() -> UuidV7Generator.timestamp(UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
