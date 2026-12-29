package dedup;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Function;
import javafx.application.Application;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.chart.BarChart;
import javafx.scene.chart.CategoryAxis;
import javafx.scene.chart.NumberAxis;
import javafx.scene.chart.XYChart;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Stage;

/** The JavaFX desktop application: savings, backups with restore and verify, and the benchmark. */
public final class DesktopApp extends Application {
    private static final List<String> SIZES = List.of("4K", "16K", "64K", "256K", "1M");

    /** Work for a background thread, so the window never freezes. */
    private interface Job<T> {
        T run() throws Exception;
    }

    private record DuplicateRow(int group, long size, Path path) {}

    private final TabPane tabs = new TabPane();
    private final Label status = new Label("Choose a folder to begin. Your files are only read.");
    private final ProgressIndicator progress = new ProgressIndicator();
    private Stage stage;

    static void open() {
        launch(DesktopApp.class);
    }

    @Override
    public void start(Stage primaryStage) {
        stage = primaryStage;
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        tabs.getTabs().addAll(new Tab("Savings", savingsTab()), new Tab("Backups", backupsTab()),
                new Tab("Benchmark", benchmarkTab()));

        progress.setPrefSize(18, 18);
        progress.setVisible(false);
        status.setId("status");
        status.setWrapText(true);
        HBox bottom = new HBox(10, progress, status);
        bottom.setAlignment(Pos.CENTER_LEFT);
        bottom.setPadding(new Insets(8, 16, 12, 16));

        BorderPane root = new BorderPane(tabs);
        root.setBottom(bottom);
        stage.setTitle("File deduplication");
        stage.setScene(new Scene(root, 980, 720));
        stage.show();
    }

    // --- Savings ---

    private Node savingsTab() {
        TextField folder = field("savings-folder", "Folder to analyze");
        ComboBox<String> size = sizes();
        Button analyze = button("Analyze", "analyze");
        Button export = button("Export CSV...", "export-savings");
        Button exportDuplicates = button("Export duplicates...", "export-duplicates");
        export.setDisable(true);
        exportDuplicates.setDisable(true);
        Label headline = headline();

        BarChart<String, Number> chart = barChart("Stored (MiB)");
        TableView<SavingsAnalyzer.Row> strategies = table("strategies", 175,
                column("Strategy", 220, r -> strategyName(r.strategy())),
                number("Unique pieces", 130, r -> String.format(Locale.ROOT, "%,d", r.units())),
                number("Stored", 130, r -> Main.bytes(r.storedBytes())),
                number("Time", 110, r -> r.millis() + " ms"));
        TableView<DuplicateRow> duplicates = table("duplicates", 200,
                number("Group", 70, DuplicateRow::group),
                number("Size", 110, r -> Main.bytes(r.size())),
                column("Identical files", 640, DuplicateRow::path));
        duplicates.setPlaceholder(new Label("No identical files"));

        analyze.setOnAction(e -> {
            int chunkSize = Main.parseSize(size.getValue());
            run("Analyzing...", () -> {
                FileScanner.Result scan = FileScanner.scan(directory(folder), null);
                SavingsAnalyzer.Result result = SavingsAnalyzer.analyze(scan.files(), chunkSize);
                result.skipped().addAll(scan.skipped());
                return result;
            }, result -> {
                long stored = result.rows().getLast().storedBytes();
                headline.setText(String.format(Locale.ROOT, "%s saved: %s would fit in %s",
                        Main.percent(result.logicalBytes() - stored, result.logicalBytes()),
                        Main.bytes(result.logicalBytes()), Main.bytes(stored)));
                XYChart.Series<String, Number> series = new XYChart.Series<>();
                result.rows().forEach(r -> series.getData().add(
                        new XYChart.Data<>(strategyName(r.strategy()), r.storedBytes() / 1048576.0)));
                chart.getData().setAll(List.of(series));
                strategies.getItems().setAll(result.rows());
                duplicates.getItems().clear();
                int group = 0;
                for (DuplicateFinder.Group g : result.duplicates().groups()) {
                    group++;
                    for (FileScanner.ScannedFile file : g.files()) {
                        duplicates.getItems().add(new DuplicateRow(group, g.size(), file.path()));
                    }
                }
                export.setDisable(false);
                export.setOnAction(x -> saveReport(Report.savings(result), "savings.csv"));
                exportDuplicates.setDisable(false);
                exportDuplicates.setOnAction(x -> saveReport(Report.duplicates(result.duplicates()), "duplicates.csv"));
                report("Analyzed " + result.rows().getFirst().units() + " files.", result.skipped());
            });
        });
        return page(row(folder, browse(folder), new Label("Chunk size"), size, analyze),
                headline, chart, strategies, duplicates, row(export, exportDuplicates));
    }

