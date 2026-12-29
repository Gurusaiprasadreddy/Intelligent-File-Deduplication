# Intelligent File Deduplication & Storage Optimization Engine

A Java 21 desktop app and command line tool that finds duplicate files, splits files into chunks, stores each
unique chunk once, and measures the space saved. It uses JavaFX for the app and
SQLite for its metadata; the algorithms are written from scratch.

**Live demo: <https://intelligent-file-deduplication.onrender.com>**
(runs in your browser; your files are not uploaded)

[Download the latest release](https://github.com/Gurusaiprasadreddy/Intelligent-File-Deduplication/releases/latest).

## The problem

Disks fill up with repeated data, in two forms:

1. **Identical files**: the same photo in three folders. Hash each file; equal hashes mean equal content.
2. **Nearly identical files**: version 2 of a 200 MB file with a small edit. The whole-file hashes
   differ, so approach 1 saves nothing. The files must be compared piece by piece.

The interesting part is where to cut the pieces. With **fixed-size** chunks, inserting one byte at
the start shifts every later boundary, and no chunk matches any more. **Content-defined chunking**
(CDC) cuts where a rolling hash of the nearby bytes hits a pattern, so boundaries move with the
content and only the chunks around the edit change.

Measured on 600 MB of random data: a 200 MB file, an exact copy, and a copy with 5 bytes inserted
near the start (`dedup analyze`, 16K chunks):

| Strategy | Stored | Saved |
|---|---|---|
| No dedup | 600 MiB | 0% |
| Whole file | 400 MiB | 33.3% |
| Fixed-size chunks | 400 MiB | 33.3% |
| Content-defined chunks | 200 MiB | 66.7% |

## Build and run

Needs Windows, JDK 21 or newer, and internet access for the first build. In PowerShell:

```
.\build.cmd test        # compile, run the tests, create target\dedup.jar
.\dedup.cmd app         # open the desktop app
.\dedup.cmd             # show all commands
```

Maven does not need to be installed: the included wrapper downloads it. On Linux or macOS, run
`./mvnw package` and then `java -jar target/dedup.jar`. The jar contains the JavaFX and native
libraries of the system it was built on.

| Command | Purpose |
|---|---|
| `dedup app` | Open the desktop app |
| `dedup dashboard` | Open the web dashboard |
| `dedup scan <dir>` | List identical files |
| `dedup analyze <dir>` | Compare the savings of each strategy |
| `dedup diff <old> <new>` | Show which blocks of a file changed |
| `dedup backup <dir> <store>` | Save a deduplicated snapshot |
| `dedup list <store>` | List snapshots |
| `dedup changes <store>` | Files added, modified or deleted between the last two snapshots |
| `dedup restore <store> latest <target>` | Rebuild a snapshot, checking every hash |
| `dedup verify <store>` | Find missing or corrupt chunks |
| `dedup stats <store>` | Storage savings across all snapshots |
| `dedup benchmark <dir>` | Time chunk sizes, chunkers and threads |

Add `--csv report.csv` to `scan`, `analyze`, `benchmark` or `stats` to save the report for a spreadsheet.

`scan`, `analyze`, `diff` and `benchmark` only read. No command deletes or changes your source files.

## Desktop app

`.\dedup.cmd app` opens a JavaFX window with three tabs:

- **Savings**: choose a folder, compare the four strategies, list identical files, export CSV.
- **Backups**: back up, verify, see what changed, and restore any snapshot to an empty folder.
- **Benchmark**: compare chunk sizes, fixed-size against content-defined chunks, and one thread against many.

JavaFX prints an "Unsupported JavaFX configuration" warning at startup because it is packed into a
single jar. It is harmless.

## Web dashboard

```
.\dedup.cmd dashboard
```

This opens a page in your browser. It is served from your own computer only and needs no internet.
A two-minute demo:

1. **Load sample data** creates 61 MB of temporary files and fills in all three tabs.
2. **Savings** shows the storage each strategy needs, and lists the identical files.
3. **Compare versions** shows two versions of a file that differ by 5 inserted bytes. With fixed-size
   chunks every block changed; with content-defined chunks only the first one did.
4. **Backups**: click *Back up now*, then *Edit sample files*, then *Back up now* again. Each new
   snapshot adds only the changed blocks. *Verify* re-reads every chunk, and
   *Restore* rebuilds a snapshot.

You can also enter your own folders. Press Ctrl+C in the terminal to stop the dashboard, which also
deletes the sample files and any store inside the sample folder. If port 8080 is busy, add `--port 8081`.

## How it was built, step by step

Each step depends only on the earlier ones, so this is also a good order to read the code.

| Step | Code | Idea |
|---|---|---|
| 1. Walk the file system | `FileScanner` | `Files.walkFileTree`; never follow links, report unreadable files and carry on |
| 2. Hash content | `Hashes` | SHA-256 over a 128 KiB buffer, so file size does not affect memory |
| 3. Find duplicates | `DuplicateFinder` | Compare size, then the first 4 KiB, then the whole file; hash on a small thread pool |
| 4. Cut into chunks | `Chunker`, `FixedChunker`, `ContentDefinedChunker` | One streaming loop, two ways to choose a boundary |
| 5. Detect changed blocks | `ChunkRef`, `BlockDiff` | Set difference of chunk hashes, merged into byte ranges |
| 6. Store chunks once | `ChunkStore` | File name = hash of content; write to a temp file, then rename |
| 7. Record metadata | `MetadataDatabase`, `Snapshot` | SQLite tables; a file is an ordered list of chunks |
| 8. Back up and restore | `BackupEngine` | Save chunks first, then the snapshot in one transaction |
| 9. Use all processor cores | `ParallelChunker` | Many small files at once; many chunks of a large file at once |
| 10. Measure and report | `SavingsAnalyzer`, `Benchmark`, `Report` | Logical size compared with stored size; CSV export |
| 11. Command line | `Main` | Argument parsing and reports |
| 12. Desktop app | `DesktopApp` | JavaFX, with work on a background thread so the window never freezes |
| 13. Web dashboard | `Dashboard`, `dashboard.html`, `SampleData` | The JDK's built-in `HttpServer` with a small JSON API |

The online demo is in `docs/`, hosted on Render and GitHub Pages. `docs/dedup.js` repeats the chunking in
JavaScript and must stay in step with the Java chunkers.

## How data is stored

```
store/objects/ab/abcd...    one file per unique chunk, named by its SHA-256
store/metadata.db           SQLite database
```

| Table | Holds |
|---|---|
| `snapshots` | One row per backup: time, source folder, chunker |
| `directories` | Folders in a snapshot, so empty ones are restored too |
| `files` | Path, size, modified time and SHA-256 of each file |
| `chunks` | The chunk hash index: each unique hash once |
| `file_chunks` | Which chunks make up a file, in order |

Stores made by version 1.0.0, which kept snapshots in text files, are imported when first opened.

## Benchmark

240 MB of random data (a file, an exact copy, and a copy with 5 bytes inserted) on a 16-thread PC,
with the files already in memory. Results vary by computer; run `dedup benchmark` for your own.

| Chunk size | Fixed: saved | Fixed: speed | CDC: saved | CDC: speed | CDC chunks to track |
|---|---|---|---|---|---|
| 4 KiB | 33.3% | 1526 MiB/s | 66.7% | 650 MiB/s | 17,155 |
| 16 KiB | 33.3% | 1775 MiB/s | 66.7% | 739 MiB/s | 4,297 |
| 64 KiB | 33.3% | 1895 MiB/s | 66.6% | 798 MiB/s | 1,076 |
| 256 KiB | 33.3% | 1565 MiB/s | 66.5% | 761 MiB/s | 266 |
| 1 MiB | 33.3% | 1209 MiB/s | 66.2% | 796 MiB/s | 70 |

CDC saves twice as much here but runs at about half the speed, because it examines nearly every byte
to find boundaries. That search is sequential within a file, so for large files extra threads make
CDC only about 1.3 to 1.5 times faster.

## The algorithms

**Duplicate search.** Files with a unique size cannot have a duplicate, so they are never opened.
Only files that match in both size and first 4 KiB are read completely.

**Content-defined chunking** (FastCDC style). For each byte, `hash = (hash << 1) + GEAR[byte]`.
Each shift pushes old bytes out, so the hash depends on the last 64 bytes only. A chunk ends when
certain top bits are all zero. Chunks are kept between a quarter of and four times the average
size, and the test is stricter before the average and looser after it, to keep sizes even.

**Savings** = `1 - stored / logical`; **dedup ratio** = `logical / stored`. `stats` counts snapshot
metadata as part of the stored size.

**Choosing a chunk size.** Smaller chunks find more duplicates but need more metadata and more
small files in the store. The default is 16K; try `--size 64K` or more for large media.

## Limits

- Two files with equal SHA-256 are treated as identical. No collision has ever been found.
- Chunks are not compressed or encrypted.
- Permissions, links and alternate data streams are not backed up.
- Already hard-linked files are reported by `scan` as duplicates although they share space.
- Sizes are content bytes. The file system rounds each stored chunk up to its cluster size.
- A file being written during a backup is saved as it was read, which may mix old and new content.
- Old snapshots cannot be pruned yet.

## Ideas for extending it

1. Compress chunks before storing them (`java.util.zip`).
2. `forget <snapshot>` plus garbage collection of unreferenced chunks.
3. Skip unchanged files by size and modified time for faster repeat backups.
4. Pack many chunks into one file, with an index, to avoid millions of small files.
