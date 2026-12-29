package dedup;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dedup.FileScanner.Skipped;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Serves the dashboard page and a small JSON API to this computer only.
 *
 * <p>The API reads files and writes stores, so other web pages open in the same browser must not
 * reach it: every call needs a random token that only our own page contains, and the Host header
 * must be local, which stops a foreign domain that resolves to 127.0.0.1 from reading that page.
 */
final class Dashboard implements AutoCloseable {
    private static final int MAX_BODY = 64 * 1024;
    private static final int MAX_CELLS = 120;
    private static final int MAX_LISTED = 50;

    private interface Action {
        Map<String, Object> run(Map<String, String> form) throws IOException, InterruptedException;
    }

    private final HttpServer server;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final String token = UUID.randomUUID().toString();
    private final byte[] page;
    private SampleData sample;

    /** @param port 0 picks any free port */
    Dashboard(int port) throws IOException {
        try (InputStream in = Dashboard.class.getResourceAsStream("dashboard.html")) {
            if (in == null) {
                throw new IOException("dashboard.html is missing from the build");
            }
            page = new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("{{TOKEN}}", token).getBytes(StandardCharsets.UTF_8);
        }
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.setExecutor(pool);
        server.createContext("/", this::servePage);
        api("sample", form -> loadSample());
        api("sample/edit", form -> editSample());
        api("analyze", form -> analyze(path(form, "folder"), size(form)));
        api("compare", form -> compare(path(form, "old"), path(form, "new"), size(form)));
        api("backup", form -> backup(path(form, "folder"), path(form, "store"), size(form)));
        api("store", form -> describeStore(path(form, "store")));
        api("restore", form -> restore(path(form, "store"), form.getOrDefault("snapshot", "latest"), path(form, "target")));
        api("verify", form -> verify(path(form, "store")));
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    String token() {
        return token;
    }

    @Override
    public void close() throws IOException {
        server.stop(0);
        pool.shutdownNow();
        synchronized (this) {
            if (sample != null) {
                sample.delete();
                sample = null;
            }
        }
    }

    // --- HTTP ---

    private void servePage(HttpExchange exchange) throws IOException {
        if (!isLocal(exchange)) {
            respond(exchange, 403, "text/plain", "Forbidden".getBytes(StandardCharsets.UTF_8));
        } else if (!exchange.getRequestURI().getPath().equals("/")) {
            respond(exchange, 404, "text/plain", "Not found".getBytes(StandardCharsets.UTF_8));
        } else {
            exchange.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-" + token
                    + "'; connect-src 'self'; img-src data:; frame-ancestors 'none'; base-uri 'none'; form-action 'none'");
            respond(exchange, 200, "text/html; charset=utf-8", page);
        }
    }

    private void api(String name, Action action) {
        String path = "/api/" + name;
        server.createContext(path, exchange -> {
            int status = 200;
            String body;
            if (!isLocal(exchange) || !token.equals(exchange.getRequestHeaders().getFirst("X-Dedup-Token"))) {
                status = 403;
                body = error("Forbidden: reload the page");
            } else if (!exchange.getRequestURI().getPath().equals(path)) {
                status = 404;
                body = error("Not found");
            } else {
                try {
                    Map<String, String> form = readForm(exchange);
                    synchronized (this) { // one operation at a time: they compete for the same disk
                        body = Json.write(action.run(form));
                    }
                } catch (IOException | IllegalArgumentException e) {
                    status = 400;
                    body = error(Main.describe(e));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    status = 503;
                    body = error("The dashboard is shutting down");
                } catch (RuntimeException | Error e) { // always answer, or the browser waits forever
                    e.printStackTrace();
                    status = 500;
                    body = error("Internal error: " + e);
                }
            }
            respond(exchange, status, "application/json", body.getBytes(StandardCharsets.UTF_8));
        });
    }

    private static String error(String message) {
        return Json.write(Map.of("error", message));
    }

    private boolean isLocal(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        return ("localhost:" + port()).equals(host) || ("127.0.0.1:" + port()).equals(host);
    }