    private static String strategyName(String strategy) {
        return switch (strategy) {
            case "no dedup" -> "No deduplication";
            case "whole file" -> "Whole files";
            default -> strategy.startsWith("fixed") ? "Fixed-size chunks" : "Content-defined chunks";
        };
    }

    // --- Backups ---

    private Node backupsTab() {
        TextField folder = field("backup-folder", "Folder to back up");
        TextField storeField = field("store", "Store: an empty folder, or one used before");
        ComboBox<String> size = sizes();
        Button backup = button("Back up now", "backup");
        Button open = button("Open store", "open-store");
        Button verify = button("Verify", "verify");
        Button export = button("Export CSV...", "export-history");
        ComboBox<String> snapshot = new ComboBox<>();
        snapshot.setId("snapshot");
        snapshot.setPromptText("Snapshot");
        TextField target = field("target", "Restore into an empty folder");
        Button restore = button("Restore", "restore");
        Label headline = headline();

        TableView<BackupEngine.HistoryPoint> history = table("history", 200,
                column("Snapshot", 210, BackupEngine.HistoryPoint::id),
                number("Files", 100, BackupEngine.HistoryPoint::files),
                number("Size", 130, p -> Main.bytes(p.bytes())),
                number("Added to store", 140, p -> Main.bytes(p.newBytes())));
        TableView<SnapshotDiff.Change> changes = table("changes", 200,
                column("Change", 100, SnapshotDiff.Change::kind),
                column("File (latest two snapshots)", 420, SnapshotDiff.Change::path),
                number("Size", 120, c -> Main.bytes(c.size())),
                number("In new blocks", 130, c -> c.kind().equals("deleted") ? "-" : Main.bytes(c.newBlockBytes())));
        changes.setPlaceholder(new Label("Two snapshots are needed to show changes"));

        record StoreView(BackupEngine.Stats stats, List<BackupEngine.HistoryPoint> history, SnapshotDiff diff) {}
        Job<StoreView> load = () -> {
            ChunkStore store = ChunkStore.open(path(storeField));
            BackupEngine engine = new BackupEngine(store);
            List<String> ids = store.snapshotIds();
            SnapshotDiff diff = ids.size() < 2 ? null
                    : SnapshotDiff.between(store.load(ids.get(ids.size() - 2)), store.load(ids.getLast()));
            return new StoreView(engine.stats(), engine.history(), diff);
        };
        Consumer<StoreView> show = view -> {
            BackupEngine.Stats s = view.stats();
            long stored = s.chunkBytes() + s.metadataBytes();
            headline.setText(String.format(Locale.ROOT, "%s saved: %s stored instead of %s, in %d snapshots",
                    Main.percent(s.logicalBytes() - stored, s.logicalBytes()), Main.bytes(stored),
                    Main.bytes(s.logicalBytes()), s.snapshots()));
            history.getItems().setAll(view.history().reversed());
            changes.getItems().setAll(view.diff() == null ? List.of() : view.diff().changes());
            snapshot.getItems().setAll(view.history().reversed().stream().map(BackupEngine.HistoryPoint::id).toList());
            snapshot.getSelectionModel().selectFirst();
        };

        backup.setOnAction(e -> {
            int chunkSize = Main.parseSize(size.getValue());
            run("Backing up...", () -> {
                Path source = directory(folder); // checked first, so a typo does not create a store
                return new BackupEngine(ChunkStore.openOrCreate(path(storeField)))
                        .backup(source, Chunker.create("cdc", chunkSize));
            }, result -> run("Reading store...", load, view -> {
                show.accept(view);
                report("Backed up " + result.snapshot().files().size() + " files. Only "
                        + Main.bytes(result.newBytes()) + " was new.", result.skipped());
            }));
        });
        open.setOnAction(e -> run("Reading store...", load, view -> {
            show.accept(view);
            status.setText("Opened the store.");
        }));
        verify.setOnAction(e -> run("Checking every chunk...",
                () -> new BackupEngine(ChunkStore.open(path(storeField))).verify(),
                result -> status.setText(result.problems().isEmpty()
                        ? "All " + result.checked() + " chunks match their hashes."
                        : "Problems found in " + result.problems().size() + " chunks: " + result.problems().getFirst())));
        restore.setOnAction(e -> {
            String id = snapshot.getValue();
            run("Restoring...", () -> {
                if (id == null) {
                    throw new IOException("Open a store and choose a snapshot first");
                }
                ChunkStore store = ChunkStore.open(path(storeField));
                Snapshot chosen = store.load(id);
                new BackupEngine(store).restore(chosen, path(target));
                return chosen;
            }, chosen -> status.setText("Restored " + chosen.files().size() + " files. All hashes match."));
        });
        export.setOnAction(e -> run("Reading store...",
                () -> new BackupEngine(ChunkStore.open(path(storeField))).history(),
                points -> saveReport(Report.history(points), "history.csv")));

        return page(row(folder, browse(folder), new Label("Chunk size"), size),
                row(storeField, browse(storeField), backup, open, verify),
                headline, history, changes,
                row(snapshot, target, browse(target), restore), row(export));
    }

