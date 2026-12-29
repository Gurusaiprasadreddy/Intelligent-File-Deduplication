package dedup;

import dedup.Snapshot.FileEntry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** File-level differences between two snapshots, with block-level detail for modified files. */
record SnapshotDiff(List<Change> changes, int unchanged) {
    /** @param newBlockBytes bytes in blocks the previous version did not have; 0 for deleted files */
    record Change(String kind, String path, long size, long newBlockBytes) {}

    static SnapshotDiff between(Snapshot before, Snapshot after) {
        Map<String, FileEntry> old = new LinkedHashMap<>();
        before.files().forEach(f -> old.put(f.path(), f));
        List<Change> changes = new ArrayList<>();
        int unchanged = 0;
        for (FileEntry file : after.files()) {
            FileEntry previous = old.remove(file.path());
            if (previous == null) {
                changes.add(new Change("added", file.path(), file.size(), file.size()));
            } else if (previous.hash().equals(file.hash())) {
                unchanged++;
            } else {
                long added = BlockDiff.between(previous.chunks(), file.chunks()).addedBytes();
                changes.add(new Change("modified", file.path(), file.size(), added));
            }
        }
        old.values().forEach(f -> changes.add(new Change("deleted", f.path(), f.size(), 0)));
        return new SnapshotDiff(changes, unchanged);
    }
}
