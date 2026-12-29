package dedup;

import dedup.FileScanner.Skipped;
import java.awt.Desktop;
import java.io.IOException;
import java.net.BindException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

/** Command line entry point. Exit codes: 0 ok, 1 failed, 2 finished but some files were skipped. */
public final class Main {
    private static final String USAGE = """
            Usage: dedup <command> [options]

              scan <dir>                     list identical files (read-only)
              analyze <dir>                  compare the savings of each strategy (read-only)
              diff <old-file> <new-file>     show which blocks of a file changed (read-only)

              backup <dir> <store>           save a deduplicated snapshot of a directory
              list <store>                   list snapshots
              changes <store> [<old> <new>]  compare two snapshots (default: the last two)
              restore <store> <id|latest> <target-dir>
              verify <store>                 re-read the chunks and check their hashes
              stats <store>                  storage savings across all snapshots
              benchmark <dir>                time chunk sizes, chunkers and threads (read-only)

              app                            open the desktop application
              dashboard                      open the visual dashboard in your browser

            Options for analyze, diff and backup:
              --size <n>       average chunk size, such as 4K or 1M (default 16K)
            Options for diff and backup:
              --chunker <c>    cdc (default) or fixed
            Options for scan, analyze, benchmark and stats:
              --csv <file.csv> also save the report as CSV
            Options for dashboard:
              --port <n>       default 8080
              --no-open        do not open a browser
            """;
    private static final int DEFAULT_CHUNK_SIZE = 16 * 1024;
    private static final int MAX_LISTED = 20;

    private static final class UsageException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    private Main() {}

    public static void main(String[] args) throws InterruptedException {
        System.exit(run(args));
    }

    static int run(String... args) throws InterruptedException {
        try {
            return dispatch(args);
        } catch (UsageException e) {
            System.err.println("Error: " + e.getMessage() + "\n\n" + USAGE);
        } catch (IllegalArgumentException | IOException e) {
            System.err.println("Error: " + describe(e));
        }
        return 1;
    }

    /** File system exceptions often carry only a path as their message, so name the type too. */
    static String describe(Exception e) {
        return e instanceof IllegalArgumentException || e.getClass() == IOException.class
                ? e.getMessage() : e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    private static int dispatch(String[] args) throws IOException, InterruptedException {
        if (args.length == 0 || Set.of("help", "--help", "-h").contains(args[0])) {
            System.out.print(USAGE);
            return args.length == 0 ? 1 : 0;
        }
        if (args[0].equals("dashboard")) {
            return dashboard(args);
        }
        List<String> operands = new ArrayList<>();
        int size = DEFAULT_CHUNK_SIZE;
        String chunker = "cdc";
        Path csv = null;
        for (int i = 1; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                boolean chunks = Set.of("analyze", "diff", "backup").contains(args[0]);
                if (i + 1 == args.length) {
                    throw new UsageException("Missing value for " + args[i]);
                }
                if (args[i].equals("--size") && chunks) {
                    size = parseSize(args[++i]);
                } else if (args[i].equals("--chunker") && chunks && !args[0].equals("analyze")) {
                    chunker = args[++i];
                } else if (args[i].equals("--csv") && Set.of("scan", "analyze", "benchmark", "stats").contains(args[0])) {
                    csv = Path.of(args[++i]);
                } else {
                    throw new UsageException("Option " + args[i] + " is not valid for " + args[0]);
                }
            } else {
                operands.add(args[i]);
            }
        }
        int count = operands.size();
        boolean valid = switch (args[0]) {
            case "scan", "analyze", "benchmark", "list", "verify", "stats" -> count == 1;
            case "app" -> count == 0;
            case "diff", "backup" -> count == 2;
            case "changes" -> count == 1 || count == 3;
            case "restore" -> count == 3;
            default -> throw new UsageException("Unknown command '" + args[0] + "'");
        };
        if (!valid) {
            throw new UsageException("Wrong number of arguments for " + args[0]);
        }
        if (args[0].equals("app")) {
            DesktopApp.open();
            return 0;
        }
        Path first = Path.of(operands.getFirst());
        return switch (args[0]) {
            case "scan" -> scan(first, csv);
            case "analyze" -> analyze(first, size, csv);
            case "benchmark" -> benchmark(first, csv);
            case "diff" -> diff(first, Path.of(operands.get(1)), Chunker.create(chunker, size));
            case "backup" -> backup(first, Path.of(operands.get(1)), Chunker.create(chunker, size));
            case "list" -> list(first);
            case "changes" -> changes(first, operands);
            case "restore" -> restore(first, operands.get(1), Path.of(operands.get(2)));
            case "verify" -> verify(first);
            default -> stats(first, csv);
        };
    }

