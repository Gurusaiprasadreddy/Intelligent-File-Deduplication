package dedup;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DedupTest {
    @Test
    @DisplayName("chunks reassemble to the input at every edge size")
    void chunksReassemble() throws IOException {
        for (Chunker chunker : List.of(new FixedChunker(1000), new ContentDefinedChunker(1024))) {
            for (int size : new int[] {0, 1, 255, 256, 257, 999, 1000, 1001, 4096, 4097, 262_144, 262_145, 1_000_000}) {
                byte[] data = random(size, size);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                chunker.split(new ByteArrayInputStream(data), out::write);
                check(Arrays.equals(data, out.toByteArray()), chunker.describe() + " at size " + size);
            }
        }
    }

    @Test
    @DisplayName("cdc chunk sizes stay in bounds and near the average")
    void cdcSizes() throws IOException {
        List<Integer> sizes = new ArrayList<>();
        new ContentDefinedChunker(4096).split(
                new ByteArrayInputStream(random(1, 8_000_000)), (b, o, length) -> sizes.add(length));
        sizes.removeLast(); // the tail may be short
        check(sizes.stream().allMatch(s -> s > 1024 && s <= 16384), "size out of bounds");
        double average = sizes.stream().mapToInt(i -> i).average().orElseThrow();
        check(average > 3000 && average < 6000, "average was " + average);
    }

    @Test
    @DisplayName("cdc survives an insertion, fixed does not")
    void insertionShift(@TempDir Path dir) throws IOException {
        byte[] before = random(2, 2_000_000);
        byte[] after = concat(Arrays.copyOf(before, 1000), new byte[] {42},
                Arrays.copyOfRange(before, 1000, before.length));
        Path a = Files.write(dir.resolve("a"), before);
        Path b = Files.write(dir.resolve("b"), after);
        check(reuse(a, b, new ContentDefinedChunker(4096)) > 0.98, "cdc should reuse almost everything");
        check(reuse(a, b, new FixedChunker(4096)) < 0.01, "fixed should reuse almost nothing");
    }

    private static double reuse(Path a, Path b, Chunker chunker) throws IOException {
        BlockDiff diff = BlockDiff.between(ChunkRef.ofFile(a, chunker), ChunkRef.ofFile(b, chunker));
        return (double) diff.reusedBytes() / diff.newBytes();
    }

    @Test
    @DisplayName("block diff locates an in-place edit")
    void blockDiffLocatesEdit(@TempDir Path dir) throws IOException {
        byte[] data = random(3, 100_000);
        Path a = Files.write(dir.resolve("a"), data);
        data[25_000] ^= 1;
        data[31_000] ^= 1;
        Path b = Files.write(dir.resolve("b"), data);
        Chunker chunker = new FixedChunker(10_000);
        BlockDiff diff = BlockDiff.between(ChunkRef.ofFile(a, chunker), ChunkRef.ofFile(b, chunker));
        check(diff.added().equals(List.of(new BlockDiff.Range(20_000, 20_000, 2))), "got " + diff.added());
        check(diff.removed().equals(diff.added()), "got " + diff.removed());
        check(diff.reusedBytes() == 80_000, "got " + diff.reusedBytes());
    }

    @Test
    @DisplayName("duplicates found, near-duplicates not")
    void duplicateStages(@TempDir Path dir) throws Exception {
        byte[] big = random(4, 50_000);
        Files.write(dir.resolve("big1"), big);
        Files.createDirectories(dir.resolve("sub"));
        Files.write(dir.resolve("sub/big2"), big);
        big[49_999] ^= 1; // same size and same first 4 KiB
        Files.write(dir.resolve("near"), big);
        Files.writeString(dir.resolve("s1"), "hello");
        Files.writeString(dir.resolve("s2"), "hello");
        Files.writeString(dir.resolve("s3"), "world");
        Files.createFile(dir.resolve("empty1"));
        Files.createFile(dir.resolve("empty2"));

        DuplicateFinder.Result result = DuplicateFinder.find(FileScanner.scan(dir, null).files());
        check(result.groups().size() == 2, "groups: " + result.groups());
        check(result.groups().getFirst().files().size() == 2, "near-duplicate was grouped");
        check(result.wastedBytes() == 50_005, "wasted " + result.wastedBytes());
        check(result.fullyHashed() == 3, "fully hashed " + result.fullyHashed());
    }

    @Test
    @DisplayName("backup and restore round trip")
    void roundTrip(@TempDir Path dir) throws IOException {
        Path source = Files.createDirectories(dir.resolve("src"));
        Files.createDirectories(source.resolve("empty dir"));
        Files.createDirectories(source.resolve("a/b"));
        byte[] data = random(5, 300_000);
        Files.write(source.resolve("a/b/data.bin"), data);
        Files.write(source.resolve("copy.bin"), data);
        Files.createFile(source.resolve("empty"));
        Files.writeString(source.resolve("n\u00e4me \u6587.txt"), "unicode");
        FileTime time = FileTime.fromMillis(1_600_000_000_000L);
        Files.setLastModifiedTime(source.resolve("copy.bin"), time);

        ChunkStore store = ChunkStore.openOrCreate(dir.resolve("store"));
        BackupEngine engine = new BackupEngine(store);
        BackupEngine.BackupResult backup = engine.backup(source, new ContentDefinedChunker(4096));
        check(backup.newBytes() == 300_007, "the copy should cost nothing, stored " + backup.newBytes());

        Path target = dir.resolve("out");
        engine.restore(store.load("latest"), target);
        for (String name : List.of("a/b/data.bin", "copy.bin", "empty", "n\u00e4me \u6587.txt")) {
            check(Files.mismatch(source.resolve(name), target.resolve(name)) == -1, name);
        }
        check(Files.isDirectory(target.resolve("empty dir")), "empty directory lost");
        check(Files.getLastModifiedTime(target.resolve("copy.bin")).equals(time), "modified time lost");
    }

    @Test
    @DisplayName("second backup stores only changed blocks")
    void incremental(@TempDir Path dir) throws IOException {
        Path source = Files.createDirectories(dir.resolve("src"));
        byte[] data = random(6, 1_000_000);
        Files.write(source.resolve("f"), data);
        ChunkStore store = ChunkStore.openOrCreate(dir.resolve("store"));
        new BackupEngine(store).backup(source, new ContentDefinedChunker(4096));

        // Reopen, so nothing is remembered in memory.
        BackupEngine engine = new BackupEngine(ChunkStore.open(dir.resolve("store")));
        BackupEngine.BackupResult same = engine.backup(source, new ContentDefinedChunker(4096));
        check(same.newChunks() == 0, "unchanged data was stored again");

        data[500_000] ^= 1;
        Files.write(source.resolve("f"), data);
        BackupEngine.BackupResult edited = engine.backup(source, new ContentDefinedChunker(4096));
        check(edited.newBytes() > 0 && edited.newBytes() < 50_000, "stored " + edited.newBytes());

        BackupEngine.Stats stats = engine.stats();
        check(stats.snapshots() == 3 && stats.logicalBytes() == 3_000_000, "stats " + stats);
        check(stats.fileLevelBytes() == 2_000_000, "stats " + stats);
        check(stats.chunkBytes() == 1_000_000 + edited.newBytes(), "stats " + stats);
    }

    @Test
    @DisplayName("store inside the source is not backed up")
    void storeInsideSource(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("f"), "content");
        BackupEngine engine = new BackupEngine(ChunkStore.openOrCreate(dir.resolve("store")));
        engine.backup(dir, new FixedChunker(1024));
        check(engine.backup(dir, new FixedChunker(1024)).snapshot().files().size() == 1, "store was backed up");
    }

    @Test
    @DisplayName("verify and restore detect damage, backup repairs truncation")
    void damage(@TempDir Path dir) throws IOException {
        Path source = Files.createDirectories(dir.resolve("src"));
        Files.write(source.resolve("f"), random(7, 5000));
        Chunker chunker = new FixedChunker(100_000);
        ChunkStore store = ChunkStore.openOrCreate(dir.resolve("store"));
        Snapshot snapshot = new BackupEngine(store).backup(source, chunker).snapshot();
        BackupEngine engine = new BackupEngine(store);
        check(engine.verify().problems().isEmpty(), "clean store reported damaged");

        String hash = snapshot.files().getFirst().chunks().getFirst().hash();
        Path object = dir.resolve("store/objects").resolve(hash.substring(0, 2)).resolve(hash);
        byte[] bytes = Files.readAllBytes(object);
        bytes[10] ^= 1;
        Files.write(object, bytes);
        check(engine.verify().problems().size() == 1, "bit flip not detected");
        expectIOException("Corrupt chunk", () -> engine.restore(snapshot, dir.resolve("out")));

        Files.write(object, new byte[3]);
        new BackupEngine(ChunkStore.open(dir.resolve("store"))).backup(source, chunker);
        check(engine.verify().problems().isEmpty(), "truncated chunk not repaired");

        Files.delete(object);
        check(engine.verify().problems().getFirst().contains("Missing chunk"), "missing chunk not detected");
    }

    @Test
    @DisplayName("restore rejects unsafe paths and non-empty targets")
    void restoreSafety(@TempDir Path dir) throws IOException {
        BackupEngine engine = new BackupEngine(ChunkStore.openOrCreate(dir.resolve("store")));
        Snapshot evil = new Snapshot("x", "", "", List.of(),
                List.of(new Snapshot.FileEntry("../evil", 0, 0, Hashes.of(new byte[0], 0, 0), List.of())));
        expectIOException("Unsafe path", () -> engine.restore(evil, dir.resolve("out")));
        check(!Files.exists(dir.resolve("evil")), "escaped the target");
        expectIOException("not empty", () -> engine.restore(evil, dir));
    }

    @Test
    @DisplayName("backup refuses a non-store directory")
    void refusesForeignDirectory(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("precious"), "data");
        expectIOException("not a dedup store", () -> ChunkStore.openOrCreate(dir));
    }

    @Test
    @DisplayName("database keeps every detail of a snapshot, including unusual names")
    void databaseRoundTrip(@TempDir Path dir) throws IOException {
        ChunkRef a = new ChunkRef("a".repeat(64), 7);
        ChunkRef b = new ChunkRef("b".repeat(64), 9);
        Snapshot original = new Snapshot("20260101-000000-000", "C:\\new\\table", "cdc-1024", List.of("d", "d/e'\"%"),
                List.of(new Snapshot.FileEntry("z tab\tnewline\n\u6587'; DROP TABLE files;--", 23, -5, "h1", List.of(b, a, a)),
                        new Snapshot.FileEntry("empty", 0, 1, "h2", List.of())));
        MetadataDatabase database = new MetadataDatabase(dir.resolve("test.db"));
        database.save(original);
        check(new MetadataDatabase(dir.resolve("test.db")).load(original.id()).equals(original), "snapshot changed");

        expectIOException("database", () -> database.save(original)); // same id
        check(database.snapshotIds().size() == 1 && database.load(original.id()).equals(original), "not rolled back");
        expectIOException("No such snapshot", () -> database.load("nope"));
    }

    @Test
    @DisplayName("stores made by version 1.0.0 still work")
    void importsLegacyStore(@TempDir Path dir) throws IOException {
        byte[] data = "old content".getBytes();
        String hash = Hashes.of(data, 0, data.length);
        Path store = dir.resolve("store");
        Files.createDirectories(store.resolve("objects").resolve(hash.substring(0, 2)));
        Files.createDirectories(store.resolve("snapshots"));
        Files.writeString(store.resolve("dedup-store"), "dedup store format 1\n");
        Files.write(store.resolve("objects").resolve(hash.substring(0, 2)).resolve(hash), data);
        Files.write(store.resolve("snapshots/20260101-000000-000.txt"), List.of("dedup-snapshot 1", "S\tC:\\\\src",
                "K\tcdc-16384", "D\tsub", "F\t11\t1600000000000\t" + hash + "\tsub/tab_name",
                "C\t" + hash + "\t11"));
        for (int i = 0; i < 2; i++) { // the second time, it must not be imported again
            ChunkStore opened = ChunkStore.open(store);
            check(opened.snapshotIds().size() == 1, "snapshots: " + opened.snapshotIds());
            check(opened.load("latest").source().equals("C:\\src"), opened.load("latest").source());
            new BackupEngine(opened).restore(opened.load("latest"), dir.resolve("out" + i));
            check(Arrays.equals(Files.readAllBytes(dir.resolve("out" + i + "/sub/tab_name")), data), "content");
        }
        expectIOException("Damaged snapshot",
                () -> LegacySnapshot.parse("id", List.of("dedup-snapshot 1", "C\tzz\t1")));
    }

    @Test
    @DisplayName("parallel chunking gives the same chunks in the same order")
    void parallelMatchesSequential(@TempDir Path dir) throws IOException {
        Path file = Files.write(dir.resolve("f"), random(8, 9_000_001));
        try (ParallelChunker one = new ParallelChunker(1); ParallelChunker many = new ParallelChunker(8)) {
            for (Chunker chunker : List.of(new ContentDefinedChunker(1024), new FixedChunker(1000),
                    new ContentDefinedChunker(1 << 20))) {
                check(one.chunks(file, chunker).equals(many.chunks(file, chunker)), chunker.describe());
            }
            check(many.chunks(Files.createFile(dir.resolve("empty")), new FixedChunker(10)).isEmpty(), "empty file");
        }
    }

    @Test
    @DisplayName("a failing worker stops the operation with its error")
    void parallelFailure() {
        try (ParallelChunker many = new ParallelChunker(4)) {
            expectIOException("disk full", () -> many.process(new ByteArrayInputStream(random(1, 5_000_000)),
                    new FixedChunker(4096), null, (buffer, offset, length) -> {
                        throw new IOException("disk full");
                    }));
        }
    }

    @Test
    @DisplayName("equal chunks written by several threads are stored and counted once")
    void concurrentDuplicates(@TempDir Path dir) throws IOException {
        Path source = Files.createDirectories(dir.resolve("src"));
        Files.write(source.resolve("zeros"), new byte[8_000_000]);
        BackupEngine engine = new BackupEngine(ChunkStore.openOrCreate(dir.resolve("store")));
        BackupEngine.BackupResult result = engine.backup(source, new FixedChunker(1000));
        check(result.newChunks() == 1 && result.newBytes() == 1000, "new chunks " + result.newChunks());
        check(engine.stats().chunks() == 1, "stored " + engine.stats().chunks());
    }

    @Test
    @DisplayName("benchmark covers every combination")
    void benchmark(@TempDir Path dir) throws IOException {
        byte[] data = random(9, 300_000);
        Files.write(dir.resolve("a"), data);
        Files.write(dir.resolve("b"), data);
        Benchmark.Result result = Benchmark.run(FileScanner.scan(dir, null).files(), 4);
        check(result.rows().size() == 10 && result.bytes() == 600_000, "rows " + result.rows());
        check(result.rows().stream().allMatch(r -> r.storedBytes() == 300_000 && r.singleNanos() > 0), "stored");
    }

    @Test
    @DisplayName("csv quoting, encoding and file name check")
    void csv(@TempDir Path dir) throws IOException {
        Report report = new Report(List.of("name", "n"), List.of(List.of("a,\"b\"\n\u00e4", 1), List.of("plain", 2)));
        report.save(dir.resolve("r.csv"));
        String text = Files.readString(dir.resolve("r.csv"));
        check(text.equals("\uFEFFname,n\r\n\"a,\"\"b\"\"\n\u00e4\",1\r\nplain,2\r\n"), text);
        Files.writeString(dir.resolve("thesis.docx"), "precious");
        expectIOException(".csv", () -> report.save(dir.resolve("thesis.docx")));
        check(Files.readString(dir.resolve("thesis.docx")).equals("precious"), "overwritten");
    }

    @Test
    @DisplayName("stress: many files, random edits, every snapshot restores exactly")
    void stress(@TempDir Path dir) throws IOException {
        Random random = new Random(2026);
        Path source = Files.createDirectories(dir.resolve("src"));
        java.util.Map<String, byte[]> files = new java.util.TreeMap<>();
        for (int i = 0; i < 1000; i++) {
            files.put("d" + i % 37 + "/small" + i, random(random.nextLong(), random.nextInt(20_000)));
        }
        for (int i = 0; i < 4; i++) {
            files.put("large" + i, random(i / 2, 6_000_000)); // two pairs of identical files
        }
        List<java.util.Map<String, byte[]>> versions = new ArrayList<>();
        java.util.Set<String> onDisk = new java.util.HashSet<>();
        for (int round = 0; round < 4; round++) {
            if (round > 0) {
                List<String> names = new ArrayList<>(files.keySet());
                for (int edit = 0; edit < 60; edit++) {
                    String name = names.get(random.nextInt(names.size()));
                    byte[] old = files.getOrDefault(name, new byte[0]);
                    int cut = random.nextInt(old.length + 1);
                    int resume = Math.min(old.length, cut + random.nextInt(500));
                    switch (random.nextInt(4)) {
                        case 0 -> files.remove(name);
                        case 1 -> files.put(name + "-copy" + round, old);
                        default -> files.put(name, concat(Arrays.copyOf(old, cut),
                                random(edit, random.nextInt(500)), Arrays.copyOfRange(old, resume, old.length)));
                    }
                }
            }
            for (String gone : onDisk.stream().filter(n -> !files.containsKey(n)).toList()) {
                Files.delete(source.resolve(gone));
                onDisk.remove(gone);
            }
            for (var entry : files.entrySet()) {
                if (versions.isEmpty() || versions.getLast().get(entry.getKey()) != entry.getValue()) {
                    Path path = source.resolve(entry.getKey());
                    Files.createDirectories(path.getParent());
                    Files.write(path, entry.getValue());
                    onDisk.add(entry.getKey());
                }
            }
            versions.add(new java.util.TreeMap<>(files));
            BackupEngine.BackupResult result = new BackupEngine(ChunkStore.openOrCreate(dir.resolve("store")))
                    .backup(source, new ContentDefinedChunker(4096));
            check(result.skipped().isEmpty() && result.snapshot().files().size() == files.size(), "round " + round);
        }

        ChunkStore store = ChunkStore.open(dir.resolve("store"));
        BackupEngine engine = new BackupEngine(store);
        check(engine.verify().problems().isEmpty(), "verify");
        long history = engine.history().stream().mapToLong(BackupEngine.HistoryPoint::newBytes).sum();
        check(engine.stats().chunkBytes() == history, "stored bytes do not match the history");
        for (int round = 0; round < versions.size(); round++) {
            Path out = dir.resolve("out" + round);
            engine.restore(store.load(store.snapshotIds().get(round)), out);
            for (var entry : versions.get(round).entrySet()) {
                check(Arrays.equals(Files.readAllBytes(out.resolve(entry.getKey())), entry.getValue()),
                        "round " + round + ": " + entry.getKey());
            }
        }
    }

    @Test
    @DisplayName("command line exit codes")
    void commandLine(@TempDir Path dir) throws Exception {
        Path source = Files.createDirectories(dir.resolve("src"));
        Files.writeString(source.resolve("a"), "one");
        String src = source.toString();
        String store = dir.resolve("store").toString();
        var out = System.out;
        var err = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try (var stream = new java.io.PrintStream(captured, true)) {
            System.setOut(stream);
            System.setErr(stream);
            check(Main.run("scan", src) == 0, "scan");
            check(Main.run("analyze", src, "--size", "4K") == 0, "analyze");
            check(Main.run("backup", dir.resolve("typo").toString(), store) == 1, "backup of missing dir");
            check(!Files.exists(dir.resolve("store")), "a typo created a store");
            check(Main.run("backup", src, store, "--chunker", "fixed", "--size", "1M") == 0, "backup");
            Files.writeString(source.resolve("a"), "two");
            check(Main.run("backup", src, store) == 0, "backup");
            check(Main.run("changes", store) == 0, "changes");
            check(captured.toString().contains("modified  a"), "changes output");
            check(Main.run("list", store) == 0 && Main.run("stats", store) == 0, "list/stats");
            check(Main.run("verify", store) == 0, "verify");
            check(Main.run("restore", store, "latest", dir.resolve("out").toString()) == 0, "restore");
            String csv = dir.resolve("report.csv").toString();
            check(Main.run("scan", src, "--csv", csv) == 0 && Main.run("analyze", src, "--csv", csv) == 0, "csv");
            check(Main.run("stats", store, "--csv", csv) == 0 && Main.run("benchmark", src, "--csv", csv) == 0, "csv");
            check(Main.run("verify", store, "--csv", csv) == 1, "csv not valid for verify");
            check(Main.run("diff", src + "/a", dir.resolve("out/a").toString()) == 0, "diff");
            check(Main.run() == 1 && Main.run("nope") == 1 && Main.run("scan") == 1, "usage errors");
            check(Main.run("scan", src, "--size", "4K") == 1, "option not valid for command");
            check(Main.run("analyze", src, "--size", "5000") == 1, "size must be a power of two for cdc");
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    @Test
    @DisplayName("json escaping")
    void json() {
        String text = Json.write(List.of(java.util.Map.of("a\"b", "C:\\x\n\u00e4"), 1, true));
        check(text.equals("[{\"a\\\"b\":\"C:\\\\x\\u000a\u00e4\"},1,true]"), text);
    }

    @Test
    @DisplayName("dashboard sample data is created, edited and deleted")
    void sampleWorkflow() throws Exception {
        Path folder;
        try (Dashboard dashboard = new Dashboard(0)) {
            String created = request(dashboard, dashboard.token(), "api/sample", "");
            check(created.startsWith("200"), created);
            var match = java.util.regex.Pattern.compile("\"folder\":\"(.*?)\"").matcher(created);
            check(match.find(), created);
            folder = Path.of(match.group(1).replace("\\\\", "\\"));
            check(Files.isDirectory(folder), "no sample folder");
            check(request(dashboard, dashboard.token(), "api/sample/edit", "").startsWith("200"), "edit");
        }
        check(!Files.exists(folder.getParent()), "sample data left behind");
    }

    @Test
    @DisplayName("dashboard cells add up to the changed bytes")
    void dashboardCells() {
        var ranges = List.of(new BlockDiff.Range(5, 10, 1), new BlockDiff.Range(500, 333, 2), new BlockDiff.Range(990, 7, 1));
        List<Long> cells = Dashboard.cells(997, ranges);
        check(cells.size() == 120 && cells.stream().mapToLong(c -> c).sum() == 350, "cells " + cells);
        check(Dashboard.cells(0, List.of()).isEmpty(), "empty file");
        check(Dashboard.cells(3, List.of(new BlockDiff.Range(1, 1, 1))).equals(List.of(0L, 1L, 0L)), "tiny file");
    }

    @Test
    @DisplayName("dashboard api works and rejects outsiders")
    void dashboardApi(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("a"), "same");
        Files.writeString(dir.resolve("b"), "same");
        try (Dashboard dashboard = new Dashboard(0)) {
            check(request(dashboard, null, "", "").contains(dashboard.token()), "page has no token");
            check(request(dashboard, "wrong", "api/analyze", "folder=x").startsWith("403"), "bad token accepted");
            check(request(dashboard, dashboard.token(), "api/analyze", "folder=relative").startsWith("400"), "relative path");
            String folder = java.net.URLEncoder.encode("\"" + dir + "\"", "UTF-8");
            String store = java.net.URLEncoder.encode(dir.resolve("store").toString(), "UTF-8");
            String target = java.net.URLEncoder.encode(dir.resolve("out").toString(), "UTF-8");
            String backup = request(dashboard, dashboard.token(), "api/backup", "folder=" + folder + "&store=" + store);
            check(backup.startsWith("200"), backup);
            String restored = request(dashboard, dashboard.token(), "api/restore", "store=" + store + "&target=" + target);
            check(restored.startsWith("200") && Files.readString(dir.resolve("out/a")).equals("same"), restored);
            Path clean = Files.createDirectories(dir.resolve("clean"));
            Files.writeString(clean.resolve("a"), "same");
            Files.writeString(clean.resolve("b"), "same");
            folder = java.net.URLEncoder.encode("\"" + clean + "\"", "UTF-8");
            String result = request(dashboard, dashboard.token(), "api/analyze", "folder=" + folder);
            check(result.startsWith("200") && result.contains("\"reclaimable\":4"), result);
            try (var socket = new java.net.Socket("127.0.0.1", dashboard.port())) { // DNS rebinding
                socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n".getBytes());
                String reply = new String(socket.getInputStream().readAllBytes());
                check(reply.contains(" 403 ") && !reply.contains(dashboard.token()), "foreign host accepted");
            }
        }
    }

    private static String request(Dashboard dashboard, String token, String path, String body) throws Exception {
        var request = java.net.http.HttpRequest.newBuilder(
                java.net.URI.create("http://127.0.0.1:" + dashboard.port() + "/" + path));
        if (token != null) {
            request.header("X-Dedup-Token", token).POST(java.net.http.HttpRequest.BodyPublishers.ofString(body));
        }
        try (var client = java.net.http.HttpClient.newHttpClient()) {
            var response = client.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            return response.statusCode() + " " + response.body();
        }
    }

    // --- helpers ---

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private interface Action {
        void run() throws IOException;
    }

    private static void expectIOException(String text, Action action) {
        try {
            action.run();
        } catch (IOException e) {
            check(e.getMessage().contains(text), "unexpected message: " + e.getMessage());
            return;
        }
        throw new AssertionError("expected an IOException containing: " + text);
    }

    private static byte[] random(long seed, int size) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
