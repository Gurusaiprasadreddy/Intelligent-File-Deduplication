package dedup;

import java.util.Random;

/**
 * Content-defined chunking in the style of FastCDC. A rolling "gear" hash is updated per byte
 * and a chunk ends where selected bits of that hash are all zero. Boundaries therefore follow
 * the content, not the offset: after an insertion they line up again within a chunk or two.
 *
 * <p>Changing the gear table or masks moves every boundary, so new backups would stop matching
 * chunks that are already in a store.
 */
final class ContentDefinedChunker extends Chunker {
    static final int MIN_AVERAGE = 256;
    static final int MAX_AVERAGE = 16 * 1024 * 1024;

    /** One fixed pseudo-random number per byte value (java.util.Random's sequence is specified). */
    private static final long[] GEAR = new Random(0x5EED_CDCL).longs(256).toArray();

    private final int min;
    private final int average;
    private final int max;
    private final long strictMask;
    private final long looseMask;

    ContentDefinedChunker(int average) {
        if (average < MIN_AVERAGE || average > MAX_AVERAGE || Integer.bitCount(average) != 1) {
            throw new IllegalArgumentException(
                    "Average chunk size must be a power of two from 256 bytes to 16M, got " + average);
        }
        this.average = average;
        this.min = average / 4;
        this.max = average * 4;
        // A boundary is harder to hit before the average size and easier after it, which
        // keeps chunk sizes close to the average ("normalized chunking").
        int bits = Integer.numberOfTrailingZeros(average);
        this.strictMask = topBits(bits + 2);
        this.looseMask = topBits(bits - 2);
    }

    /** The top bits of the hash depend on the most bytes (up to the last 64). */
    private static long topBits(int count) {
        return -1L << (64 - count);
    }

    @Override
    int maxChunkSize() {
        return max;
    }

    @Override
    int cut(byte[] buffer, int offset, int available) {
        if (available <= min) {
            return available;
        }
        int limit = Math.min(available, max);
        int normal = Math.min(limit, average);
        long hash = 0;
        int i = min; // no boundary is allowed before min, so those bytes are not even hashed
        for (; i < normal; i++) {
            hash = (hash << 1) + GEAR[buffer[offset + i] & 0xFF];
            if ((hash & strictMask) == 0) {
                return i + 1;
            }
        }
        for (; i < limit; i++) {
            hash = (hash << 1) + GEAR[buffer[offset + i] & 0xFF];
            if ((hash & looseMask) == 0) {
                return i + 1;
            }
        }
        return limit;
    }

    @Override
    String describe() {
        return "cdc-" + average;
    }
}