    private static int scan(Path dir, Path csv) throws IOException, InterruptedException {
        FileScanner.Result scan = FileScanner.scan(dir, null);
        DuplicateFinder.Result result = DuplicateFinder.find(scan.files());
        save(Report.duplicates(result), csv);
        int number = 0;
        for (DuplicateFinder.Group group : result.groups()) {
            print("Group %d: %d copies of %s, wasting %s  [sha256 %s]", ++number, group.files().size(),
                    bytes(group.size()), bytes(group.wastedBytes()), group.hash().substring(0, 12));
            group.files().forEach(f -> print("  %s", f.path()));
        }
        print("");
        print("Files scanned     %d (%s)", scan.files().size(), bytes(scan.totalBytes()));
        print("Read in full      %d (size and first 4 KiB ruled out the rest)", result.fullyHashed());
        print("Duplicate groups  %d", result.groups().size());
        print("Reclaimable       %s (%s)", bytes(result.wastedBytes()),
                percent(result.wastedBytes(), scan.totalBytes()));
        return reportSkipped(join(scan.skipped(), result.skipped()));
    }

    private static int analyze(Path dir, int size, Path csv) throws IOException, InterruptedException {
        FileScanner.Result scan = FileScanner.scan(dir, null);
        SavingsAnalyzer.Result result = SavingsAnalyzer.analyze(scan.files(), size);
        save(Report.savings(result), csv);
        print("%d files, %s", scan.files().size(), bytes(result.logicalBytes()));
        print("");
        print("%-16s %10s %12s %9s %9s", "Strategy", "Units", "Stored", "Saved", "Time");
        for (SavingsAnalyzer.Row row : result.rows()) {
            print("%-16s %10d %12s %9s %6d ms", row.strategy(), row.units(), bytes(row.storedBytes()),
                    percent(result.logicalBytes() - row.storedBytes(), result.logicalBytes()), row.millis());
        }
        return reportSkipped(join(scan.skipped(), result.skipped()));
    }

    private static int benchmark(Path dir, Path csv) throws IOException {
        FileScanner.Result scan = FileScanner.scan(dir, null);
        if (scan.totalBytes() == 0) {
            throw new IOException("Nothing to measure: no data in " + dir);
        }
        Benchmark.Result result = Benchmark.run(scan.files(), ParallelChunker.defaultThreads());
        save(Report.benchmark(result), csv);
        print("%d files, %s, %d threads", result.files(), bytes(result.bytes()), result.threads());
        print("");
        print("%-8s %10s %9s %11s %7s %11s %11s %8s %12s", "Chunker", "Size", "Chunks", "Stored", "Saved",
                "1 thread", "Parallel", "Speedup", "Throughput");
        for (Benchmark.Row row : result.rows()) {
            print("%-8s %10s %9d %11s %7s %8.0f ms %8.0f ms %7.1fx %6.0f MiB/s", row.chunker(), bytes(row.chunkSize()),
                    row.chunks(), bytes(row.storedBytes()), percent(result.bytes() - row.storedBytes(), result.bytes()),
                    row.singleNanos() / 1e6, row.parallelNanos() / 1e6, row.speedup(),
                    row.parallelMiBPerSecond(result.bytes()));
        }
        return reportSkipped(scan.skipped());
    }

    private static void save(Report report, Path csv) throws IOException {
        if (csv != null) {
            report.save(csv);
            System.err.println("Saved " + csv);
        }
    }

