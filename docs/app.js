import { analyze, compare, sampleFiles } from './dedup.js';

const $ = selector => document.querySelector(selector);
const tabs = ['analyze', 'compare'];

// --- helpers. All data goes in as text nodes, never as HTML. ---
function h(tag, attrs = {}, ...children) {
  const svg = ['svg', 'path', 'line', 'text', 'rect', 'g'].includes(tag);
  const node = svg ? document.createElementNS('http://www.w3.org/2000/svg', tag) : document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (key === 'style') Object.assign(node.style, value); else node.setAttribute(key, value);
  }
  node.append(...children.flat().map(c => c instanceof Node ? c : String(c)));
  return node;
}
function bytes(n) {
  if (Math.abs(n) < 1024) return n + ' B';
  let unit = -1;
  do { n /= 1024; unit++; } while (Math.abs(n) >= 1024 && unit < 4);
  return n.toFixed(1) + ' ' + 'KMGTP'[unit] + 'iB';
}
const count = n => n.toLocaleString('en');
const plural = (n, word) => `${count(n)} ${word}${n === 1 ? '' : 's'}`;
// Never rounds "almost all" up to 100% or "a little" down to 0%.
function percent(part, whole) {
  if (!whole) return '0%';
  const p = 100 * part / whole;
  if (p > 99.9 && p < 100) return '>99.9%';
  if (p > 0 && p < 0.1) return '<0.1%';
  return (p % 1 ? p.toFixed(1) : p) + '%';
}
function table(headers, rows) {
  // A header starting with '#' marks a numeric column.
  const cls = i => headers[i][0] === '#' ? { class: 'n' } : {};
  return h('div', { class: 'scroll' }, h('table', {},
    h('thead', {}, h('tr', {}, headers.map((t, i) => h('th', cls(i), t.replace('#', ''))))),
    h('tbody', {}, rows.map(row => h('tr', {}, row.map((c, i) => h('td', cls(i), c)))))));
}
const tableView = (headers, rows) => h('details', {}, h('summary', {}, 'View as table'), table(headers, rows));
const card = (title, sub, ...rest) => h('div', { class: 'card' }, h('h2', {}, title), h('p', { class: 'sub' }, sub), rest);
const tile = (label, value, note, hero) => h('div', { class: 'card tile' + (hero ? ' hero' : '') },
  h('span', { class: 'sub' }, label), h('b', {}, value), h('span', { class: 'sub' }, note));
const legend = items => h('div', { class: 'legend' }, items.map(([name, color]) =>
  h('span', {}, h('i', { style: { background: color } }), name)));

const tip = $('#tip');
function tooltip(node, value, ...lines) {
  const show = (x, y) => {
    tip.replaceChildren(h('b', {}, value), ...lines.map(l => h('div', {}, l)));
    tip.hidden = false;
    const box = tip.getBoundingClientRect();
    tip.style.left = Math.max(8, Math.min(x + 14, innerWidth - box.width - 8)) + 'px';
    tip.style.top = Math.max(8, y - box.height - 12) + 'px';
  };
  node.addEventListener('pointermove', e => show(e.clientX, e.clientY));
  node.addEventListener('focus', () => { const r = node.getBoundingClientRect(); show(r.left + r.width / 2, r.top); });
  for (const type of ['pointerleave', 'blur']) node.addEventListener(type, () => { tip.hidden = true; });
  return node;
}
function status(text, kind = '') { $('#status').textContent = text; $('#status').className = kind; }


let working = false;
async function busy(text, task) {
  if (working) return;
  working = true;
  tip.hidden = true;
  status(text);
  document.body.classList.add('busy-page');
  document.querySelectorAll('.out').forEach(o => o.classList.add('busy'));
  try { await task(); } catch (e) { status(e.message, 'error'); } finally {
    working = false;
    document.body.classList.remove('busy-page');
    document.querySelectorAll('.out').forEach(o => o.classList.remove('busy'));
  }
}

// --- Savings ---
let chosen = []; // { path, blob }
async function showSavings() {
  $('#analyze-chosen').textContent = plural(chosen.length, 'file') + ' chosen';
  const r = await analyze(chosen, Number($('#analyze-size').value),
    (index, total) => status(`Analyzing file ${count(index + 1)} of ${count(total)}...`));
  const best = r.strategies.at(-1);
  const max = Math.max(1, r.bytes);
  const bars = h('div', { class: 'bars' }, r.strategies.flatMap(s => [
    h('div', {}, s.name),
    tooltip(h('div', { class: 'track', tabindex: 0 },
      h('div', { class: 'bar' + (s === best ? ' on' : ''), style: { width: 100 * s.stored / max + '%' } }),
      h('span', {}, bytes(s.stored))),
      bytes(s.stored) + ' stored', `${percent(r.bytes - s.stored, r.bytes)} saved`,
      plural(s.units, s.chunks ? 'unique chunk' : 'file'))]));
  const shown = r.groups.slice(0, 50);
  $('#analyze .out').replaceChildren(
    h('div', { class: 'tiles' },
      tile('Space saved with content-defined chunks', percent(r.bytes - best.stored, r.bytes), `${bytes(r.bytes)} would fit in ${bytes(best.stored)}`, true),
      tile('Files analyzed', count(r.files), bytes(r.bytes) + ' in total'),
      tile('In duplicate files', bytes(r.reclaimable), plural(r.groups.length, 'group') + ' of identical files')),
    card('Storage needed by each strategy', 'Lower is better', bars,
      tableView(['Strategy', '#Unique pieces', '#Stored', '#Saved'], r.strategies.map(s =>
        [s.name, count(s.units), bytes(s.stored), percent(r.bytes - s.stored, r.bytes)]))),
    card('Identical files', r.groups.length > shown.length ? `Largest ${shown.length} of ${count(r.groups.length)} groups` : 'Same content, saved more than once',
      shown.length ? table(['Files', '#Copies', '#Size each', '#Wasted'], shown.map(g => [
        h('div', {}, g.paths.slice(0, 50).map(p => h('div', {}, p)), g.paths.length > 50 ? `and ${count(g.paths.length - 50)} more` : ''),
        count(g.paths.length), bytes(g.size), bytes(g.wasted)])) : h('p', {}, 'No identical files found.')));
  if (r.skipped.length) status(`Analyzed ${plural(r.files, 'file')}. Skipped ${plural(r.skipped.length, 'file')}: ${r.skipped.slice(0, 3).join('; ')}`, 'error');
  else status(`Analyzed ${plural(r.files, 'file')}.`, 'ok');
}

