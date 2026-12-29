package dedup;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Content-addressed storage on disk:
 * <pre>
 *   store/dedup-store           marker file
 *   store/objects/ab/abcd...    one file per unique chunk, named by its SHA-256
 *   store/metadata.db           which chunks make up which file (see MetadataDatabase)
 * </pre>
 */
final class ChunkStore {
    private static final String MARKER = "dedup-store";
    /** Keeps the temp files of two programs using the same store apart. */
    private static final long PROCESS_ID = ProcessHandle.current().pid();
    private static final String MARKER_TEXT = "dedup store format 1\n";

    private final Path root;
    private final Path objects;
    private final MetadataDatabase database;
    /** Chunks already confirmed present, to avoid asking the file system again. */
    private final Set<String> present = ConcurrentHashMap.newKeySet();

    private ChunkStore(Path root) throws IOException {
        this.root = root;
        this.objects = root.resolve("objects");
        Files.createDirectories(objects);
        this.database = new MetadataDatabase(root.resolve("metadata.db"));
        importLegacySnapshots();
    }

    static ChunkStore open(Path root) throws IOException {
        if (!Files.isRegularFile(root.resolve(MARKER))) {
            throw new IOException("Not a dedup store: " + root);
        }
        return new ChunkStore(root);
    }

    /** Refuses to turn a directory that already holds something else into a store. */
    static ChunkStore openOrCreate(Path root) throws IOException {
        if (!Files.exists(root.resolve(MARKER))) {
            Files.createDirectories(root);
            if (!isEmpty(root)) {
                throw new IOException("Directory is not empty and not a dedup store: " + root);
            }
            Files.writeString(root.resolve(MARKER), MARKER_TEXT);
        }
        return new ChunkStore(root);
    }

    /** Copies snapshots saved by version 1.0.0 into the database. The old files are left alone. */
    private void importLegacySnapshots() throws IOException {
        Path folder = root.resolve("snapshots");
        if (!Files.isDirectory(folder)) {
            return;
        }
        Set<String> known = new HashSet<>(database.snapshotIds());
        try (Stream<Path> paths = Files.list(folder)) {
            for (Path path : paths.sorted().toList()) {
                String name = path.getFileName().toString();
                if (name.endsWith(".txt")) {
                    String id = name.substring(0, name.length() - ".txt".length());
                    if (!known.contains(id)) {
                        database.save(LegacySnapshot.parse(id, Files.readAllLines(path)));
                    }
                }
            }
        }
    }

    static boolean isEmpty(Path directory) throws IOException {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.findAny().isEmpty();
        }
    }

    Path root() {
        return root;
    }

    private Path objectPath(String hash) {
        return objects.resolve(hash.substring(0, 2)).resolve(hash);
    }

    /**
     * Stores a chunk unless it is already there. Returns true if it was new. Safe to call from
     * several threads: for equal chunks, one thread writes and the others move on.
     */
    boolean put(String hash, byte[] buffer, int offset, int length) throws IOException {
        if (!present.add(hash)) {
            return false;
        }
        try {
            Path target = objectPath(hash);
            // The size check lets a backup repair a chunk that was truncated on disk.
            if (Files.exists(target) && Files.size(target) == length) {
                return false;
            }
            if (!Files.isDirectory(target.getParent())) {
                Files.createDirectories(target.getParent());
            }
            writeAtomically(target, buffer, offset, length);
            return true;
        } catch (IOException | RuntimeException e) {
            present.remove(hash);
            throw e;
        }
    }

    /** Reads a chunk and checks it against its name. */
    byte[] get(ChunkRef chunk) throws IOException {
        byte[] data;
        try {
            data = Files.readAllBytes(objectPath(chunk.hash()));
        } catch (NoSuchFileException e) {
            throw new IOException("Missing chunk " + chunk.hash(), e);
        }
        if (data.length != chunk.length() || !Hashes.of(data, 0, data.length).equals(chunk.hash())) {
            throw new IOException("Corrupt chunk " + chunk.hash());
        }
        return data;
    }

    /** Every stored chunk with its size on disk. */
    Map<String, Long> listChunks() throws IOException {
        Map<String, Long> chunks = new HashMap<>();
        try (Stream<Path> paths = Files.walk(objects)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                String name = path.getFileName().toString();
                if (name.length() == 64 && Files.isRegularFile(path)) {
                    chunks.put(name, Files.size(path));
                }
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        return chunks;
    }

    void save(Snapshot snapshot) throws IOException {
        database.save(snapshot);
    }

    /** Snapshot ids, oldest first (ids are UTC timestamps, so they sort by time). */
    List<String> snapshotIds() throws IOException {
        return database.snapshotIds();
    }

    /** @param id a snapshot id or "latest" */
    Snapshot load(String id) throws IOException {
        if (!id.equals("latest")) {
            return database.load(id);
        }
        List<String> ids = snapshotIds();
        if (ids.isEmpty()) {
            throw new IOException("The store has no snapshots");
        }
        return database.load(ids.getLast());
    }

    long metadataBytes() throws IOException {
        return database.sizeOnDisk();
    }

    /** Write-then-rename: a crash can leave a stray temp file, never a half-written object. */
    private static void writeAtomically(Path target, byte[] buffer, int offset, int length) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + "." + PROCESS_ID + ".part");
        try {
            try (OutputStream out = Files.newOutputStream(temp)) {
                out.write(buffer, offset, length);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
    }
}