    private static int diff(Path before, Path after, Chunker chunker) throws IOException {
        BlockDiff diff = BlockDiff.between(ChunkRef.ofFile(before, chunker), ChunkRef.ofFile(after, chunker));
        print("Chunker           %s", chunker.describe());
        print("Old / new size    %s / %s", bytes(diff.oldBytes()), bytes(diff.newBytes()));
        print("Reused blocks     %s (%s of the new file)", bytes(diff.reusedBytes()),
                percent(diff.reusedBytes(), diff.newBytes()));
        print("New blocks        %s", bytes(diff.addedBytes()));
        print("Dropped blocks    %s", bytes(diff.removedBytes()));
        printRanges("+ new file", diff.added());
        printRanges("- old file", diff.removed());
        return 0;
    }

    private static void printRanges(String label, List<BlockDiff.Range> ranges) {
        for (BlockDiff.Range r : ranges.subList(0, Math.min(MAX_LISTED, ranges.size()))) {
            print("  %s  bytes %d-%d  (%d block%s, %s)", label, r.offset(), r.offset() + r.length() - 1,
                    r.blocks(), r.blocks() == 1 ? "" : "s", bytes(r.length()));
        }
        if (ranges.size() > MAX_LISTED) {
            print("  %s  ... and %d more ranges", label, ranges.size() - MAX_LISTED);
        }
    }

    private static int backup(Path dir, Path storePath, Chunker chunker) throws IOException {
        if (!Files.isDirectory(dir)) { // checked first, so a typo does not create a store
            throw new IOException("Not a directory: " + dir);
        }
        ChunkStore store = ChunkStore.openOrCreate(storePath);
        BackupEngine.BackupResult result = new BackupEngine(store).backup(dir, chunker);
        long total = result.snapshot().totalBytes();
        print("Snapshot          %s", result.snapshot().id());
        print("Backed up         %d files, %s", result.snapshot().files().size(), bytes(total));
        print("Newly stored      %d chunks, %s", result.newChunks(), bytes(result.newBytes()));
        print("Already stored    %s (%s)", bytes(total - result.newBytes()), percent(total - result.newBytes(), total));
        return reportSkipped(result.skipped());
    }

    private static int list(Path storePath) throws IOException {
        ChunkStore store = ChunkStore.open(storePath);
        for (String id : store.snapshotIds()) {
            Snapshot s = store.load(id);
            print("%s  %6d files  %10s  %-12s  %s", id, s.files().size(), bytes(s.totalBytes()), s.chunker(), s.source());
        }
        return 0;
    }

    private static int changes(Path storePath, List<String> operands) throws IOException {
        ChunkStore store = ChunkStore.open(storePath);
        List<String> ids = store.snapshotIds();
        if (operands.size() == 1 && ids.size() < 2) {
            throw new IOException("Need at least two snapshots to compare");
        }
        Snapshot before = store.load(operands.size() == 3 ? operands.get(1) : ids.get(ids.size() - 2));
        Snapshot after = store.load(operands.size() == 3 ? operands.get(2) : ids.getLast());
        print("%s -> %s", before.id(), after.id());
        if (!before.chunker().equals(after.chunker())) {
            print("Note: chunkers differ (%s, %s), so modified files will show little reuse.",
                    before.chunker(), after.chunker());
        }
        SnapshotDiff diff = SnapshotDiff.between(before, after);
        for (SnapshotDiff.Change c : diff.changes()) {
            if (c.kind().equals("modified")) {
                print("  modified  %s (%s of %s in new blocks)", c.path(), bytes(c.newBlockBytes()), bytes(c.size()));
            } else {
                print("  %-8s  %s (%s)", c.kind(), c.path(), bytes(c.size()));
            }
        }
        print("  %d unchanged", diff.unchanged());
        return 0;
    }

    private static int restore(Path storePath, String id, Path target) throws IOException {
        ChunkStore store = ChunkStore.open(storePath);
        Snapshot snapshot = store.load(id);
        new BackupEngine(store).restore(snapshot, target);
        print("Restored %s: %d files, %s, all hashes match", snapshot.id(), snapshot.files().size(),
                bytes(snapshot.totalBytes()));
        return 0;
    }

