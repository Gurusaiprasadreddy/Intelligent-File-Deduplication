package dedup;

/**
 * Cuts every N bytes. Fast, and good for in-place edits, but inserting a single byte shifts
 * every later boundary, so nothing after the insertion matches any more.
 */
final class FixedChunker extends Chunker {
    private final int size;

    FixedChunker(int size) {
        if (size < 1 || size > ContentDefinedChunker.MAX_AVERAGE) {
            throw new IllegalArgumentException("Chunk size out of range: " + size);
        }
        this.size = size;
    }

    @Override
    int maxChunkSize() {
        return size;
    }

    @Override
    int cut(byte[] buffer, int offset, int available) {
        return Math.min(size, available);
    }

    @Override
    String describe() {
        return "fixed-" + size;
    }
}
