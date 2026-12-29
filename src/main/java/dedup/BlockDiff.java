package dedup;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Compares two versions of a file by their chunks. A chunk that exists anywhere in the other
 * version counts as unchanged, even if it moved, because it would not be stored again.
 */
record BlockDiff(long oldBytes, long newBytes, List<Range> added, List<Range> removed) {
    /** Adjacent changed blocks, merged. {@code added} offsets are in the new file, {@code removed} in the old. */
    record Range(long offset, long length, int blocks) {}

    static BlockDiff between(List<ChunkRef> before, List<ChunkRef> after) {
        return new BlockDiff(total(before), total(after), missingFrom(before, after), missingFrom(after, before));
    }

    long addedBytes() {
        return added.stream().mapToLong(Range::length).sum();
    }

    long removedBytes() {
        return removed.stream().mapToLong(Range::length).sum();
    }

    long reusedBytes() {
        return newBytes - addedBytes();
    }

    private static long total(List<ChunkRef> chunks) {
        return chunks.stream().mapToLong(ChunkRef::length).sum();
    }

    private static List<Range> missingFrom(List<ChunkRef> reference, List<ChunkRef> chunks) {
        Set<ChunkRef> known = new HashSet<>(reference);
        List<Range> ranges = new ArrayList<>();
        long offset = 0;
        for (ChunkRef chunk : chunks) {
            if (!known.contains(chunk)) {
                Range last = ranges.isEmpty() ? null : ranges.getLast();
                if (last != null && last.offset() + last.length() == offset) {
                    ranges.set(ranges.size() - 1,
                            new Range(last.offset(), last.length() + chunk.length(), last.blocks() + 1));
                } else {
                    ranges.add(new Range(offset, chunk.length(), 1));
                }
            }
            offset += chunk.length();
        }
        return ranges;
    }
}
