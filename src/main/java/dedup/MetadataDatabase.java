package dedup;

import dedup.Snapshot.FileEntry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * The SQLite database that records snapshots, their files, and the ordered chunks of each file.
 * Chunk contents are not in here; they are files in the {@link ChunkStore}.
 *
 * <p>A connection is opened per operation, so nothing stays locked between commands.
 */
final class MetadataDatabase {
    private static final int SCHEMA_VERSION = 1;

    private static final String[] SCHEMA = {
        """
        CREATE TABLE snapshots (
            id       TEXT PRIMARY KEY,           -- UTC timestamp, so ids sort by time
            source   TEXT NOT NULL,
            chunker  TEXT NOT NULL
        )""",
        """
        CREATE TABLE directories (
            snapshot_id  TEXT NOT NULL REFERENCES snapshots(id),
            path         TEXT NOT NULL,
            PRIMARY KEY (snapshot_id, path)
        ) WITHOUT ROWID""",
        """
        CREATE TABLE files (
            id               INTEGER PRIMARY KEY,
            snapshot_id      TEXT NOT NULL REFERENCES snapshots(id),
            path             TEXT NOT NULL,
            size             INTEGER NOT NULL,
            modified_millis  INTEGER NOT NULL,
            hash             TEXT NOT NULL,      -- SHA-256 of the whole file
            UNIQUE (snapshot_id, path)
        )""",
        """
        CREATE TABLE chunks (                    -- the chunk hash index
            id      INTEGER PRIMARY KEY,
            hash    TEXT NOT NULL UNIQUE,
            length  INTEGER NOT NULL
        )""",
        """
        CREATE TABLE file_chunks (               -- which chunks make up a file, in order
            file_id   INTEGER NOT NULL REFERENCES files(id),
            position  INTEGER NOT NULL,
            chunk_id  INTEGER NOT NULL REFERENCES chunks(id),
            PRIMARY KEY (file_id, position)
        ) WITHOUT ROWID"""
    };

    private interface Query<T> {
        T run(Connection connection) throws SQLException;
    }

    private final Path file;

    /** Opens the database, creating the tables if it is new. */
    MetadataDatabase(Path file) throws IOException {
        this.file = file;
        int version = inTransaction(connection -> {
            try (Statement statement = connection.createStatement()) {
                int current;
                try (ResultSet row = statement.executeQuery("PRAGMA user_version")) {
                    current = row.getInt(1);
                }
                if (current == 0) {
                    for (String table : SCHEMA) {
                        statement.executeUpdate(table);
                    }
                    statement.executeUpdate("PRAGMA user_version = " + SCHEMA_VERSION);
                    current = SCHEMA_VERSION;
                }
                return current;
            }
        });
        if (version != SCHEMA_VERSION) {
            throw new IOException("This store was made by a newer version of dedup: " + file);
        }
    }

    /** Saves a snapshot completely or, if anything fails, not at all. */
    void save(Snapshot snapshot) throws IOException {
        inTransaction(connection -> {
            try (PreparedStatement addSnapshot = connection.prepareStatement("INSERT INTO snapshots VALUES (?, ?, ?)");
                    PreparedStatement addDirectory = connection.prepareStatement("INSERT INTO directories VALUES (?, ?)");
                    PreparedStatement addFile = connection.prepareStatement(
                            "INSERT INTO files (snapshot_id, path, size, modified_millis, hash) VALUES (?, ?, ?, ?, ?) RETURNING id");
                    PreparedStatement addChunk = connection.prepareStatement(
                            "INSERT OR IGNORE INTO chunks (hash, length) VALUES (?, ?)");
                    PreparedStatement linkChunk = connection.prepareStatement(
                            "INSERT INTO file_chunks SELECT ?, ?, id FROM chunks WHERE hash = ?")) {
                set(addSnapshot, snapshot.id(), snapshot.source(), snapshot.chunker()).executeUpdate();
                for (String directory : snapshot.directories()) {
                    set(addDirectory, snapshot.id(), directory).executeUpdate();
                }
                for (FileEntry entry : snapshot.files()) {
                    long fileId;
                    set(addFile, snapshot.id(), entry.path(), entry.size(), entry.modifiedMillis(), entry.hash());
                    try (ResultSet row = addFile.executeQuery()) {
                        row.next();
                        fileId = row.getLong(1);
                    }
                    int position = 0;
                    for (ChunkRef chunk : entry.chunks()) {
                        set(addChunk, chunk.hash(), chunk.length()).executeUpdate();
                        set(linkChunk, fileId, position++, chunk.hash()).executeUpdate();
                    }
                }
                return null;
            }
        });
    }

    /** Snapshot ids, oldest first. */
    List<String> snapshotIds() throws IOException {
        return read(connection -> {
            List<String> ids = new ArrayList<>();
            try (Statement statement = connection.createStatement();
                    ResultSet rows = statement.executeQuery("SELECT id FROM snapshots ORDER BY id")) {
                while (rows.next()) {
                    ids.add(rows.getString(1));
                }
            }
            return ids;
        });
    }

    Snapshot load(String id) throws IOException {
        Snapshot snapshot = read(connection -> {
            String source;
            String chunker;
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT source, chunker FROM snapshots WHERE id = ?");
                    ResultSet row = set(query, id).executeQuery()) {
                if (!row.next()) {
                    return null;
                }
                source = row.getString(1);
                chunker = row.getString(2);
            }
            List<String> directories = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT path FROM directories WHERE snapshot_id = ? ORDER BY path");
                    ResultSet rows = set(query, id).executeQuery()) {
                while (rows.next()) {
                    directories.add(rows.getString(1));
                }
            }
            return new Snapshot(id, source, chunker, directories, loadFiles(connection, id));
        });
        if (snapshot == null) {
            throw new IOException("No such snapshot: " + id);
        }
        return snapshot;
    }

    private static List<FileEntry> loadFiles(Connection connection, String snapshotId) throws SQLException {
        List<FileEntry> files = new ArrayList<>();
        // One row per chunk; an empty file has one row whose chunk columns are null.
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT f.id, f.path, f.size, f.modified_millis, f.hash, c.hash, c.length
                FROM files f
                LEFT JOIN file_chunks fc ON fc.file_id = f.id
                LEFT JOIN chunks c ON c.id = fc.chunk_id
                WHERE f.snapshot_id = ?
                ORDER BY f.id, fc.position""");
                ResultSet rows = set(query, snapshotId).executeQuery()) {
            long currentId = -1;
            while (rows.next()) {
                if (rows.getLong(1) != currentId) {
                    currentId = rows.getLong(1);
                    files.add(new FileEntry(rows.getString(2), rows.getLong(3), rows.getLong(4), rows.getString(5),
                            new ArrayList<>()));
                }
                String chunkHash = rows.getString(6);
                if (chunkHash != null) {
                    files.getLast().chunks().add(new ChunkRef(chunkHash, rows.getInt(7)));
                }
            }
        }
        return files;
    }

    long sizeOnDisk() throws IOException {
        return Files.size(file);
    }

    private static PreparedStatement set(PreparedStatement statement, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            statement.setObject(i + 1, values[i]);
        }
        return statement;
    }

    private <T> T read(Query<T> query) throws IOException {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file)) {
            return query.run(connection);
        } catch (SQLException e) {
            throw new IOException("Store database error: " + e.getMessage(), e);
        }
    }

    private <T> T inTransaction(Query<T> query) throws IOException {
        return read(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA foreign_keys = ON");
            }
            connection.setAutoCommit(false);
            T result = query.run(connection); // closing without a commit rolls back
            connection.commit();
            return result;
        });
    }
}