    private static int verify(Path storePath) throws IOException {
        BackupEngine.VerifyResult result = new BackupEngine(ChunkStore.open(storePath)).verify();
        result.problems().forEach(p -> print("  %s", p));
        print("%d chunks checked, %d problems", result.checked(), result.problems().size());
        return result.problems().isEmpty() ? 0 : 1;
    }

    private static int stats(Path storePath, Path csv) throws IOException {
        BackupEngine engine = new BackupEngine(ChunkStore.open(storePath));
        BackupEngine.Stats s = engine.stats();
        if (csv != null) {
            save(Report.history(engine.history()), csv);
        }
        long stored = s.chunkBytes() + s.metadataBytes();
        print("Snapshots         %d (%d files)", s.snapshots(), s.files());
        print("Full copies       %s", bytes(s.logicalBytes()));
        print("Whole-file dedup  %s", bytes(s.fileLevelBytes()));
        print("Chunk dedup       %s in %d chunks + %s of metadata", bytes(s.chunkBytes()), s.chunks(),
                bytes(s.metadataBytes()));
        print("Saved             %s (%s)", bytes(s.logicalBytes() - stored),
                percent(s.logicalBytes() - stored, s.logicalBytes()));
        if (stored > 0) {
            print("Dedup ratio       %.2f : 1", (double) s.logicalBytes() / stored);
        }
        return 0;
    }

    private static int dashboard(String[] args) throws IOException, InterruptedException {
        int port = 8080;
        boolean open = true;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--no-open")) {
                open = false;
            } else if (args[i].equals("--port") && i + 1 < args.length) {
                port = parseSize(args[++i]);
            } else {
                throw new UsageException("Unexpected argument " + args[i]);
            }
        }
        Dashboard dashboard;
        try {
            dashboard = new Dashboard(port);
        } catch (BindException e) {
            throw new IOException("Port " + port + " is in use; try --port " + (port + 1), e);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                dashboard.close();
            } catch (IOException e) {
                System.err.println("Could not delete the sample data: " + e);
            }
        }));
        String url = "http://localhost:" + dashboard.port() + "/";
        print("Dashboard running at %s", url);
        print("Press Ctrl+C to stop it.");
        if (open && Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            try {
                Desktop.getDesktop().browse(URI.create(url));
            } catch (IOException e) {
                print("Could not open a browser; open the address above yourself.");
            }
        }
        new CountDownLatch(1).await(); // until Ctrl+C
        return 0;
    }

    private static List<Skipped> join(List<Skipped> a, List<Skipped> b) {
        List<Skipped> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    private static int reportSkipped(List<Skipped> skipped) {
        if (skipped.isEmpty()) {
            return 0;
        }
        System.err.println("Warning: skipped " + skipped.size() + " item(s):");
        skipped.forEach(s -> System.err.println("  " + s.path() + " - " + s.reason()));
        return 2;
    }

    static int parseSize(String text) {
        try {
            String upper = text.toUpperCase(Locale.ROOT);
            int unit = upper.endsWith("K") ? 1024 : upper.endsWith("M") ? 1024 * 1024 : 1;
            return Math.multiplyExact(Integer.parseInt(unit == 1 ? upper : upper.substring(0, upper.length() - 1)), unit);
        } catch (ArithmeticException | NumberFormatException e) {
            throw new UsageException("Invalid size '" + text + "'");
        }
    }

    static String bytes(long n) {
        if (Math.abs(n) < 1024) {
            return n + " B";
        }
        double value = n;
        int unit = -1;
        while (Math.abs(value) >= 1024 && unit < 4) {
            value /= 1024;
            unit++;
        }
        return String.format(Locale.ROOT, "%.1f %ciB", value, "KMGTP".charAt(unit));
    }

    static String percent(long part, long whole) {
        return String.format(Locale.ROOT, "%.1f%%", whole == 0 ? 0.0 : 100.0 * part / whole);
    }

    private static void print(String format, Object... args) {
        System.out.println(String.format(Locale.ROOT, format, args));
    }
}
