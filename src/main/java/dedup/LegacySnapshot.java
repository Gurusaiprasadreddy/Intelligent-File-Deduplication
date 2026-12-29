package dedup;

import dedup.Snapshot.FileEntry;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the text files that version 1.0.0 used for snapshots, so older stores keep working:
 * <pre>
 *   dedup-snapshot 1
 *   S  source directory
 *   K  chunker
 *   D  relative directory
 *   F  size  modified-millis  sha256  relative path
 *   C  sha256  length          (a chunk of the F line above, in order)
 * </pre>
 */
final class LegacySnapshot {
    private static final String HEADER = "dedup-snapshot 1";

    private LegacySnapshot() {}

    static Snapshot parse(String id, List<String> lines) throws IOException {
        if (lines.isEmpty() || !lines.getFirst().equals(HEADER)) {
            throw new IOException("Unrecognized snapshot format: " + id);
        }
        String source = "";
        String chunker = "";
        List<String> directories = new ArrayList<>();
        List<FileEntry> files = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String[] f = lines.get(i).split("\t", -1);
            try {
                switch (f[0]) {
                    case "S" -> source = unescape(f[1]);
                    case "K" -> chunker = f[1];
                    case "D" -> directories.add(unescape(f[1]));
                    case "F" -> files.add(new FileEntry(
                            unescape(f[4]), Long.parseLong(f[1]), Long.parseLong(f[2]), f[3], new ArrayList<>()));
                    case "C" -> {
                        if (f[1].length() != 64) {
                            throw new IllegalArgumentException("bad hash");
                        }
                        files.getLast().chunks().add(new ChunkRef(f[1], Integer.parseInt(f[2])));
                    }
                    default -> throw new IllegalArgumentException("unknown record type");
                }
            } catch (RuntimeException e) {
                throw new IOException("Damaged snapshot " + id + " at line " + (i + 1), e);
            }
        }
        return new Snapshot(id, source, chunker, directories, files);
    }

    private static String unescape(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                c = switch (text.charAt(++i)) {
                    case 't' -> '\t';
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    default -> '\\';
                };
            }
            out.append(c);
        }
        return out.toString();
    }
}
