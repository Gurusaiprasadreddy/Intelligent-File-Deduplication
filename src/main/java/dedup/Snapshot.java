package dedup;

import java.util.List;

/** The state of a directory at one moment. */
record Snapshot(String id, String source, String chunker, List<String> directories, List<FileEntry> files) {
    /** @param path relative to the source, with '/' separators */
    record FileEntry(String path, long size, long modifiedMillis, String hash, List<ChunkRef> chunks) {}

    long totalBytes() {
        return files.stream().mapToLong(FileEntry::size).sum();
    }
}
