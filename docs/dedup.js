// A JavaScript port of the Java engine in src/main/java/dedup, for the online demo.
// It must cut exactly the same chunks as ContentDefinedChunker.java and FixedChunker.java.

const WINDOW = 8 * 1024 * 1024; // read files in pieces, so large files do not fill memory

/** The gear table: the first 256 values of java.util.Random(0x5EEDCDC).nextLong(), as high and low halves. */
const [GEAR_HIGH, GEAR_LOW] = (() => {
  const mask = (1n << 48n) - 1n;
  let seed = (0x5EEDCDCn ^ 0x5DEECE66Dn) & mask;
  const next = () => {
    seed = (seed * 0x5DEECE66Dn + 0xBn) & mask;
    return BigInt.asIntN(32, seed >> 16n);
  };
  const high = new Uint32Array(256), low = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    const value = BigInt.asUintN(64, (next() << 32n) + next());
    high[i] = Number(value >> 32n);
    low[i] = Number(value & 0xFFFFFFFFn);
  }
  return [high, low];
})();

export function fixedChunker(size) {
  return { max: size, cut: (buffer, offset, available) => Math.min(size, available) };
}

export function contentDefinedChunker(average) {
  const min = average / 4, max = average * 4;
  const bits = Math.log2(average);
  // Only top bits are tested, so the high half of the 64-bit hash is enough for the masks.
  const strict = (-1 << (32 - (bits + 2))) >>> 0;
  const loose = (-1 << (32 - (bits - 2))) >>> 0;
  return {
    max,
    cut(buffer, offset, available) {
      if (available <= min) return available;
      const limit = Math.min(available, max), normal = Math.min(limit, average);
      let high = 0, low = 0;
      for (let i = min; i < limit; i++) {
        // hash = (hash << 1) + GEAR[byte], in two 32-bit halves with a carry
        const byte = buffer[offset + i];
        const sum = ((low << 1) >>> 0) + GEAR_LOW[byte];
        high = ((high << 1 | low >>> 31) + GEAR_HIGH[byte] + (sum > 0xFFFFFFFF ? 1 : 0)) >>> 0;
        low = sum >>> 0;
        if ((high & (i < normal ? strict : loose)) === 0) return i + 1;
      }
      return limit;
    },
  };
}

async function sha256(data) {
  const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', data));
  let hex = '';
  for (const byte of digest) hex += byte.toString(16).padStart(2, '0');
  return hex;
}

/** Splits a File or Blob into a list of { hash, length }. */
export async function chunkBlob(blob, chunker) {
  const chunks = [];
  let position = 0;
  while (position < blob.size) {
    const buffer = new Uint8Array(await blob.slice(position, position + WINDOW).arrayBuffer());
    const last = position + buffer.length >= blob.size;
    const lengths = [], hashes = [];
    let offset = 0;
    while (offset < buffer.length && (last || buffer.length - offset >= chunker.max)) {
      const length = chunker.cut(buffer, offset, buffer.length - offset);
      hashes.push(sha256(buffer.subarray(offset, offset + length)));
      lengths.push(length);
      offset += length;
    }
    (await Promise.all(hashes)).forEach((hash, i) => chunks.push({ hash, length: lengths[i] }));
    position += offset;
  }
  return chunks;
}

/**
 * Measures each strategy on a list of { path, blob }. Browsers cannot hash a large file piece by
 * piece, so identical files are found by hashing their chunk list: equal content gives equal chunks.
 */
