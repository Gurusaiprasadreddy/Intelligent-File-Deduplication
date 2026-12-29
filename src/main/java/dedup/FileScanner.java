package dedup;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Walks a directory tree. Links are never followed, and anything that cannot be read is
 * recorded in {@link Result#skipped()} instead of aborting the walk.
 */
final class FileScanner {
    record ScannedFile(Path path, long size, long modifiedMillis) {}

    record Skipped(Path path, String reason) {}

    record Result(List<ScannedFile> files, List<Path> directories, List<Skipped> skipped) {
        long totalBytes() {
            return files.stream().mapToLong(ScannedFile::size).sum();
        }
    }

    private FileScanner() {}

    /** @param exclude a directory to leave out (such as the chunk store), or null */
    static Result scan(Path root, Path exclude) throws IOException {
        if (!Files.isDirectory(root)) {
            throw new NotDirectoryException(root.toString());
        }
        Path start = root.toRealPath();
        Path excluded = exclude != null && Files.exists(exclude) ? exclude.toRealPath() : null;
        Result result = new Result(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());

        Files.walkFileTree(start, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (dir.equals(excluded)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (!dir.equals(start)) {
                    if (attrs.isOther() && isJunction(dir)) {
                        result.skipped().add(new Skipped(dir, "directory junction"));
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    result.directories().add(dir);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile()) {
                    result.files().add(new ScannedFile(file, attrs.size(), attrs.lastModifiedTime().toMillis()));
                } else {
                    result.skipped().add(new Skipped(file, "link or special file"));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                result.skipped().add(new Skipped(file, e.toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException e) {
                if (e != null) {
                    result.skipped().add(new Skipped(dir, e.toString()));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        result.files().sort(Comparator.comparing(ScannedFile::path));
        return result;
    }

    /** Windows junctions look like plain directories, but resolve to somewhere else. */
    private static boolean isJunction(Path dir) throws IOException {
        return !dir.toRealPath().equals(dir.getParent().toRealPath().resolve(dir.getFileName()));
    }
}
