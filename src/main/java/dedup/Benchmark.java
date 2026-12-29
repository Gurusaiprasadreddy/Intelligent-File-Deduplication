package dedup;

import dedup.FileScanner.ScannedFile;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;

/** Compares chunk sizes, fixed-size against content-defined chunking, and one thread against many. */
final class Benchmark {
    static final List<Integer> SIZES = List.of(4 << 10, 16 << 10, 64 << 10, 256 << 10, 1 << 20);
    private static final int RUNS = 2;

    record Row(String chunker, int chunkSize, int chunks, long storedBytes, long singleNanos, long parallelNanos) {
        double speedup() {
            return (double) singleNanos / parallelNanos;
        }

        double parallelMiBPerSecond(long bytes) {
            return bytes / 1048576.0 / (parallelNanos / 1e9);
        }
    }

    record Result(int files, long bytes, int threads, List<Row> rows) {}

    private Benchmark() {}

    /** Any unreadable file stops the benchmark, because the rows would not be comparable. */
    static Result run(List<ScannedFile> files, int threads) throws IOException {
        long bytes = files.stream().mapToLong(ScannedFile::size).sum();
        List<Row> rows = new ArrayList<>();
        try (ParallelChunker single = new ParallelChunker(1); ParallelChunker parallel = new ParallelChunker(threads)) {
            // An untimed pass first: it warms up the JVM and the file cache, so the disk does
            // not make whichever configuration runs first look slow.
            for (String kind : List.of("fixed", "cdc")) {
                chunkAll(files, Chunker.create(kind, SIZES.getFirst()), parallel);
            }
            for (int size : SIZES) {
                for (String kind : List.of("fixed", "cdc")) {
                    Chunker chunker = Chunker.create(kind, size);
                    long singleBest = Long.MAX_VALUE;
                    long parallelBest = Long.MAX_VALUE;
                    Set<ChunkRef> unique = Set.of();
                    for (int run = 0; run < RUNS; run++) {
                        long start = System.nanoTime();
                        chunkAll(files, chunker, single);
                        long middle = System.nanoTime();
                        unique = chunkAll(files, chunker, parallel);
                        singleBest = Math.min(singleBest, middle - start);
                        parallelBest = Math.min(parallelBest, System.nanoTime() - middle);
                    }
                    long stored = unique.stream().mapToLong(ChunkRef::length).sum();
                    rows.add(new Row(kind, size, unique.size(), stored, singleBest, parallelBest));
                }
            }
        }
        return new Result(files.size(), bytes, threads, rows);
    }

    private static Set<ChunkRef> chunkAll(List<ScannedFile> files, Chunker chunker, ParallelChunker worker)
            throws IOException {
        Set<ChunkRef> unique = new HashSet<>();
        List<Future<List<ChunkRef>>> results = new ArrayList<>();
        for (ScannedFile file : files) {
            results.add(worker.submit(file.size(), w -> w.chunks(file.path(), chunker)));
        }
        for (Future<List<ChunkRef>> result : results) {
            unique.addAll(ParallelChunker.await(result));
        }
        return unique;
    }
}