export async function analyze(files, size, onProgress = () => {}) {
  const chunkers = { fixed: fixedChunker(size), cdc: contentDefinedChunker(size) };
  const unique = { fixed: new Map(), cdc: new Map() };
  const byContent = new Map();
  const skipped = [];
  let bytes = 0, read = 0;
  for (const [index, { path, blob }] of files.entries()) {
    onProgress(index, files.length);
    let lists;
    try {
      lists = { fixed: await chunkBlob(blob, chunkers.fixed), cdc: await chunkBlob(blob, chunkers.cdc) };
    } catch (e) {
      skipped.push(`${path} - ${e.message}`);
      continue;
    }
    read++;
    bytes += blob.size;
    for (const kind of ['fixed', 'cdc']) {
      for (const chunk of lists[kind]) unique[kind].set(chunk.hash, chunk.length);
    }
    const content = await sha256(new TextEncoder().encode(lists.cdc.map(c => c.hash).join()));
    if (!byContent.has(content)) byContent.set(content, { size: blob.size, paths: [] });
    byContent.get(content).paths.push(path);
  }
  const groups = [...byContent.values()].filter(g => g.size > 0 && g.paths.length > 1)
    .map(g => ({ ...g, wasted: g.size * (g.paths.length - 1) })).sort((a, b) => b.wasted - a.wasted);
  const reclaimable = groups.reduce((sum, g) => sum + g.wasted, 0);
  const redundant = groups.reduce((sum, g) => sum + g.paths.length - 1, 0);
  const total = map => [...map.values()].reduce((sum, length) => sum + length, 0);
  return {
    files: read, bytes, reclaimable, groups, skipped,
    strategies: [
      { name: 'No deduplication', units: read, stored: bytes },
      { name: 'Whole files', units: read - redundant, stored: bytes - reclaimable },
      { name: 'Fixed-size chunks', units: unique.fixed.size, stored: total(unique.fixed), chunks: true },
      { name: 'Content-defined chunks', units: unique.cdc.size, stored: total(unique.cdc), chunks: true },
    ],
  };
}

/** Changed bytes in each of up to 120 equal parts of the file, plus their total. */
function changes(chunks, reference, fileSize) {
  const known = new Set(reference.map(c => c.hash));
  const count = Math.min(120, fileSize);
  const cells = new Array(count).fill(0);
  const edge = i => Math.floor(fileSize * i / count);
  let offset = 0, changed = 0, cell = 0;
  for (const { hash, length } of chunks) {
    const end = offset + length;
    while (cell < count && edge(cell + 1) <= offset) cell++;
    if (!known.has(hash)) {
      changed += length;
      for (let i = cell; i < count && edge(i) < end; i++) {
        cells[i] += Math.min(end, edge(i + 1)) - Math.max(offset, edge(i));
      }
    }
    offset = end;
  }
  return { cells, changed };
}

export async function compare(oldBlob, newBlob, size) {
  const results = [];
  for (const [kind, chunker] of [['fixed', fixedChunker(size)], ['cdc', contentDefinedChunker(size)]]) {
    const before = await chunkBlob(oldBlob, chunker), after = await chunkBlob(newBlob, chunker);
    const removed = changes(before, after, oldBlob.size), added = changes(after, before, newBlob.size);
    results.push({
      kind, blocks: after.length, oldBytes: oldBlob.size, newBytes: newBlob.size,
      added: added.changed, reused: newBlob.size - added.changed, oldCells: removed.cells, newCells: added.cells,
    });
  }
  return results;
}

/** The same scenario as SampleData.java, with a fixed seed so every visit shows the same numbers. */
export function sampleFiles() {
  const MiB = 1024 * 1024;
  let state = 42;
  const random = size => {
    const words = new Uint32Array(Math.ceil(size / 4));
    for (let i = 0; i < words.length; i++) {
      state ^= state << 13; state ^= state >>> 17; state ^= state << 5; // xorshift32
      words[i] = state;
    }
    return new Uint8Array(words.buffer, 0, size);
  };
  const video = random(16 * MiB), photo = random(3 * MiB);
  const file = (path, ...parts) => ({ path, blob: new Blob(parts) });
  return [
    file('files/docs/archive.bin', random(4 * MiB)),
    file('files/docs/notes.txt', 'Meeting notes\n'),
    file('files/media/photo.bin', photo),
    file('files/media/video-edited.bin', video.subarray(0, 1000), random(5), video.subarray(1000)),
    file('files/media/video.bin', video),
    file('files/old-laptop/photo-copy-2.bin', photo),
    file('files/old-laptop/photo-copy.bin', photo),
    file('files/old-laptop/video.bin', video),
  ];
}