    // --- Benchmark ---

    private Node benchmarkTab() {
        TextField folder = field("benchmark-folder", "Folder to measure (50 MB to 1 GB works well)");
        Button start = button("Run benchmark", "benchmark");
        Button export = button("Export CSV...", "export-benchmark");
        export.setDisable(true);
        Label headline = headline();
        BarChart<String, Number> chart = barChart("Stored (MiB)");
        chart.setLegendVisible(true);
        chart.setStyle("CHART_COLOR_1: #f47230; CHART_COLOR_2: #257de0;"); // fixed-size, content-defined
        TableView<Benchmark.Row> results = table("benchmark-results", 330,
                column("Chunking", 130, r -> r.chunker().equals("cdc") ? "Content-defined" : "Fixed-size"),
                number("Chunk size", 100, r -> Main.bytes(r.chunkSize())),
                number("Chunks", 90, Benchmark.Row::chunks),
                number("Stored", 110, r -> Main.bytes(r.storedBytes())),
                number("1 thread", 100, r -> Math.round(r.singleNanos() / 1e6) + " ms"),
                number("Parallel", 100, r -> Math.round(r.parallelNanos() / 1e6) + " ms"),
                number("Speedup", 90, r -> String.format(Locale.ROOT, "%.1fx", r.speedup())));

        start.setOnAction(e -> run("Measuring every combination...", () -> {
            FileScanner.Result scan = FileScanner.scan(directory(folder), null);
            if (scan.totalBytes() == 0) {
                throw new IOException("Nothing to measure: the folder has no data");
            }
            return Benchmark.run(scan.files(), ParallelChunker.defaultThreads());
        }, result -> {
            headline.setText(String.format(Locale.ROOT, "%d files, %s, %d threads", result.files(),
                    Main.bytes(result.bytes()), result.threads()));
            chart.getData().clear();
            for (String kind : List.of("fixed", "cdc")) {
                XYChart.Series<String, Number> series = new XYChart.Series<>();
                series.setName(kind.equals("cdc") ? "Content-defined" : "Fixed-size");
                result.rows().stream().filter(r -> r.chunker().equals(kind)).forEach(r -> series.getData().add(
                        new XYChart.Data<>(Main.bytes(r.chunkSize()), r.storedBytes() / 1048576.0)));
                chart.getData().add(series);
            }
            results.getItems().setAll(result.rows());
            export.setDisable(false);
            export.setOnAction(x -> saveReport(Report.benchmark(result), "benchmark.csv"));
            status.setText("Benchmark finished.");
        }));
        return page(row(folder, browse(folder), start), headline, chart, results, row(export));
    }

    // --- shared pieces ---

    /** Runs a job in the background with the controls disabled, then shows its result or error. */
    private <T> void run(String message, Job<T> job, Consumer<T> onSuccess) {
        Task<T> task = new Task<>() {
            @Override
            protected T call() throws Exception {
                return job.run();
            }
        };
        status.setText(message);
        tabs.setDisable(true);
        progress.setVisible(true);
        task.setOnSucceeded(e -> {
            idle();
            onSuccess.accept(task.getValue()); // may start a follow-up job
        });
        task.setOnFailed(e -> {
            idle();
            Throwable error = task.getException();
            status.setText("Error: " + (error instanceof Exception x ? Main.describe(x) : error.toString()));
        });
        Thread thread = new Thread(task, "dedup-worker");
        thread.setDaemon(true); // closing the window ends the program
        thread.start();
    }

