package dedup;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

/** A dependency-free test runner: each test gets its own empty temp directory. */
public final class DedupTest {
    private interface Test {
        void run(Path dir) throws Exception;
    }

    private static int failures;

    public static void main(String[] args) throws IOException {
        test("chunks reassemble to the input at every edge size", DedupTest::chunksReassemble);
        test("cdc chunk sizes stay in bounds and near the average", DedupTest::cdcSizes);
        test("cdc survives an insertion, fixed does not", DedupTest::insertionShift);
        test("block diff locates an in-place edit", DedupTest::blockDiffLocatesEdit);
        test("duplicates found, near-duplicates not", DedupTest::duplicateStages);
        test("backup and restore round trip", DedupTest::roundTrip);
        test("second backup stores only changed blocks", DedupTest::incremental);
        test("store inside the source is not backed up", DedupTest::storeInsideSource);
        test("verify and restore detect damage, backup repairs truncation", DedupTest::damage);
        test("restore rejects unsafe paths and non-empty targets", DedupTest::restoreSafety);
        test("backup refuses a non-store directory", DedupTest::refusesForeignDirectory);
        test("snapshot text keeps unusual file names", DedupTest::snapshotEscaping);
        test("command line exit codes", DedupTest::commandLine);
        test("json escaping", DedupTest::json);
        test("dashboard cells add up to the changed bytes", DedupTest::dashboardCells);
        test("dashboard api works and rejects outsiders", DedupTest::dashboardApi);
        test("dashboard sample data is created, edited and deleted", DedupTest::sampleWorkflow);
        System.out.println(failures == 0 ? "All tests passed" : failures + " test(s) FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void chunksReassemble(Path dir) throws IOException {
        for (Chunker chunker : List.of(new FixedChunker(1000), new ContentDefinedChunker(1024))) {
            for (int size : new int[] {0, 1, 255, 256, 257, 999, 1000, 1001, 4096, 4097, 262_144, 262_145, 1_000_000}) {
                byte[] data = random(size, size);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                chunker.split(new ByteArrayInputStream(data), out::write);
                check(Arrays.equals(data, out.toByteArray()), chunker.describe() + " at size " + size);
            }
        }
    }

    private static void cdcSizes(Path dir) throws IOException {
        List<Integer> sizes = new ArrayList<>();
        new ContentDefinedChunker(4096).split(
                new ByteArrayInputStream(random(1, 8_000_000)), (b, o, length) -> sizes.add(length));
        sizes.removeLast(); // the tail may be short
        check(sizes.stream().allMatch(s -> s > 1024 && s <= 16384), "size out of bounds");
        double average = sizes.stream().mapToInt(i -> i).average().orElseThrow();
        check(average > 3000 && average < 6000, "average was " + average);
    }

    private static void insertionShift(Path dir) throws IOException {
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

    private static void blockDiffLocatesEdit(Path dir) throws IOException {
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

    private static void duplicateStages(Path dir) throws Exception {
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

    private static void roundTrip(Path dir) throws IOException {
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

    private static void incremental(Path dir) throws IOException {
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

    private static void storeInsideSource(Path dir) throws IOException {
        Files.writeString(dir.resolve("f"), "content");
        BackupEngine engine = new BackupEngine(ChunkStore.openOrCreate(dir.resolve("store")));
        engine.backup(dir, new FixedChunker(1024));
        check(engine.backup(dir, new FixedChunker(1024)).snapshot().files().size() == 1, "store was backed up");
    }

    private static void damage(Path dir) throws IOException {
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

    private static void restoreSafety(Path dir) throws IOException {
        BackupEngine engine = new BackupEngine(ChunkStore.openOrCreate(dir.resolve("store")));
        Snapshot evil = new Snapshot("x", "", "", List.of(),
                List.of(new Snapshot.FileEntry("../evil", 0, 0, Hashes.of(new byte[0], 0, 0), List.of())));
        expectIOException("Unsafe path", () -> engine.restore(evil, dir.resolve("out")));
        check(!Files.exists(dir.resolve("evil")), "escaped the target");
        expectIOException("not empty", () -> engine.restore(evil, dir));
    }

    private static void refusesForeignDirectory(Path dir) throws IOException {
        Files.writeString(dir.resolve("precious"), "data");
        expectIOException("not a dedup store", () -> ChunkStore.openOrCreate(dir));
    }

    private static void snapshotEscaping(Path dir) throws IOException {
        List<ChunkRef> chunks = List.of(new ChunkRef("a".repeat(64), 7));
        Snapshot original = new Snapshot("id", "C:\\new\\table", "cdc-1", List.of("d\\t"),
                List.of(new Snapshot.FileEntry("tab\tnewline\nreturn\rslash\\n", 7, 1, "h", chunks)));
        check(Snapshot.parse("id", original.toLines()).equals(original), "round trip changed the snapshot");
        expectIOException("Damaged snapshot", () -> Snapshot.parse("id", List.of("dedup-snapshot 1", "C\tzz\t1")));
    }

    private static void commandLine(Path dir) throws Exception {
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
            check(Main.run("diff", src + "/a", dir.resolve("out/a").toString()) == 0, "diff");
            check(Main.run() == 1 && Main.run("nope") == 1 && Main.run("scan") == 1, "usage errors");
            check(Main.run("scan", src, "--size", "4K") == 1, "option not valid for command");
            check(Main.run("analyze", src, "--size", "5000") == 1, "size must be a power of two for cdc");
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    private static void json(Path dir) {
        String text = Json.write(List.of(java.util.Map.of("a\"b", "C:\\x\n\u00e4"), 1, true));
        check(text.equals("[{\"a\\\"b\":\"C:\\\\x\\u000a\u00e4\"},1,true]"), text);
    }

    private static void sampleWorkflow(Path dir) throws Exception {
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

    private static void dashboardCells(Path dir) {
        var ranges = List.of(new BlockDiff.Range(5, 10, 1), new BlockDiff.Range(500, 333, 2), new BlockDiff.Range(990, 7, 1));
        List<Long> cells = Dashboard.cells(997, ranges);
        check(cells.size() == 120 && cells.stream().mapToLong(c -> c).sum() == 350, "cells " + cells);
        check(Dashboard.cells(0, List.of()).isEmpty(), "empty file");
        check(Dashboard.cells(3, List.of(new BlockDiff.Range(1, 1, 1))).equals(List.of(0L, 1L, 0L)), "tiny file");
    }

    private static void dashboardApi(Path dir) throws Exception {
        Files.writeString(dir.resolve("a"), "same");
        Files.writeString(dir.resolve("b"), "same");
        try (Dashboard dashboard = new Dashboard(0)) {
            check(request(dashboard, null, "", "").contains(dashboard.token()), "page has no token");
            check(request(dashboard, "wrong", "api/analyze", "folder=x").startsWith("403"), "bad token accepted");
            check(request(dashboard, dashboard.token(), "api/analyze", "folder=relative").startsWith("400"), "relative path");
            String folder = java.net.URLEncoder.encode("\"" + dir + "\"", "UTF-8");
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

    private static void test(String name, Test test) throws IOException {
        Path dir = Files.createTempDirectory("dedup-test-").toRealPath();
        try {
            test.run(dir);
            System.out.println("PASS  " + name);
        } catch (Exception | AssertionError e) {
            failures++;
            System.out.println("FAIL  " + name);
            e.printStackTrace(System.out);
        } finally {
            try (Stream<Path> paths = Files.walk(dir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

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
