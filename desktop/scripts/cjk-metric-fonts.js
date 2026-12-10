// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Metric-adjusted copies of the bundled CJK fonts (dev-board#2231).
//
// Chinese documents are laid out with the line height of their font. The bundled open fonts are much taller
// (Noto Serif SC 1.437 em, Noto Sans SC 1.448 em) than the fonts they stand in for (SimSun/SimHei 1.0 em),
// so on the web edition and on Macs without those fonts a contract with Word's default Chinese document grid
// (15.6 pt) paginates twice as long: every line overflows the grid pitch and takes two rows.
//
// deriveMetricFont() writes a copy of an OFL font with ONLY the vertical line metrics changed (OS/2
// usWinAscent/usWinDescent, hhea ascender/descender/lineGap) and new family names (the OFL requires a
// modified version to be renamed; the sources declare no Reserved Font Name). Glyphs, the copyright notice
// (nameID 0), the trademark notice (7) and the licence (13/14) are kept; nameID 10 records the change.
// DSIG is dropped (any signature is invalid once a table changes). Pure node, deterministic: the output is
// pinned by sha256 in fetch-lowa-assets.js.
//
// The editor never loads a metric font on its own: buildCollection() ships it as an extra face of an OpenType
// collection whose first face is the unchanged source font. The faces differ only in head/hhea/OS/2/name, so
// every other table (the glyphs: ~99.9% of the bytes) is stored once and the editor's download and per-tab
// memory grow by a few KB, not by another copy of the font.

const SIMSUN = { winAscent: 859, winDescent: 141, ascender: 859, descender: -141, lineGap: 141 } // SimSun/SimHei: 220/36 of 256
const YAHEI = { winAscent: 1058, winDescent: 262, ascender: 1058, descender: -262, lineGap: 0 } // Microsoft YaHei: 2167/536 of 2048

// Values are per 1000 units per em; scaled to the source font's unitsPerEm.
const METRIC_FONTS = [
  { src: 'cjk-serif.otf', family: 'AWD Song Metric', category: 'song-metric', metrics: SIMSUN, from: 'Noto Serif SC 2.002' },
  { src: 'cjk.ttc', family: 'AWD Hei Metric', category: 'hei-metric', metrics: SIMSUN, from: 'Noto Sans SC 2.004' },
  { src: 'cjk.ttc', family: 'AWD Sans Metric', category: 'sans-metric', metrics: YAHEI, from: 'Noto Sans SC 2.004' },
]
// The collections the editor loads instead of cjk.ttc / cjk-serif.otf (those stay for the backend's PNG renderer).
const METRIC_COLLECTIONS = [
  { src: 'cjk.ttc', dest: 'cjk-sans-faces.ttc', faces: METRIC_FONTS.filter((f) => f.src === 'cjk.ttc') },
  { src: 'cjk-serif.otf', dest: 'cjk-serif-faces.ttc', faces: METRIC_FONTS.filter((f) => f.src === 'cjk-serif.otf') },
]

function tableDirectory(buf, at = 0) {
  const version = buf.readUInt32BE(at)
  if (version !== 0x00010000 && version !== 0x4f54544f) throw new Error('not a single sfnt font (version 0x' + version.toString(16) + ')')
  const tables = new Map()
  const n = buf.readUInt16BE(at + 4)
  for (let i = 0; i < n; i++) {
    const r = at + 12 + i * 16
    const tag = buf.toString('latin1', r, r + 4)
    const offset = buf.readUInt32BE(r + 8), length = buf.readUInt32BE(r + 12)
    tables.set(tag, Buffer.from(buf.subarray(offset, offset + length)))
  }
  return { version, tables }
}

function checksum(buf) {
  let sum = 0
  const padded = buf.length % 4 ? Buffer.concat([buf, Buffer.alloc(4 - (buf.length % 4))]) : buf
  for (let i = 0; i < padded.length; i += 4) sum = (sum + padded.readUInt32BE(i)) >>> 0
  return sum
}