    private void idle() {
        tabs.setDisable(false);
        progress.setVisible(false);
    }

    private void report(String message, List<FileScanner.Skipped> skipped) {
        status.setText(skipped.isEmpty() ? message : message + " Skipped " + skipped.size() + ", first: "
                + skipped.getFirst().path() + " - " + skipped.getFirst().reason());
    }

    private void saveReport(Report report, String suggestedName) {
        FileChooser chooser = new FileChooser();
        chooser.setInitialFileName(suggestedName);
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV files", "*.csv"));
        File file = chooser.showSaveDialog(stage);
        if (file != null) {
            try {
                report.save(file.toPath());
                status.setText("Saved " + file);
            } catch (IOException e) {
                status.setText("Error: " + Main.describe(e));
            }
        }
    }

    private Button browse(TextField field) {
        Button button = new Button("Browse...");
        button.setOnAction(e -> {
            DirectoryChooser chooser = new DirectoryChooser();
            File current = new File(field.getText().strip());
            if (current.isDirectory()) {
                chooser.setInitialDirectory(current);
            }
            File chosen = chooser.showDialog(stage);
            if (chosen != null) {
                field.setText(chosen.getPath());
            }
        });
        return button;
    }

    private static Path path(TextField field) {
        String text = field.getText().strip().replaceAll("^\"|\"$", "");
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Choose a folder: " + field.getPromptText());
        }
        return Path.of(text).toAbsolutePath();
    }

    private static Path directory(TextField field) throws IOException {
        Path path = path(field);
        if (!Files.isDirectory(path)) {
            throw new NotDirectoryException(path.toString());
        }
        return path;
    }

    private static TextField field(String id, String prompt) {
        TextField field = new TextField();
        field.setId(id);
        field.setPromptText(prompt);
        HBox.setHgrow(field, Priority.ALWAYS);
        return field;
    }

    private static Button button(String text, String id) {
        Button button = new Button(text);
        button.setId(id);
        button.setMinWidth(Button.USE_PREF_SIZE);
        return button;
    }

    private static ComboBox<String> sizes() {
        ComboBox<String> sizes = new ComboBox<>();
        sizes.getItems().addAll(SIZES);
        sizes.setValue("16K");
        return sizes;
    }

    private static Label headline() {
        Label label = new Label();
        label.setStyle("-fx-font-size: 18px; -fx-font-weight: bold;");
        return label;
    }

    private static BarChart<String, Number> barChart(String yLabel) {
        NumberAxis y = new NumberAxis();
        y.setLabel(yLabel);
        BarChart<String, Number> chart = new BarChart<>(new CategoryAxis(), y);
        chart.setAnimated(false);
        chart.setLegendVisible(false);
        chart.setStyle("CHART_COLOR_1: #257de0;");
        chart.setPrefHeight(220);
        chart.setMinHeight(160);
        chart.setCategoryGap(60);
        return chart;
    }

    private static HBox row(Node... nodes) {
        HBox row = new HBox(8, nodes);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private static VBox page(Node... nodes) {
        VBox page = new VBox(12, nodes);
        page.setPadding(new Insets(16));
        return page;
    }

    @SafeVarargs
    private static <T> TableView<T> table(String id, double height, TableColumn<T, Object>... columns) {
        TableView<T> table = new TableView<>();
        table.setId(id);
        table.getColumns().addAll(List.of(columns));
        table.setPrefHeight(height);
        table.setMinHeight(90);
        table.setPlaceholder(new Label(""));
        return table;
    }

    private static <T> TableColumn<T, Object> column(String title, double width, Function<T, Object> value) {
        TableColumn<T, Object> column = new TableColumn<>(title);
        column.setCellValueFactory(cell -> new ReadOnlyObjectWrapper<>(value.apply(cell.getValue())));
        column.setPrefWidth(width);
        column.setSortable(false); // cells hold formatted text, which would sort wrongly
        return column;
    }

    private static <T> TableColumn<T, Object> number(String title, double width, Function<T, Object> value) {
        TableColumn<T, Object> column = column(title, width, value);
        column.setStyle("-fx-alignment: center-right;");
        return column;
    }
}
