package dedup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;
import java.util.stream.Stream;

/** Generated files for demos, in a temp directory that is deleted again on {@link #delete()}. */
final class SampleData {
    private static final int VIDEO_SIZE = 16 * 1024 * 1024;

    private final Path base;
    private final Random random = new Random(42);
    private int edits;

    private SampleData(Path base) {
        this.base = base;
    }

    static SampleData create() throws IOException {
        SampleData sample = new SampleData(Files.createTempDirectory("dedup-demo-").toRealPath());
        byte[] video = sample.bytes(VIDEO_SIZE);
        sample.write("media/video.bin", video);
        sample.write("old-laptop/video.bin", video);
        sample.write("media/video-edited.bin", insert(video, 1000, sample.bytes(5)));
        byte[] photo = sample.bytes(3 * 1024 * 1024);
        sample.write("media/photo.bin", photo);
        sample.write("old-laptop/photo-copy.bin", photo);
        sample.write("old-laptop/photo-copy-2.bin", photo);
        sample.write("docs/archive.bin", sample.bytes(4 * 1024 * 1024));
        sample.write("docs/notes.txt", "Meeting notes\n".getBytes());
        return sample;
    }

    Path folder() {
        return base.resolve("files");
    }

    Path store() {
        return base.resolve("store");
    }

    Path original() {
        return folder().resolve("media/video.bin");
    }

    Path edited() {
        return folder().resolve("media/video-edited.bin");
    }

    /** Makes a small edit in a large file and adds a small new file. */
    String edit() throws IOException {
        edits++;
        byte[] data = Files.readAllBytes(edited());
        int position = random.nextInt(data.length);
        write("media/video-edited.bin", insert(data, position, bytes(64)));
        write("docs/draft-" + edits + ".bin", bytes(200 * 1024));
        return "Inserted 64 bytes into media/video-edited.bin and added docs/draft-" + edits + ".bin (200 KiB)";
    }

    void delete() throws IOException {
        if (Files.exists(base)) {
            try (Stream<Path> paths = Files.walk(base)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    private void write(String name, byte[] data) throws IOException {
        Path path = folder().resolve(name);
        Files.createDirectories(path.getParent());
        Files.write(path, data);
    }

    private byte[] bytes(int count) {
        byte[] data = new byte[count];
        random.nextBytes(data);
        return data;
    }

    private static byte[] insert(byte[] data, int position, byte[] extra) {
        byte[] result = Arrays.copyOf(data, data.length + extra.length);
        System.arraycopy(extra, 0, result, position, extra.length);
        System.arraycopy(data, position, result, position + extra.length, data.length - position);
        return result;
    }
}
