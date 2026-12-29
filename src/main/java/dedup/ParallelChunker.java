package dedup;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Spreads chunking over several threads in two ways. Small files are processed whole, many at a
 * time ({@link #submit}). A large file is read and cut on the calling thread while other threads
 * hash (and store) its chunks ({@link #process}), because finding the boundaries is sequential.
 *
 * <p>Chunks are handed over in batches, because a task per 16 KiB chunk would spend much of its
 * time on scheduling. The amount of data waiting is limited, so memory use stays bounded.
 */
final class ParallelChunker implements AutoCloseable {
    private static final int BATCH_BYTES = 512 * 1024;
    private static final long MAX_WAITING_BYTES = 64L * 1024 * 1024;

    interface Work<T> {
        T run(byte[] buffer, int offset, int length) throws IOException;
    }

    /** Work on one file, using the given chunker for its chunks. */
    interface FileWork<T> {
        T run(ParallelChunker worker) throws IOException;
    }

    private static final ParallelChunker SEQUENTIAL = new ParallelChunker(1);

    private record Pending<T>(Future<List<T>> results, long bytes) {}

    private final ExecutorService pool; // null: do everything on the calling thread

    ParallelChunker(int threads) {
        pool = threads > 1 ? Executors.newFixedThreadPool(threads) : null;
    }

    static int defaultThreads() {
        return Runtime.getRuntime().availableProcessors();
    }

    /**
     * Runs the work for one file: in the background if it is small, or before returning if it is
     * large, using all threads for its chunks. Read the result with {@link #await}.
     */
    <T> Future<T> submit(long fileSize, FileWork<T> work) {
        if (pool != null && fileSize < BATCH_BYTES) {
            // Sequential inside, because a pool thread waiting for its own pool could deadlock.
            return pool.submit(() -> work.run(SEQUENTIAL));
        }
        try {
            return CompletableFuture.completedFuture(work.run(this));
        } catch (IOException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    static <T> T await(Future<T> result) throws IOException {
        try {
            return result.get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    List<ChunkRef> chunks(Path file, Chunker chunker) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return process(in, chunker, null,
                    (buffer, offset, length) -> new ChunkRef(Hashes.of(buffer, offset, length), length));
        }
    }

    /**
     * Runs the work on every chunk and returns the results in file order.
     *
     * @param whole also fed the complete input if not null
     */
    <T> List<T> process(InputStream in, Chunker chunker, MessageDigest whole, Work<T> work) throws IOException {
        List<T> results = new ArrayList<>();
        if (pool == null) {
            chunker.split(in, (buffer, offset, length) -> {
                if (whole != null) {
                    whole.update(buffer, offset, length);
                }
                results.add(work.run(buffer, offset, length));
            });
            return results;
        }
        ArrayDeque<Pending<T>> queue = new ArrayDeque<>();
        Batch batch = new Batch();
        long[] waiting = {0};
        try {
            chunker.split(in, (buffer, offset, length) -> {
                if (whole != null) {
                    whole.update(buffer, offset, length);
                }
                if (batch.size + length > BATCH_BYTES && batch.size > 0) {
                    waiting[0] += submit(batch, work, queue);
                    while (waiting[0] > MAX_WAITING_BYTES) {
                        waiting[0] -= collect(queue, results);
                    }
                }
                batch.add(buffer, offset, length);
            });
            submit(batch, work, queue);
            while (!queue.isEmpty()) {
                collect(queue, results);
            }
            return results;
        } finally {
            queue.forEach(pending -> pending.results().cancel(false)); // only non-empty after a failure
        }
    }

    private <T> long submit(Batch batch, Work<T> work, ArrayDeque<Pending<T>> queue) {
        byte[] data = batch.data;
        int[] lengths = batch.lengths.stream().mapToInt(Integer::intValue).toArray();
        int bytes = batch.size;
        batch.clear();
        queue.add(new Pending<>(pool.submit(() -> {
            List<T> results = new ArrayList<>(lengths.length);
            int offset = 0;
            for (int length : lengths) {
                results.add(work.run(data, offset, length));
                offset += length;
            }
            return results;
        }), bytes));
        return bytes;
    }

    private static <T> long collect(ArrayDeque<Pending<T>> queue, List<T> results) throws IOException {
        Pending<T> oldest = queue.remove();
        results.addAll(await(oldest.results()));
        return oldest.bytes();
    }

    /** Waits for running work, so nothing is still being written after this returns. */
    @Override
    public void close() {
        if (pool != null) {
            pool.close();
        }
    }

    private static final class Batch {
        private byte[] data = new byte[0];
        private int size;
        private final List<Integer> lengths = new ArrayList<>();

        void add(byte[] buffer, int offset, int length) {
            if (size + length > data.length) {
                data = Arrays.copyOf(data, Math.max(BATCH_BYTES, size + length));
            }
            System.arraycopy(buffer, offset, data, size, length);
            size += length;
            lengths.add(length);
        }

        void clear() {
            data = new byte[0]; // the old array now belongs to the submitted task
            size = 0;
            lengths.clear();
        }
    }
}
