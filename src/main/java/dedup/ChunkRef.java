package dedup;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Identifies a chunk by its content. A file is an ordered list of these. */
record ChunkRef(String hash, int length) {
    static List<ChunkRef> ofFile(Path file, Chunker chunker) throws IOException {
        List<ChunkRef> chunks = new ArrayList<>();
        try (InputStream in = Files.newInputStream(file)) {
            chunker.split(in, (buffer, offset, length) ->
                    chunks.add(new ChunkRef(Hashes.of(buffer, offset, length), length)));
        }
        return chunks;
    }
}