// --- Compare ---
const versions = { old: null, new: null }; // { path, blob }
function strip(label, cells, total) {
  const cellSize = total / cells.length;
  const changedCells = cells.filter(c => c > 0).length;
  return h('div', { class: 'strip-row' }, h('span', { class: 'sub' }, label),
    h('div', { class: 'strip', role: 'img', 'aria-label': `${label} file: ${changedCells} of ${cells.length} parts contain changed blocks` },
      cells.map((changed, i) => tooltip(h('div', { class: 'cell' + (changed ? ' new' : '') }),
        changed ? bytes(changed) + ' in changed blocks' : 'All blocks shared',
        `${label} file, ${bytes(Math.floor(i * cellSize))} to ${bytes(Math.floor((i + 1) * cellSize))}`))));
}
async function showComparison() {
  const name = v => v ? v.path.split('/').pop() : 'not chosen';
  $('#compare-chosen').textContent = `Old: ${name(versions.old)}, new: ${name(versions.new)}`;
  if (!versions.old || !versions.new) { status(''); return; }
  const results = await compare(versions.old.blob, versions.new.blob, Number($('#compare-size').value));
  const names = { fixed: ['Fixed-size chunks', 'Cut every N bytes, so an insertion shifts everything after it'],
    cdc: ['Content-defined chunks', 'Cut where the content matches a pattern, so boundaries move with the data'] };
  $('#compare .out').replaceChildren(
    h('p', { style: { marginBottom: '8px' } }, h('b', {}, name(versions.old)), ' compared with ', h('b', {}, name(versions.new))),
    legend([['Shared by both versions', 'var(--s1)'], ['Contains changed blocks', 'var(--s2)']]),
    ...results.map(r => card(...names[r.kind],
      h('div', { class: 'verdict' }, h('b', {}, `${percent(r.reused, r.newBytes)} reused`),
        h('span', { class: 'sub' }, `${bytes(r.added)} of ${bytes(r.newBytes)} would be stored again`)),
      strip('Old', r.oldCells, r.oldBytes), strip('New', r.newCells, r.newBytes))),
    h('div', { class: 'card' }, table(['Chunking', '#Blocks in new file', '#Reused', '#Stored again'],
      results.map(r => [names[r.kind][0], count(r.blocks), bytes(r.reused), bytes(r.added)])),
      h('p', { class: 'sub', style: { marginTop: '12px' } }, 'Each strip shows a whole file from start to end in up to 120 equal parts. A part is orange if any block in it changed, so small changes look larger than they are.')));
  status('Compared both versions.', 'ok');
}

// --- wiring ---
function select(name) {
  for (const tab of tabs) {
    $('#' + tab).hidden = tab !== name;
    $('#tab-' + tab).setAttribute('aria-selected', tab === name);
    $('#tab-' + tab).tabIndex = tab === name ? 0 : -1;
  }
  if (!working) status('');
  history.replaceState(null, '', '#' + name);
}
tabs.forEach((tab, i) => {
  $('#tab-' + tab).addEventListener('click', () => select(tab));
  $('#tab-' + tab).addEventListener('keydown', e => {
    const move = { ArrowRight: 1, ArrowLeft: -1 }[e.key];
    if (move) { const next = tabs[(i + move + tabs.length) % tabs.length]; select(next); $('#tab-' + next).focus(); }
  });
});
for (const [id, show, ready] of [['analyze', showSavings, () => chosen.length], ['compare', showComparison, () => versions.old && versions.new]]) {
  const sizes = $(`#${id}-size`);
  sizes.append(...[4, 16, 64, 256, 1024].map(k => h('option', { value: k * 1024 }, k < 1024 ? k + ' KiB' : '1 MiB')));
  sizes.value = 16 * 1024;
  sizes.addEventListener('change', () => { if (ready()) busy('Working...', show); });
  $(`#${id} form`).addEventListener('submit', e => e.preventDefault());
}
function onPick(id, use) {
  $('#' + id).addEventListener('change', e => {
    const picked = [...e.target.files].map(f => ({ path: f.webkitRelativePath || f.name, blob: f }));
    e.target.value = ''; // so choosing the same files again still counts as a change
    if (picked.length && !working) use(picked);
  });
}
for (const id of ['folder', 'files']) onPick(id, picked => { chosen = picked; busy('Analyzing...', showSavings); });
for (const id of ['old', 'new']) onPick(id, ([file]) => { versions[id] = file; busy('Comparing...', showComparison); });
$('#sample').addEventListener('click', () => busy('Creating sample files...', async () => {
  chosen = sampleFiles();
  versions.old = chosen.find(f => f.path.endsWith('media/video.bin'));
  versions.new = chosen.find(f => f.path.endsWith('video-edited.bin'));
  await showComparison();
  await showSavings();
  status('Sample data is ready in both tabs: 8 files, including copies and an edited version.', 'ok');
}));
select(tabs.includes(location.hash.slice(1)) ? location.hash.slice(1) : 'analyze');
