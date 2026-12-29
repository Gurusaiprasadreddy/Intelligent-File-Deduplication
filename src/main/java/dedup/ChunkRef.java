package dedup;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** Identifies a chunk by its content. A file is an ordered list of these. */
record ChunkRef(String hash, int length) {
    static List<ChunkRef> ofFile(Path file, Chunker chunker) throws IOException {
        try (ParallelChunker worker = new ParallelChunker(ParallelChunker.defaultThreads())) {
            return worker.chunks(file, chunker);
        }
    }
}
