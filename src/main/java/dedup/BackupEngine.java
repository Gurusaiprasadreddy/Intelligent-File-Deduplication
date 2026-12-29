package dedup;

import dedup.FileScanner.ScannedFile;
import dedup.FileScanner.Skipped;
import dedup.Snapshot.FileEntry;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;

/** Backup, restore, verify and statistics on top of a {@link ChunkStore}. */
final class BackupEngine {
    private static final DateTimeFormatter ID_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC);

    record BackupResult(Snapshot snapshot, int newChunks, long newBytes, List<Skipped> skipped) {}

    private record StoredChunk(ChunkRef ref, boolean isNew) {}

    /** Either an entry or the reason the file was skipped. */
    private record FileResult(FileEntry entry, int newChunks, long newBytes, Skipped skipped) {}

    record VerifyResult(int checked, List<String> problems) {}

    /**
     * @param logicalBytes    size of all files in all snapshots, as if each were a full copy
     * @param fileLevelBytes  what storing each distinct whole file once would take
     * @param chunkBytes      what the chunks actually take
     */
    record Stats(int snapshots, int files, int chunks, long logicalBytes, long fileLevelBytes,
                 long chunkBytes, long metadataBytes) {}

    /** @param newBytes size of the chunks that no earlier snapshot uses */
    record HistoryPoint(String id, int files, long bytes, long newBytes) {}

    private final ChunkStore store;

    BackupEngine(ChunkStore store) {
        this.store = store;
    }

    BackupResult backup(Path source, Chunker chunker) throws IOException {
        FileScanner.Result scan = FileScanner.scan(source, store.root());
        Path root = source.toRealPath();
        List<Skipped> skipped = new ArrayList<>(scan.skipped());
        List<FileEntry> entries = new ArrayList<>();
        int newChunks = 0;
        long newBytes = 0;

        try (ParallelChunker worker = new ParallelChunker(ParallelChunker.defaultThreads())) {
            List<Future<FileResult>> results = new ArrayList<>();
            for (ScannedFile file : scan.files()) {
                Future<FileResult> result = worker.submit(file.size(), w -> storeFile(root, file, chunker, w));
                results.add(result);
                if (result.state() == Future.State.FAILED) {
                    break; // reported below; no point in reading the rest
                }
            }
            try {
                for (Future<FileResult> pending : results) {
                    FileResult result = ParallelChunker.await(pending);
                    if (result.skipped() != null) {
                        skipped.add(result.skipped());
                    } else {
                        entries.add(result.entry());
                        newChunks += result.newChunks();
                        newBytes += result.newBytes();
                    }
                }
            } finally {
                results.forEach(pending -> pending.cancel(false)); // only has an effect after a failure
            }
        }

        List<String> directories = scan.directories().stream().map(d -> relative(root, d)).toList();
        Snapshot snapshot = new Snapshot(nextId(), root.toString(), chunker.describe(), directories, entries);
        store.save(snapshot); // last, so a snapshot never refers to chunks that were not written
        return new BackupResult(snapshot, newChunks, newBytes, skipped);
    }

    private FileResult storeFile(Path root, ScannedFile file, Chunker chunker, ParallelChunker worker)
            throws IOException {
        InputStream in;
        try {
            in = Files.newInputStream(file.path());
        } catch (IOException e) { // locked, deleted or not permitted: back up the rest
            return new FileResult(null, 0, 0, new Skipped(file.path(), e.toString()));
        }
        // One pass over the file produces the chunks and the whole-file hash. Errors from here on
        // may come from the store itself (disk full), so they abort the backup.
        MessageDigest whole = Hashes.newDigest();
        List<StoredChunk> stored;
        try (in) {
            stored = worker.process(in, chunker, whole, (buffer, offset, length) -> {
                String hash = Hashes.of(buffer, offset, length);
                return new StoredChunk(new ChunkRef(hash, length), store.put(hash, buffer, offset, length));
            });
        }
        long size = 0; // the size actually read, in case the file changed since the scan
        int newChunks = 0;
        long newBytes = 0;
        for (StoredChunk chunk : stored) {
            size += chunk.ref().length();
            if (chunk.isNew()) {
                newChunks++;
                newBytes += chunk.ref().length();
            }
        }
        FileEntry entry = new FileEntry(relative(root, file.path()), size, file.modifiedMillis(),
                Hashes.hex(whole.digest()), stored.stream().map(StoredChunk::ref).toList());
        return new FileResult(entry, newChunks, newBytes, null);
    }

    /** Rebuilds a snapshot, checking every chunk and every finished file against its hash. */
    void restore(Snapshot snapshot, Path target) throws IOException {
        Files.createDirectories(target);
        if (!ChunkStore.isEmpty(target)) {
            throw new IOException("Restore target is not empty: " + target);
        }
        Path root = target.toRealPath();
        for (String directory : snapshot.directories()) {
            Files.createDirectories(resolveInside(root, directory));
        }
        try (ParallelChunker worker = new ParallelChunker(ParallelChunker.defaultThreads())) {
            List<Future<Path>> results = new ArrayList<>();
            for (FileEntry file : snapshot.files()) {
                results.add(worker.submit(file.size(), w -> restoreFile(root, file)));
            }
            try {
                for (Future<Path> result : results) {
                    ParallelChunker.await(result);
                }
            } finally {
                results.forEach(result -> result.cancel(false)); // only has an effect after a failure
            }
        }
    }

    private Path restoreFile(Path root, FileEntry file) throws IOException {
        Path path = resolveInside(root, file.path());
        Files.createDirectories(path.getParent());
        MessageDigest whole = Hashes.newDigest();
        try (OutputStream out = Files.newOutputStream(path)) {
            for (ChunkRef chunk : file.chunks()) {
                byte[] data = store.get(chunk);
                whole.update(data);
                out.write(data);
            }
        } catch (IOException e) {
            throw new IOException("Cannot restore " + file.path() + ": " + e.getMessage(), e);
        }
        if (!Hashes.hex(whole.digest()).equals(file.hash())) {
            throw new IOException("Restored file does not match its hash: " + file.path());
        }
        Files.setLastModifiedTime(path, FileTime.fromMillis(file.modifiedMillis()));
        return path;
    }

    /** Re-reads every chunk that any snapshot needs. */
    VerifyResult verify() throws IOException {
        Set<ChunkRef> checked = new HashSet<>();
        List<String> problems = new ArrayList<>();
        for (String id : store.snapshotIds()) {
            for (FileEntry file : store.load(id).files()) {
                for (ChunkRef chunk : file.chunks()) {
                    if (checked.add(chunk)) {
                        try {
                            store.get(chunk);
                        } catch (IOException e) {
                            problems.add(e.getMessage() + " (first used by " + file.path() + " in " + id + ")");
                        }
                    }
                }
            }
        }
        return new VerifyResult(checked.size(), problems);
    }

    Stats stats() throws IOException {
        List<String> ids = store.snapshotIds();
        Map<String, Long> distinctFiles = new HashMap<>();
        long logical = 0;
        int files = 0;
        for (String id : ids) {
            Snapshot snapshot = store.load(id);
            logical += snapshot.totalBytes();
            files += snapshot.files().size();
            snapshot.files().forEach(f -> distinctFiles.put(f.hash(), f.size()));
        }
        Map<String, Long> chunks = store.listChunks();
        return new Stats(ids.size(), files, chunks.size(), logical, sum(distinctFiles), sum(chunks),
                store.metadataBytes());
    }

    /** What each snapshot added, oldest first. */
    List<HistoryPoint> history() throws IOException {
        Set<ChunkRef> seen = new HashSet<>();
        List<HistoryPoint> points = new ArrayList<>();
        for (String id : store.snapshotIds()) {
            Snapshot snapshot = store.load(id);
            long added = 0;
            for (FileEntry file : snapshot.files()) {
                for (ChunkRef chunk : file.chunks()) {
                    if (seen.add(chunk)) {
                        added += chunk.length();
                    }
                }
            }
            points.add(new HistoryPoint(id, snapshot.files().size(), snapshot.totalBytes(), added));
        }
        return points;
    }

    private static long sum(Map<String, Long> sizes) {
        return sizes.values().stream().mapToLong(Long::longValue).sum();
    }

    private String nextId() throws IOException {
        List<String> existing = store.snapshotIds();
        Instant time = Instant.now();
        while (existing.contains(ID_FORMAT.format(time))) {
            time = time.plusMillis(1);
        }
        return ID_FORMAT.format(time);
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
    }

    /** Stops a tampered snapshot from writing outside the target ("../../evil"). */
    private static Path resolveInside(Path root, String relative) throws IOException {
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root) || path.equals(root)) {
            throw new IOException("Unsafe path in snapshot: " + relative);
        }
        return path;
    }
}
