package dedup;

import java.io.IOException;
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
import java.util.stream.Stream;

/**
 * Content-addressed storage on disk:
 * <pre>
 *   store/dedup-store           marker file
 *   store/objects/ab/abcd...    one file per unique chunk, named by its SHA-256
 *   store/snapshots/ID.txt      which chunks make up which file
 * </pre>
 */
final class ChunkStore {
    private static final String MARKER = "dedup-store";
    private static final String MARKER_TEXT = "dedup store format 1\n";

    private final Path root;
    private final Path objects;
    private final Path snapshots;
    /** Chunks already confirmed present, to avoid asking the file system again. */
    private final Set<String> present = new HashSet<>();

    private ChunkStore(Path root) {
        this.root = root;
        this.objects = root.resolve("objects");
        this.snapshots = root.resolve("snapshots");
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
        ChunkStore store = new ChunkStore(root);
        Files.createDirectories(store.objects);
        Files.createDirectories(store.snapshots);
        return store;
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

    /** Stores a chunk unless it is already there. Returns true if it was new. */
    boolean put(String hash, byte[] buffer, int offset, int length) throws IOException {
        if (present.contains(hash)) {
            return false;
        }
        Path target = objectPath(hash);
        // The size check lets a backup repair a chunk that was truncated on disk.
        boolean isNew = !Files.exists(target) || Files.size(target) != length;
        if (isNew) {
            Files.createDirectories(target.getParent());
            writeAtomically(target, temp -> {
                try (var out = Files.newOutputStream(temp)) {
                    out.write(buffer, offset, length);
                }
            });
        }
        present.add(hash);
        return isNew;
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
        writeAtomically(snapshotPath(snapshot.id()), temp -> Files.write(temp, snapshot.toLines()));
    }

    /** Snapshot ids, oldest first (ids are UTC timestamps, so they sort by time). */
    List<String> snapshotIds() throws IOException {
        try (Stream<Path> paths = Files.list(snapshots)) {
            return paths.map(p -> p.getFileName().toString())
                    .filter(name -> name.endsWith(".txt"))
                    .map(name -> name.substring(0, name.length() - ".txt".length()))
                    .sorted()
                    .toList();
        }
    }

    /** @param id a snapshot id or "latest" */
    Snapshot load(String id) throws IOException {
        List<String> ids = snapshotIds();
        if (ids.isEmpty()) {
            throw new IOException("The store has no snapshots");
        }
        String resolved = id.equals("latest") ? ids.getLast() : id;
        if (!ids.contains(resolved)) {
            throw new IOException("No such snapshot: " + id);
        }
        return Snapshot.parse(resolved, Files.readAllLines(snapshotPath(resolved)));
    }

    long snapshotBytes() throws IOException {
        long total = 0;
        for (String id : snapshotIds()) {
            total += Files.size(snapshotPath(id));
        }
        return total;
    }

    private Path snapshotPath(String id) {
        return snapshots.resolve(id + ".txt");
    }

    private interface Writer {
        void writeTo(Path temp) throws IOException;
    }

    /** Write-then-rename: a crash can leave a stray temp file, never a half-written object. */
    private static void writeAtomically(Path target, Writer writer) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), "tmp-", ".part");
        try {
            writer.writeTo(temp);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
