# Intelligent File Deduplication & Storage Optimization Engine

A Java 21 command line tool that finds duplicate files, splits files into chunks, stores each
unique chunk once, and measures the space saved. It uses only the JDK.

**[Try the online demo](https://gurusaiprasadreddy.github.io/Intelligent-File-Deduplication/)** in your
browser (nothing is uploaded), or [download the latest release](https://github.com/Gurusaiprasadreddy/Intelligent-File-Deduplication/releases/latest).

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

Needs JDK 21 or newer. In PowerShell:

```
.\build.cmd test        # compile, package, run the tests
.\dedup.cmd             # show all commands
```

| Command | Purpose |
|---|---|
| `dedup scan <dir>` | List identical files |
| `dedup analyze <dir>` | Compare the savings of each strategy |
| `dedup diff <old> <new>` | Show which blocks of a file changed |
| `dedup backup <dir> <store>` | Save a deduplicated snapshot |
| `dedup list <store>` | List snapshots |
| `dedup changes <store>` | Files added, modified or deleted between the last two snapshots |
| `dedup restore <store> latest <target>` | Rebuild a snapshot, checking every hash |
| `dedup verify <store>` | Find missing or corrupt chunks |
| `dedup stats <store>` | Storage savings across all snapshots |

`scan`, `analyze` and `diff` only read. No command deletes or changes your source files.

## Dashboard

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
   snapshot adds only the changed blocks. *Verify* re-reads every chunk.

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
| 7. Back up and restore | `Snapshot`, `BackupEngine` | A file becomes an ordered list of chunk hashes |
| 8. Measure savings | `SavingsAnalyzer`, `BackupEngine.stats` | Logical size compared with stored size |
| 9. Command line | `Main` | Argument parsing and reports |
| 10. Dashboard | `Dashboard`, `dashboard.html`, `SampleData` | The JDK's built-in `HttpServer` with a small JSON API |

The online demo is in `docs/`, served by GitHub Pages. `docs/dedup.js` repeats the chunking in
JavaScript and must stay in step with the Java chunkers.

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