    private static void respond(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static Map<String, String> readForm(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY);
        Map<String, String> form = new HashMap<>();
        for (String pair : new String(body, StandardCharsets.UTF_8).split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                form.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
            }
        }
        return form;
    }

    private static Path path(Map<String, String> form, String name) {
        // Explorer's "Copy as path" adds quotes.
        String text = form.getOrDefault(name, "").strip().replaceAll("^\"|\"$", "");
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Enter a path for: " + name);
        }
        Path path = Path.of(text);
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("Enter a full path, such as D:\\Photos (got " + text + ")");
        }
        return path;
    }

    private static int size(Map<String, String> form) {
        return Main.parseSize(form.getOrDefault("size", "16K"));
    }

    // --- actions ---

    private Map<String, Object> loadSample() throws IOException {
        if (sample != null) {
            sample.delete();
        }
        sample = SampleData.create();
        return Map.of("folder", sample.folder(), "store", sample.store(),
                "old", sample.original(), "new", sample.edited());
    }

    private Map<String, Object> editSample() throws IOException {
        if (sample == null) {
            throw new IOException("Load the sample data first");
        }
        return Map.of("message", sample.edit());
    }

    private static Map<String, Object> analyze(Path folder, int size) throws IOException, InterruptedException {
        FileScanner.Result scan = FileScanner.scan(folder, null);
        SavingsAnalyzer.Result result = SavingsAnalyzer.analyze(scan.files(), size);
        DuplicateFinder.Result duplicates = result.duplicates();
        List<Skipped> skipped = new ArrayList<>(scan.skipped());
        skipped.addAll(result.skipped());
        return Map.of(
                "files", scan.files().size(),
                "bytes", result.logicalBytes(),
                "reclaimable", duplicates.wastedBytes(),
                "fullyRead", duplicates.fullyHashed(),
                "groupCount", duplicates.groups().size(),
                "strategies", result.rows().stream().map(r -> Map.of(
                        "name", r.strategy(), "units", r.units(), "stored", r.storedBytes(), "millis", r.millis())).toList(),
                "groups", duplicates.groups().stream().limit(MAX_LISTED).map(g -> Map.of(
                        "size", g.size(), "wasted", g.wastedBytes(), "copies", g.files().size(),
                        "paths", g.files().stream().limit(MAX_LISTED).map(f -> f.path().toString()).toList())).toList(),
                "skipped", describe(skipped));
    }

    private static Map<String, Object> compare(Path before, Path after, int size) throws IOException {
        List<Map<String, Object>> results = new ArrayList<>();
        for (String kind : List.of("fixed", "cdc")) {
            Chunker chunker = Chunker.create(kind, size);
            List<ChunkRef> old = ChunkRef.ofFile(before, chunker);
            List<ChunkRef> current = ChunkRef.ofFile(after, chunker);
            BlockDiff diff = BlockDiff.between(old, current);
            results.add(Map.of(
                    "kind", kind,
                    "blocks", current.size(),
                    "oldBytes", diff.oldBytes(),
                    "newBytes", diff.newBytes(),
                    "added", diff.addedBytes(),
                    "reused", diff.reusedBytes(),
                    "oldCells", cells(diff.oldBytes(), diff.removed()),
                    "newCells", cells(diff.newBytes(), diff.added())));
        }
        return Map.of("results", results);
    }

    /** Divides a file into equal parts and counts the changed bytes in each. */
    static List<Long> cells(long fileSize, List<BlockDiff.Range> changed) {
        int count = (int) Math.min(MAX_CELLS, fileSize);
        List<Long> cells = new ArrayList<>();
        int first = 0;
        for (int i = 0; i < count; i++) {
            long start = fileSize * i / count;
            long end = fileSize * (i + 1) / count;
            long bytes = 0;
            while (first < changed.size() && changed.get(first).offset() + changed.get(first).length() <= start) {
                first++;
            }
            for (int r = first; r < changed.size() && changed.get(r).offset() < end; r++) {
                BlockDiff.Range range = changed.get(r);
                bytes += Math.min(end, range.offset() + range.length()) - Math.max(start, range.offset());
            }
            cells.add(bytes);
        }
        return cells;
    }

    private static Map<String, Object> backup(Path folder, Path storePath, int size) throws IOException {
        Chunker chunker = Chunker.create("cdc", size);
        if (!Files.isDirectory(folder)) { // checked first, so a typo does not create a store
            throw new NotDirectoryException(folder.toString());
        }
        BackupEngine engine = new BackupEngine(ChunkStore.openOrCreate(storePath));
        BackupEngine.BackupResult result = engine.backup(folder, chunker);
        return Map.of(
                "id", result.snapshot().id(),
                "files", result.snapshot().files().size(),
                "bytes", result.snapshot().totalBytes(),
                "newChunks", result.newChunks(),
                "newBytes", result.newBytes(),
                "skipped", describe(result.skipped()));
    }

    private static Map<String, Object> describeStore(Path storePath) throws IOException {
        ChunkStore store = ChunkStore.open(storePath);
        BackupEngine engine = new BackupEngine(store);
        BackupEngine.Stats stats = engine.stats();
        List<String> ids = store.snapshotIds();
        Map<String, Object> result = new HashMap<>();
        result.put("logical", stats.logicalBytes());
        result.put("stored", stats.chunkBytes() + stats.metadataBytes());
        result.put("metadata", stats.metadataBytes());
        result.put("chunks", stats.chunks());
        result.put("history", engine.history().stream().map(h -> Map.of(
                "id", h.id(), "files", h.files(), "bytes", h.bytes(), "newBytes", h.newBytes())).toList());
        if (ids.size() >= 2) {
            SnapshotDiff diff = SnapshotDiff.between(store.load(ids.get(ids.size() - 2)), store.load(ids.getLast()));
            result.put("unchanged", diff.unchanged());
            result.put("changeCount", diff.changes().size());
            result.put("changes", diff.changes().stream().limit(MAX_LISTED).map(c -> Map.of(
                    "kind", c.kind(), "path", c.path(), "size", c.size(), "newBytes", c.newBlockBytes())).toList());
        }
        return result;
    }

    private static Map<String, Object> restore(Path storePath, String id, Path target) throws IOException {
        ChunkStore store = ChunkStore.open(storePath);
        Snapshot snapshot = store.load(id);
        new BackupEngine(store).restore(snapshot, target);
        return Map.of("files", snapshot.files().size(), "bytes", snapshot.totalBytes(), "target", target);
    }

    private static Map<String, Object> verify(Path storePath) throws IOException {
        BackupEngine.VerifyResult result = new BackupEngine(ChunkStore.open(storePath)).verify();
        return Map.of("checked", result.checked(), "problems", result.problems());
    }

    private static List<String> describe(List<Skipped> skipped) {
        return skipped.stream().map(s -> s.path() + " - " + s.reason()).toList();
    }
}