function utf16be(s) {
  const b = Buffer.from(s, 'utf16le')
  for (let i = 0; i < b.length; i += 2) { const t = b[i]; b[i] = b[i + 1]; b[i + 1] = t }
  return b
}

const REPLACED_NAME_IDS = new Set([1, 2, 3, 4, 6, 10, 16, 17, 21, 22, 25])

function rebuildName(name, names) {
  const count = name.readUInt16BE(2), storage = name.readUInt16BE(4)
  const records = []
  for (let i = 0; i < count; i++) {
    const r = 6 + i * 12
    const rec = { platform: name.readUInt16BE(r), encoding: name.readUInt16BE(r + 2), language: name.readUInt16BE(r + 4), id: name.readUInt16BE(r + 6) }
    const len = name.readUInt16BE(r + 8), off = name.readUInt16BE(r + 10)
    if (REPLACED_NAME_IDS.has(rec.id)) continue
    records.push({ ...rec, bytes: Buffer.from(name.subarray(storage + off, storage + off + len)) })
  }
  for (const [id, text] of Object.entries(names)) {
    records.push({ platform: 3, encoding: 1, language: 0x409, id: Number(id), bytes: utf16be(text) })
    if (/^[\x20-\x7e]*$/.test(text)) records.push({ platform: 1, encoding: 0, language: 0, id: Number(id), bytes: Buffer.from(text, 'latin1') })
  }
  records.sort((a, b) => a.platform - b.platform || a.encoding - b.encoding || a.language - b.language || a.id - b.id)
  const header = Buffer.alloc(6 + records.length * 12)
  header.writeUInt16BE(0, 0); header.writeUInt16BE(records.length, 2); header.writeUInt16BE(header.length, 4)
  const strings = []
  let off = 0
  records.forEach((rec, i) => {
    const r = 6 + i * 12
    header.writeUInt16BE(rec.platform, r); header.writeUInt16BE(rec.encoding, r + 2); header.writeUInt16BE(rec.language, r + 4)
    header.writeUInt16BE(rec.id, r + 6); header.writeUInt16BE(rec.bytes.length, r + 8); header.writeUInt16BE(off, r + 10)
    strings.push(rec.bytes); off += rec.bytes.length
  })
  return Buffer.concat([header, ...strings])
}

function serialize(version, tables) {
  const tags = [...tables.keys()].sort()
  const n = tags.length
  let pow = 1, log = 0
  while (pow * 2 <= n) { pow *= 2; log++ }
  const header = Buffer.alloc(12 + n * 16)
  header.writeUInt32BE(version, 0); header.writeUInt16BE(n, 4)
  header.writeUInt16BE(pow * 16, 6); header.writeUInt16BE(log, 8); header.writeUInt16BE(n * 16 - pow * 16, 10)
  const head = tables.get('head')
  head.writeUInt32BE(0, 8) // checkSumAdjustment is computed over the whole file with this field zeroed
  const bodies = []
  let offset = header.length
  tags.forEach((tag, i) => {
    const t = tables.get(tag), r = 12 + i * 16
    header.write(tag, r, 4, 'latin1'); header.writeUInt32BE(checksum(t), r + 4)
    header.writeUInt32BE(offset, r + 8); header.writeUInt32BE(t.length, r + 12)
    const padded = t.length % 4 ? Buffer.concat([t, Buffer.alloc(4 - (t.length % 4))]) : t
    bodies.push(padded); offset += padded.length
  })
  const out = Buffer.concat([header, ...bodies])
  const headOffset = header.readUInt32BE(12 + tags.indexOf('head') * 16 + 8)
  out.writeUInt32BE((0xb1b0afba - checksum(out)) >>> 0, headOffset + 8)
  return out
}

