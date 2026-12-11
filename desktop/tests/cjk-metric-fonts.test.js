// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2231: metric-adjusted copies of the bundled CJK fonts.
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const os = require('node:os')
const crypto = require('node:crypto')
const { deriveMetricFont, buildCollection, collectionFaces, METRIC_FONTS, METRIC_COLLECTIONS, checksum, tableDirectory } = require('../scripts/cjk-metric-fonts')
const { METRIC_FONT_PINS } = require('../scripts/fetch-lowa-assets')

function nameTable(records) {
  // Windows (platform 3) strings are UTF-16BE in real fonts; Mac Roman (platform 1) is single-byte.
  const strings = records.map(([platform, , , , text]) => platform === 3 ? Buffer.from(text, 'utf16le').swap16() : Buffer.from(text, 'latin1'))
  const head = Buffer.alloc(6 + records.length * 12)
  head.writeUInt16BE(0, 0); head.writeUInt16BE(records.length, 2); head.writeUInt16BE(head.length, 4)
  let off = 0
  records.forEach(([platform, encoding, language, id], i) => {
    const r = 6 + i * 12
    head.writeUInt16BE(platform, r); head.writeUInt16BE(encoding, r + 2); head.writeUInt16BE(language, r + 4)
    head.writeUInt16BE(id, r + 6); head.writeUInt16BE(strings[i].length, r + 8); head.writeUInt16BE(off, r + 10)
    off += strings[i].length
  })
  return Buffer.concat([head, ...strings])
}

// A minimal OpenType-shaped font: head (upm 2000), hhea, OS/2, name, DSIG, CFF placeholder.
function fakeFont() {
  const head = Buffer.alloc(54); head.writeUInt16BE(2000, 18); head.writeUInt32BE(0x12345678, 8)
  const hhea = Buffer.alloc(36); hhea.writeInt16BE(2320, 4); hhea.writeInt16BE(-576, 6)
  const os2 = Buffer.alloc(96); os2.writeUInt16BE(2320, 74); os2.writeUInt16BE(576, 76)
  const tables = {
    'CFF ': Buffer.from('glyph outlines stay byte-identical'),
    DSIG: Buffer.alloc(8, 1),
    'OS/2': os2, head, hhea,
    name: nameTable([[1, 0, 0, 1, 'Noto Serif SC'], [3, 1, 0x409, 0, '(c) Adobe'], [3, 1, 0x409, 1, 'Noto Serif SC'],
      [3, 1, 0x409, 7, 'Noto is a trademark of Google Inc.'], [3, 1, 0x409, 13, 'OFL 1.1'], [3, 1, 0x804, 1, 'Noto Serif SC']]),
  }
  const tags = Object.keys(tables).sort()
  const dir = Buffer.alloc(12 + tags.length * 16)
  dir.writeUInt32BE(0x4f54544f, 0); dir.writeUInt16BE(tags.length, 4)
  let offset = dir.length
  const bodies = tags.map((tag, i) => {
    const t = tables[tag], padded = Buffer.concat([t, Buffer.alloc((4 - (t.length % 4)) % 4)])
    dir.write(tag, 12 + i * 16, 4, 'latin1'); dir.writeUInt32BE(offset, 12 + i * 16 + 8); dir.writeUInt32BE(t.length, 12 + i * 16 + 12)
    offset += padded.length
    return padded
  })
  return Buffer.concat([dir, ...bodies])
}

const names = (buf) => {
  const name = tableDirectory(buf).tables.get('name'), out = []
  const storage = name.readUInt16BE(4)
  for (let i = 0; i < name.readUInt16BE(2); i++) {
    const r = 6 + i * 12, len = name.readUInt16BE(r + 8), off = name.readUInt16BE(r + 10)
    const raw = name.subarray(storage + off, storage + off + len)
    const platform = name.readUInt16BE(r)
    const text = platform === 3 ? Buffer.from(raw).swap16().toString('utf16le') : raw.toString('latin1')
    out.push({ platform, language: name.readUInt16BE(r + 4), id: name.readUInt16BE(r + 6), text })
  }
  return out
}

