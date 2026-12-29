package dedup;

import java.io.IOException;
import java.io.InputStream;

/** Splits a stream into chunks. Subclasses only decide where each chunk ends. */
abstract class Chunker {
    interface Sink {
        /** The buffer is reused after this call returns, so copy anything that must be kept. */
        void accept(byte[] buffer, int offset, int length) throws IOException;
    }

    abstract int maxChunkSize();

    /**
     * Returns the length of the chunk starting at {@code offset}, from 1 to {@code available}.
     * {@code available} is below {@link #maxChunkSize()} only at the end of the stream.
     */
    abstract int cut(byte[] buffer, int offset, int available);

    abstract String describe();

    /** Streams the input with a bounded buffer, so file size does not affect memory use. */
    final void split(InputStream in, Sink sink) throws IOException {
        byte[] buffer = new byte[Math.max(4 * maxChunkSize(), 256 * 1024)];
        int start = 0;
        int end = 0;
        boolean endOfStream = false;
        while (true) {
            if (!endOfStream && end - start < maxChunkSize()) {
                System.arraycopy(buffer, start, buffer, 0, end - start);
                end -= start;
                start = 0;
                int wanted = buffer.length - end;
                int read = in.readNBytes(buffer, end, wanted);
                end += read;
                endOfStream = read < wanted;
            }
            if (start == end) {
                return;
            }
            int length = cut(buffer, start, end - start);
            sink.accept(buffer, start, length);
            start += length;
        }
    }

    static Chunker create(String kind, int averageSize) {
        return switch (kind) {
            case "cdc" -> new ContentDefinedChunker(averageSize);
            case "fixed" -> new FixedChunker(averageSize);
            default -> throw new IllegalArgumentException("Unknown chunker '" + kind + "' (use cdc or fixed)");
        };
    }
}