function deriveMetricFont(src, spec) {
  const { version, tables } = tableDirectory(src)
  for (const t of ['head', 'hhea', 'OS/2', 'name']) if (!tables.has(t)) throw new Error('font has no ' + t + ' table')
  const upm = tables.get('head').readUInt16BE(18)
  const s = (v) => Math.round(v * upm / 1000)
  const os2 = tables.get('OS/2'), hhea = tables.get('hhea')
  os2.writeUInt16BE(s(spec.metrics.winAscent), 74); os2.writeUInt16BE(s(spec.metrics.winDescent), 76)
  hhea.writeInt16BE(s(spec.metrics.ascender), 4); hhea.writeInt16BE(s(spec.metrics.descender), 6); hhea.writeInt16BE(s(spec.metrics.lineGap), 8)
  tables.delete('DSIG')
  const ps = spec.family.replace(/\s+/g, '') + '-Regular'
  tables.set('name', rebuildName(tables.get('name'), {
    1: spec.family, 2: 'Regular', 3: '1.000;AWD;' + ps, 4: spec.family, 6: ps,
    10: 'Modified version of ' + spec.from + ' (SIL Open Font License 1.1) by AI WorkDeck, dev-board#2231: only the vertical line metrics ' +
        '(OS/2 winAscent/winDescent, hhea ascender/descender/lineGap) were changed. Glyphs are unchanged.',
  }))
  return serialize(version, tables)
}

// An OpenType collection (TTC header 1.0): face 0 = the source font as is, then one derived face per spec.
// Byte-identical tables are written once and shared by every face that has them.
function buildCollection(src, specs) {
  const faces = [tableDirectory(src)].concat(specs.map((spec) => tableDirectory(deriveMetricFont(src, spec))))
  const unique = [] // { bytes, offset }
  const shared = (bytes) => {
    for (const u of unique) if (u.bytes.length === bytes.length && u.bytes.equals(bytes)) return u
    const u = { bytes, offset: 0 }
    unique.push(u)
    return u
  }
  const dirs = faces.map(({ version, tables }) => ({ version, tags: [...tables.keys()].sort(), entries: [...tables.keys()].sort().map((tag) => [tag, shared(tables.get(tag))]) }))
  const headerLen = 12 + faces.length * 4
  let offset = headerLen
  const dirOffsets = dirs.map((d) => { const o = offset; offset += 12 + d.tags.length * 16; return o })
  for (const u of unique) { u.offset = offset; offset += u.bytes.length + ((4 - (u.bytes.length % 4)) % 4) }
  const out = Buffer.alloc(offset)
  out.write('ttcf', 0, 4, 'latin1'); out.writeUInt32BE(0x00010000, 4); out.writeUInt32BE(faces.length, 8)
  dirs.forEach((d, f) => {
    const base = dirOffsets[f], n = d.tags.length
    out.writeUInt32BE(base, 12 + f * 4)
    let pow = 1, log = 0
    while (pow * 2 <= n) { pow *= 2; log++ }
    out.writeUInt32BE(d.version, base); out.writeUInt16BE(n, base + 4)
    out.writeUInt16BE(pow * 16, base + 6); out.writeUInt16BE(log, base + 8); out.writeUInt16BE(n * 16 - pow * 16, base + 10)
    d.entries.forEach(([tag, u], i) => {
      const r = base + 12 + i * 16
      out.write(tag, r, 4, 'latin1'); out.writeUInt32BE(checksum(u.bytes), r + 4)
      out.writeUInt32BE(u.offset, r + 8); out.writeUInt32BE(u.bytes.length, r + 12)
    })
  })
  for (const u of unique) u.bytes.copy(out, u.offset)
  return out
}

// The faces of a collection (or the one face of a single font), each as { version, tables }.
function collectionFaces(buf) {
  if (buf.toString('latin1', 0, 4) !== 'ttcf') return [tableDirectory(buf)]
  const n = buf.readUInt32BE(8), faces = []
  for (let f = 0; f < n; f++) faces.push(tableDirectory(buf, buf.readUInt32BE(12 + f * 4)))
  return faces
}

module.exports = { deriveMetricFont, buildCollection, collectionFaces, METRIC_FONTS, METRIC_COLLECTIONS, checksum, tableDirectory }
