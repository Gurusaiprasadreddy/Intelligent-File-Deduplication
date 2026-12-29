package dedup;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/** A table that can be saved as CSV. Sizes are plain byte counts, so spreadsheets can calculate with them. */
record Report(List<String> header, List<List<Object>> rows) {
    private static final String BYTE_ORDER_MARK = "\uFEFF"; // tells Excel the file is UTF-8

    private Report(String... header) {
        this(List.of(header), new ArrayList<>());
    }

    private void add(Object... row) {
        rows.add(Arrays.asList(row));
    }

    static Report duplicates(DuplicateFinder.Result result) {
        Report report = new Report("group", "sha256", "size_bytes", "path");
        int number = 0;
        for (DuplicateFinder.Group group : result.groups()) {
            number++;
            for (FileScanner.ScannedFile file : group.files()) {
                report.add(number, group.hash(), group.size(), file.path());
            }
        }
        return report;
    }

    static Report savings(SavingsAnalyzer.Result result) {
        Report report = new Report("strategy", "unique_pieces", "original_bytes", "stored_bytes", "saved_bytes",
                "saved_percent", "time_ms");
        for (SavingsAnalyzer.Row row : result.rows()) {
            long saved = result.logicalBytes() - row.storedBytes();
            report.add(row.strategy(), row.units(), result.logicalBytes(), row.storedBytes(), saved,
                    percent(saved, result.logicalBytes()), row.millis());
        }
        return report;
    }

    static Report benchmark(Benchmark.Result result) {
        Report report = new Report("chunker", "chunk_size_bytes", "unique_chunks", "stored_bytes", "saved_percent",
                "single_thread_ms", "parallel_ms", "threads", "speedup", "parallel_mib_per_s");
        for (Benchmark.Row row : result.rows()) {
            report.add(row.chunker(), row.chunkSize(), row.chunks(), row.storedBytes(),
                    percent(result.bytes() - row.storedBytes(), result.bytes()),
                    decimal(row.singleNanos() / 1e6), decimal(row.parallelNanos() / 1e6), result.threads(),
                    decimal(row.speedup()), decimal(row.parallelMiBPerSecond(result.bytes())));
        }
        return report;
    }

    static Report history(List<BackupEngine.HistoryPoint> history) {
        Report report = new Report("snapshot", "files", "size_bytes", "new_bytes", "total_original_bytes",
                "total_stored_bytes");
        long original = 0;
        long stored = 0;
        for (BackupEngine.HistoryPoint point : history) {
            original += point.bytes();
            stored += point.newBytes();
            report.add(point.id(), point.files(), point.bytes(), point.newBytes(), original, stored);
        }
        return report;
    }

    /** Only writes to names ending in .csv, so a mistyped path cannot overwrite some other file. */
    void save(Path file) throws IOException {
        if (!file.toString().toLowerCase(Locale.ROOT).endsWith(".csv")) {
            throw new IOException("The report name must end in .csv: " + file);
        }
        try (BufferedWriter out = Files.newBufferedWriter(file)) {
            out.write(BYTE_ORDER_MARK);
            out.write(line(header));
            for (List<Object> row : rows) {
                out.write(line(row));
            }
        }
    }

    private static String line(List<?> values) {
        return values.stream().map(Report::quote).collect(Collectors.joining(",", "", "\r\n"));
    }

    private static String quote(Object value) {
        String text = value.toString();
        return text.matches("(?s).*[\",\r\n].*") ? '"' + text.replace("\"", "\"\"") + '"' : text;
    }

    private static String percent(long part, long whole) {
        return decimal(whole == 0 ? 0 : 100.0 * part / whole);
    }

    private static String decimal(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }
}