test('only the vertical metrics change, scaled to the font units per em', () => {
  const spec = METRIC_FONTS.find((s) => s.family === 'AWD Song Metric')
  const out = deriveMetricFont(fakeFont(), spec)
  const { version, tables } = tableDirectory(out)
  assert.equal(version, 0x4f54544f)
  const os2 = tables.get('OS/2'), hhea = tables.get('hhea')
  assert.deepEqual([os2.readUInt16BE(74), os2.readUInt16BE(76)], [1718, 282]) // 0.859 / 0.141 em of 2000
  assert.deepEqual([hhea.readInt16BE(4), hhea.readInt16BE(6), hhea.readInt16BE(8)], [1718, -282, 282])
  assert.equal(tables.get('CFF ').toString(), 'glyph outlines stay byte-identical')
  assert.ok(!tables.has('DSIG'), 'a signature is invalid once a table changes')
})

test('renamed in every family field; copyright, trademark and licence records kept', () => {
  const out = deriveMetricFont(fakeFont(), METRIC_FONTS[0])
  const n = names(out)
  for (const id of [1, 4]) assert.deepEqual(n.filter((r) => r.id === id).map((r) => r.text), ['AWD Song Metric', 'AWD Song Metric'])
  assert.ok(n.filter((r) => r.id === 6).every((r) => r.text === 'AWDSongMetric-Regular'))
  assert.ok(!n.some((r) => [1, 3, 4, 6, 16, 17].includes(r.id) && /Noto|SimSun|SimHei|YaHei|Song ?ti|Microsoft|Apple/i.test(r.text.replace('AWD Song Metric', '').replace('AWDSongMetric', ''))))
  assert.equal(n.find((r) => r.id === 0).text, '(c) Adobe')
  assert.equal(n.find((r) => r.id === 7).text, 'Noto is a trademark of Google Inc.')
  assert.equal(n.find((r) => r.id === 13).text, 'OFL 1.1')
  assert.match(n.find((r) => r.id === 10 && r.platform === 3).text, /Modified version of Noto Serif SC 2\.002 .*only the vertical line metrics/)
  assert.ok(!n.some((r) => r.language === 0x804 && r.id === 1), 'localized family names of the source are not kept')
})

test('table checksums and head.checkSumAdjustment are valid; the output is deterministic', () => {
  const out = deriveMetricFont(fakeFont(), METRIC_FONTS[1])
  const n = out.readUInt16BE(4)
  for (let i = 0; i < n; i++) {
    const r = 12 + i * 16, tag = out.toString('latin1', r, r + 4)
    const offset = out.readUInt32BE(r + 8), length = out.readUInt32BE(r + 12)
    const t = Buffer.from(out.subarray(offset, offset + length))
    if (tag === 'head') t.writeUInt32BE(0, 8)
    assert.equal(out.readUInt32BE(r + 4), checksum(t), tag)
    assert.equal(offset % 4, 0, tag + ' is 4-byte aligned')
  }
  assert.equal(checksum(out), 0xb1b0afba)
  assert.ok(deriveMetricFont(fakeFont(), METRIC_FONTS[1]).equals(out))
})

test('the three metric faces: names and line heights as measured; output pins cover every collection', () => {
  assert.deepEqual(METRIC_FONTS.map((s) => [s.family, s.src]), [
    ['AWD Song Metric', 'cjk-serif.otf'],
    ['AWD Hei Metric', 'cjk.ttc'],
    ['AWD Sans Metric', 'cjk.ttc'],
  ])
  const em = (m) => (m.winAscent + m.winDescent) / 1000
  assert.deepEqual(METRIC_FONTS.map((s) => em(s.metrics)), [1, 1, 1.32])
  assert.deepEqual(METRIC_COLLECTIONS.map((c) => [c.src, c.dest, c.faces.map((f) => f.family)]), [
    ['cjk.ttc', 'cjk-sans-faces.ttc', ['AWD Hei Metric', 'AWD Sans Metric']],
    ['cjk-serif.otf', 'cjk-serif-faces.ttc', ['AWD Song Metric']],
  ])
  assert.deepEqual(Object.keys(METRIC_FONT_PINS).sort(), METRIC_COLLECTIONS.map((c) => c.dest).sort())
})

