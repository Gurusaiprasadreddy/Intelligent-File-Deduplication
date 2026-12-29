package dedup;

import dedup.FileScanner.ScannedFile;
import dedup.FileScanner.Skipped;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Finds identical files while reading as little as possible. Each stage only looks at files
 * that are still tied after the one before it:
 * <ol>
 *   <li>size (no file is opened)</li>
 *   <li>hash of the first 4 KiB</li>
 *   <li>hash of the whole file</li>
 * </ol>
 */
final class DuplicateFinder {
    static final int PREFIX_SIZE = 4096;

    record Group(String hash, long size, List<ScannedFile> files) {
        /** Bytes that would be freed by keeping one copy. */
        long wastedBytes() {
            return size * (files.size() - 1);
        }
    }

    /** @param fullyHashed how many files had to be read completely in the last stage */
    record Result(List<Group> groups, int prefixHashed, int fullyHashed, List<Skipped> skipped) {
        long wastedBytes() {
            return groups.stream().mapToLong(Group::wastedBytes).sum();
        }
    }

    private interface Hasher {
        String hash(ScannedFile file) throws IOException;
    }

    private record Key(long size, String hash) implements Comparable<Key> {
        @Override
        public int compareTo(Key other) {
            int bySize = Long.compare(size, other.size);
            return bySize != 0 ? bySize : hash.compareTo(other.hash);
        }
    }

    private DuplicateFinder() {}

    static Result find(Collection<ScannedFile> files) throws InterruptedException {
        List<Skipped> skipped = new ArrayList<>();
        List<Group> groups = new ArrayList<>();
        // Few threads on purpose: beyond this the disk is the bottleneck, not the CPU.
        int threads = Math.min(4, Runtime.getRuntime().availableProcessors());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            Map<Key, List<ScannedFile>> bySize = new TreeMap<>();
            for (ScannedFile file : files) {
                if (file.size() > 0) { // empty files are all "equal" but waste nothing
                    bySize.computeIfAbsent(new Key(file.size(), ""), k -> new ArrayList<>()).add(file);
                }
            }
            List<ScannedFile> sameSize = tied(bySize);
            Map<Key, List<ScannedFile>> byPrefix =
                    groupByHash(sameSize, f -> Hashes.ofPrefix(f.path(), PREFIX_SIZE), pool, skipped);

            // For a file that fits in the prefix, the prefix hash already covers everything.
            List<ScannedFile> large = new ArrayList<>();
            byPrefix.forEach((key, tiedFiles) -> {
                if (tiedFiles.size() > 1) {
                    if (key.size() <= PREFIX_SIZE) {
                        groups.add(new Group(key.hash(), key.size(), tiedFiles));
                    } else {
                        large.addAll(tiedFiles);
                    }
                }
            });
            groupByHash(large, f -> Hashes.ofFile(f.path()), pool, skipped).forEach((key, same) -> {
                if (same.size() > 1) {
                    groups.add(new Group(key.hash(), key.size(), same));
                }
            });
            groups.sort(Comparator.comparingLong(Group::wastedBytes).reversed());
            return new Result(groups, sameSize.size(), large.size(), skipped);
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<ScannedFile> tied(Map<Key, List<ScannedFile>> groups) {
        return groups.values().stream().filter(g -> g.size() > 1).flatMap(List::stream).toList();
    }

    private static Map<Key, List<ScannedFile>> groupByHash(
            List<ScannedFile> files, Hasher hasher, ExecutorService pool, List<Skipped> skipped)
            throws InterruptedException {
        List<Future<String>> hashes = new ArrayList<>();
        for (ScannedFile file : files) {
            hashes.add(pool.submit(() -> hasher.hash(file)));
        }
        Map<Key, List<ScannedFile>> groups = new TreeMap<>();
        for (int i = 0; i < files.size(); i++) {
            ScannedFile file = files.get(i);
            try {
                groups.computeIfAbsent(new Key(file.size(), hashes.get(i).get()), k -> new ArrayList<>()).add(file);
            } catch (ExecutionException e) {
                skipped.add(new Skipped(file.path(), e.getCause().toString()));
            }
        }
        return groups;
    }
}
