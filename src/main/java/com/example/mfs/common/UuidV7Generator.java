package com.example.mfs.common;

import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Random;
import java.util.UUID;

/**
 * RFC 9562 UUIDv7: 48-bit Unix-ms timestamp | version 7 | 12-bit counter | variant | 62 random bits.
 * <p>
 * Ids from one JVM are strictly increasing (the counter orders ids within a millisecond and a
 * backwards clock step never produces a smaller id). Across JVMs they are ordered to the
 * millisecond, up to clock skew.
 * <p>
 * {@code transactions} is range-partitioned on this id, so the id alone locates the partition
 * ({@link #lowerBound(Instant)} gives the first id of an instant). PostgreSQL compares uuids
 * byte-wise, i.e. unsigned; {@link UUID#compareTo} is signed, so never order these ids in Java
 * and expect the database order.
 */
@Component
public final class UuidV7Generator {

    /**
     * Ids are exposed through the API, so the random part must not be predictable.
     */
    private static final Random RANDOM = new SecureRandom();

    private long lastMillis = -1;
    private int counter;                       // 12 bits, keeps IDs ordered within a millisecond

    public UUID nextId() {
        long lsb = (RANDOM.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL)
                | 0x8000_0000_0000_0000L;      // variant 10
        return new UUID(nextMsb(), lsb);
    }

    private synchronized long nextMsb() {
        long now = System.currentTimeMillis();
        if (now > lastMillis) {
            lastMillis = now;
            counter = RANDOM.nextInt(1 << 11); // random start, leaves headroom to increment
        } else if (++counter > 0xFFF) {
            // same millisecond, or the clock moved backwards: keep the last timestamp and
            // increment so ids never go backwards; on counter overflow borrow the next millisecond
            lastMillis++;
            counter = RANDOM.nextInt(1 << 11);
        }
        return (lastMillis << 16)              // 48-bit timestamp
                | (0x7L << 12)                 // version 7
                | counter;                     // 12-bit counter
    }

    /**
     * Creation instant embedded in a v7 id (millisecond precision).
     */
    public static Instant timestamp(UUID id) {
        if (id.version() != 7) {
            throw new IllegalArgumentException("Not a UUIDv7: " + id);
        }
        return Instant.ofEpochMilli(id.getMostSignificantBits() >>> 16);
    }

    /**
     * Smallest possible id at {@code at} (truncated to the millisecond): every id generated at or
     * after {@code at} is {@code >=} this value in PostgreSQL order. Same as SQL {@code uuidv7_floor()}.
     */
    public static UUID lowerBound(Instant at) {
        return new UUID(at.toEpochMilli() << 16, 0L);
    }
}