test('collection: face 0 is the source as is, the metric faces share every unchanged table, a few bytes more', () => {
  const src = fakeFont()
  const ttc = buildCollection(src, METRIC_FONTS.slice(1))
  assert.equal(ttc.toString('latin1', 0, 4), 'ttcf')
  const faces = collectionFaces(ttc)
  assert.equal(faces.length, 3)
  const orig = tableDirectory(src).tables
  for (const [tag, t] of orig) assert.ok(faces[0].tables.get(tag).equals(t), 'face 0 ' + tag)
  for (const f of [1, 2]) {
    const d = tableDirectory(deriveMetricFont(src, METRIC_FONTS[f])).tables
    assert.deepEqual([...faces[f].tables.keys()].sort(), [...d.keys()].sort())
    for (const [tag, t] of d) assert.ok(faces[f].tables.get(tag).equals(t), 'face ' + f + ' ' + tag)
  }
  // the outline table is stored once: its offset is the same in every face
  const off = (face) => { const at = ttc.readUInt32BE(12 + face * 4), n = ttc.readUInt16BE(at + 4)
    for (let i = 0; i < n; i++) { const r = at + 12 + i * 16; if (ttc.toString('latin1', r, r + 4) === 'CFF ') return ttc.readUInt32BE(r + 8) } }
  assert.equal(off(0), off(1)); assert.equal(off(1), off(2))
  assert.ok(ttc.length < src.length + 2 * 2048, 'grows by the small per-face tables (name, OS/2, hhea, head) only (' + (ttc.length - src.length) + ' bytes)')
  assert.ok(buildCollection(fakeFont(), METRIC_FONTS.slice(1)).equals(ttc), 'deterministic')
})

// The real derivation, when the pinned source fonts are baked locally (CI desktop builds, a local fetch).
const dist = path.join(__dirname, '../../frontend/dist/zetaoffice')
test('real fonts: the collections match the pins and add only a few KB', { skip: !fs.existsSync(path.join(dist, 'cjk.ttc')) && 'source fonts not baked' }, () => {
  for (const c of METRIC_COLLECTIONS) {
    const src = fs.readFileSync(path.join(dist, c.src))
    const out = buildCollection(src, c.faces)
    assert.equal(crypto.createHash('sha256').update(out).digest('hex'), METRIC_FONT_PINS[c.dest], c.dest)
    assert.ok(out.length - src.length < 16 * 1024, c.dest + ' +' + (out.length - src.length) + ' bytes')
  }
})

// dev-board#2231 (0.94.2): the editor requested cjk-*-faces.ttc, the installers did not carry them. The fetch step now
// fails when any font file the editor asks for (url or fallbackUrl) is missing from the bundle.
test('fetch step: every font file bundled-fonts.js requests must be in the bundle', () => {
  const { editorFontFiles, assertEditorFontsPresent } = require('../scripts/fetch-lowa-assets')
  const files = editorFontFiles()
  for (const f of ['cjk-sans-faces.ttc', 'cjk.ttc', 'cjk-serif-faces.ttc', 'cjk-serif.otf', 'cjk-kai.ttf']) assert.ok(files.includes(f), f)
  for (const f of Object.keys(METRIC_FONT_PINS)) assert.ok(files.includes(f), 'metric collection requested: ' + f)
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-editor-fonts-'))
  try {
    for (const f of files) fs.writeFileSync(path.join(dir, f), 'x')
    assertEditorFontsPresent(dir)
    fs.rmSync(path.join(dir, 'cjk-serif-faces.ttc'))
    fs.rmSync(path.join(dir, 'cjk-sans-faces.ttc'))
    assert.throws(() => assertEditorFontsPresent(dir), /lacks: cjk-sans-faces\.ttc, cjk-serif-faces\.ttc/)
    const src = path.join(dir, 'fonts.js')
    fs.writeFileSync(src, 'export const X = []\n')
    assert.throws(() => editorFontFiles(src), /no font urls found/, 'a format change must not pass as "nothing requested"')
  } finally { fs.rmSync(dir, { recursive: true, force: true }) }
})
