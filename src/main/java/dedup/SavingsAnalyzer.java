package dedup;

import dedup.FileScanner.ScannedFile;
import dedup.FileScanner.Skipped;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;

/** Measures what each strategy would save on a set of files, without storing anything. */
final class SavingsAnalyzer {
    record Row(String strategy, int units, long storedBytes, long millis) {}

    record Result(long logicalBytes, List<Row> rows, DuplicateFinder.Result duplicates, List<Skipped> skipped) {}

    private SavingsAnalyzer() {}

    static Result analyze(List<ScannedFile> files, int averageChunkSize) throws InterruptedException {
        long logical = files.stream().mapToLong(ScannedFile::size).sum();
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("no dedup", files.size(), logical, 0));

        long start = System.nanoTime();
        DuplicateFinder.Result duplicates = DuplicateFinder.find(files);
        List<Skipped> skipped = new ArrayList<>(duplicates.skipped());
        int redundant = duplicates.groups().stream().mapToInt(g -> g.files().size() - 1).sum();
        rows.add(new Row("whole file", files.size() - redundant, logical - duplicates.wastedBytes(),
                millisSince(start)));

        try (ParallelChunker worker = new ParallelChunker(ParallelChunker.defaultThreads())) {
            for (String kind : List.of("fixed", "cdc")) {
                Chunker chunker = Chunker.create(kind, averageChunkSize);
                start = System.nanoTime();
                Set<ChunkRef> unique = new HashSet<>();
                List<Future<List<ChunkRef>>> results = new ArrayList<>();
                for (ScannedFile file : files) {
                    results.add(worker.submit(file.size(), w -> w.chunks(file.path(), chunker)));
                }
                for (int i = 0; i < files.size(); i++) {
                    ScannedFile file = files.get(i);
                    try {
                        unique.addAll(ParallelChunker.await(results.get(i)));
                    } catch (IOException e) {
                        if (skipped.stream().noneMatch(s -> s.path().equals(file.path()))) {
                            skipped.add(new Skipped(file.path(), e.toString()));
                        }
                    }
                }
                long stored = unique.stream().mapToLong(ChunkRef::length).sum();
                rows.add(new Row(chunker.describe(), unique.size(), stored, millisSince(start)));
            }
        }
        return new Result(logical, rows, duplicates, skipped);
    }

    private static long millisSince(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }
}
