// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Tables that say nothing about their cell margins (dev-board#3197). Word then leaves none at the left and right; Writer
// takes its own 108 twips, moves the table by as much, and writes both on every save:
//   <w:tblInd w:w="113"/> <w:tblCellMar> 0, 108, 0, 108 </w:tblCellMar>
// so words wrap that did not, and the pages after them shift. A save takes that out again where it is certain which of
// the opened tables it is, and the margins are still the ones Writer came up with. Tables of the document itself only.
const DOCUMENT = 'word/document.xml', STYLES = 'word/styles.xml'
export const CELL_PARTS = new Set([DOCUMENT, STYLES, 'word/settings.xml'])
const PLACE = 'cells\0', OURS = 108
export const isCellName = name => name.startsWith(PLACE)
const SIDES = { top: 'top', left: 'start', start: 'start', bottom: 'bottom', right: 'end', end: 'end' }
// The old look of a drawing, which repeats its words, and the properties before a tracked change.
const SKIPPED = new Set(['Fallback', 'tblPrChange', 'tblPrExChange', 'tcPrChange'])

const hash = text => {
  let h = 0x811c9dc5
  for (let i = 0; i < text.length; i++) h = Math.imul(h ^ text.charCodeAt(i), 0x01000193)
  return (h >>> 0).toString(36)
}

/** Reads the tables, the table styles and the compatibility mode as the tags of CELL_PARTS come by. */
export function cellWatch() {
  const tables = [], styles = {}, open = []
  let mode = 0, style = null, sides = null, reading = false, skipped = 0
  const value = (tag, name) => Object.values(tag.attributes).find(a => a.local === name)?.value
  return {
    tables, styles,
    mode: () => mode,
    onTag(tag) {
      const name = tag.local, table = open.at(-1)
      if (SKIPPED.has(name)) skipped++
      if (skipped) return
      if (name === 'tbl') { const one = { rows: 0, cells: 0, words: [], text: '' }; open.push(one); tables.push(one) }
      else if (name === 'compatSetting') { if (value(tag, 'name') === 'compatibilityMode') mode = Number(value(tag, 'val')) || 0 }
      else if (name === 'style') style = value(tag, 'type') === 'table' ? styles[value(tag, 'styleId')] = { standard: /^(?:1|true|on)$/.test(value(tag, 'default') || '') } : null
      else if (style && name === 'basedOn') style.from = value(tag, 'val')
      else if (style && (name === 'tblCellMar' || name === 'tcMar')) style.own = true
      else if (!table) return
      else if (name === 'tr') table.rows++
      else if (name === 'tc') { table.cells++; table.text = '' }
      else if (name === 't' || name === 'delText') reading = true
      else if (name === 'tblStyle') table.style = value(tag, 'val')
      else if (name === 'tblInd' && !table.rows) table.indent = { w: value(tag, 'w'), type: value(tag, 'type'), at: tag.at, to: tag.to }
      else if (name === 'tcMar' || name === 'tblCellMar' && (table.margins || table.rows)) table.own = true // of a cell or a row
      else if (name === 'tblCellMar') table.margins = sides = { at: tag.at }
      else if (sides && SIDES[name]) sides[SIDES[name]] = value(tag, 'type') === 'dxa' ? Number(value(tag, 'w')) : NaN
    },
    onText(text) { if (reading && !skipped) open.at(-1).text += text },
    onClose(tag) {
      const name = tag.local
      if (SKIPPED.has(name)) skipped--
      else if (skipped) return
      else if (name === 't' || name === 'delText') reading = false
      else if (name === 'style') style = null
      else if (name === 'tblCellMar') { if (sides) sides.to = tag.to; sides = null }
      else if (name === 'tbl') open.pop()
      else if (name === 'tc' && open.length) {
        const table = open.at(-1), words = table.text.replace(/[\s\u200b\u2062-\u2064]+/g, '')
        if (words) table.words.push(hash(words))
        table.text = ''
      }
    },
  }
}
const ENTITIES = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" }
const plain = text => text.replace(/&(?:#x([\da-f]+)|#(\d+)|(amp|lt|gt|quot|apos));/gi, (_, hex, number, name) => name ? ENTITIES[name] : String.fromCodePoint(hex ? parseInt(hex, 16) : number))
/** The same for a part of a saved file: Writer's own tags, with the place of each. */
export function readSaved(xml) {
  const watch = cellWatch()
  let last = 0
  for (const m of xml.matchAll(/<(\/?)[A-Za-z]\w*:(\w+)((?:\s[^<>]*?)?)(\/?)>/g)) {
    if (m.index > last) watch.onText(plain(xml.slice(last, m.index)))
    last = m.index + m[0].length
    const tag = { local: m[2], at: m.index, to: last, attributes: {} }
    if (!m[1]) {
      for (const [, name, value] of m[3].matchAll(/([^\s=:]+)="([^"]*)"/g)) tag.attributes[name] = { local: name, value }
      watch.onTag(tag)
    }
    if (m[1] || m[4]) watch.onClose(tag)
  }
  return watch
}

// Whether a table gets margins from its style, one that style is based on, or the one of all tables.
export function styled(name, styles) {
  if (Object.values(styles).some(one => one.standard && one.own)) return true
  for (const seen = new Set(); styles[name] && !seen.has(name); name = styles[name].from) {
    if (styles[name].own) return true
    seen.add(name)
  }
  return false
}

/** What a save has to know of the opened file, as one name for the set of such things; none if every table has its margins. */
export function cellNames({ tables, styles, mode }) {
  const all = tables.map(({ rows, cells, words, style, indent, margins, own }) =>
    ({ rows, cells, words, bare: !margins && !own && !styled(style, styles), ...(indent && { indent: [indent.w, indent.type] }) }))
  return all.some(one => one.bare) ? [PLACE + JSON.stringify({ mode: mode(), tables: all })] : []
}

// Tables of the same words, rows and cells are of one kind.
function kinds(tables) {
  const all = new Map()
  tables.forEach(({ rows, cells, words }, i) => {
    const key = [rows, cells, ...words].join(' ')
    if (!all.has(key)) all.set(key, { words, at: [], like: new Set(), same: new Set() })
    all.get(key).at.push(i)
  })
  return all
}
const counted = words => words.reduce((all, word) => all.set(word, (all.get(word) || 0) + 1), new Map())
const MOST = 200000
// [old, one, cells with the same words] for all that have some; null if there are too many to go through.
function overlaps(was, now) {
  const holders = new Map(), found = []
  let steps = 0
  for (const old of was) for (const [word, times] of counted(old.words)) {
    if (!holders.has(word)) holders.set(word, [])
    holders.get(word).push([old, times])
  }
  for (const one of now) {
    const kept = new Map()
    for (const [word, times] of counted(one.words)) {
      const list = holders.get(word) || []
      if ((steps += list.length) > MOST) return null
      for (const [old, had] of list) kept.set(old, (kept.get(old) || 0) + Math.min(times, had))
    }
    for (const [old, cells] of kept) found.push([old, one, cells])
  }
  return found
}
// [opened, saved] for each saved table that is certain. First those that are just as they were, as many as before. An
// edited one has to keep half of its cells with words, and these have to be half of what it has now; one or two such
// cells are too few to tell. Tables that share words with the same ones count together, and only if there are as many
// of them as before, in an order that fits: with one added, copied or removed among them nobody can tell.
function pairs(was, now) {
  const before = kinds(was), after = kinds(now), found = [], exact = new Map(), bare = kind => kind.at.every(i => was[i].bare)
  for (const [key, one] of after) {
    const old = before.get(key)
    if (old?.at.length !== one.at.length) continue
    before.delete(key)
    after.delete(key)
    if (bare(old)) exact.set(one, old)
  }
  // One with margins that is gone or edited may by now look like one that had none.
  const doubts = overlaps([...before.values()].filter(old => !bare(old)), exact.keys())
  if (!doubts) return found
  for (const [old, one, cells] of doubts) if (cells * 2 >= Math.min(old.words.length, one.words.length)) exact.delete(one)
  for (const [one, old] of exact) one.at.forEach((i, n) => found.push([was[old.at[n]], now[i]]))

  for (const [old, one, cells] of overlaps(before.values(), after.values()) || []) {
    const least = Math.min(old.words.length, one.words.length), most = Math.max(old.words.length, one.words.length)
    if (cells * 2 >= least) { old.like.add(one); one.like.add(old) }
    if (cells * 2 >= most && least > 2) one.same.add(old)
  }
  const done = new Set()
  for (const first of after.values()) {
    if (done.has(first)) continue
    const mine = new Set([first]), theirs = new Set()
    for (const one of mine) for (const old of one.like) {
      if (theirs.has(old)) continue
      theirs.add(old)
      for (const other of old.like) mine.add(other)
    }
    for (const one of mine) done.add(one)
    const places = set => [...set].flatMap(kind => kind.at.map(i => [i, kind])).sort((a, b) => a[0] - b[0])
    const saved = places(mine), opened = places(theirs)
    if (saved.length !== opened.length || !saved.every(([, kind], n) => kind.same.has(opened[n][1])) || ![...theirs].every(bare)) continue
    saved.forEach(([i], n) => found.push([was[opened[n][0]], now[i]]))
  }
  return found
}

// The indent of a table without Writer's margin. Before Word 2013 the edge of a table lies its left margin outside the
// indent, so Writer adds the margin and half a border to it on saving; on opening it takes the margin off only if the
// file given to it says the mode (docxTableIndent.js). Writer reads an indent that does not say it is in twips (nil, auto,
// pct or no type at all) as none. null: the indent stays.
function indentOf({ indent }, now, mode) {
  const [w, type] = indent || [], old = type === 'dxa' ? Number(w ?? 0) : 0, by = Number(now.w) - old
  if (Math.abs(by) <= 6 || mode < 11 && by >= OURS - 6 && by <= OURS + 12) {
    return indent ? `<w:tblInd${w == null ? '' : ` w:w="${w}"`}${type ? ` w:type="${type}"` : ''}/>` : ''
  }
  return mode < 11 ? `<w:tblInd w:w="${now.w - OURS}" w:type="dxa"/>` : null // moved since
}

/** What takes Writer's margins out of the text of a part again, or null if the opened file has no such table; `zip` is only read. */
export async function cellRestorer(zip, opened) {
  const places = [...opened || []].filter(isCellName)
  if (places.length !== 1) return null
  const was = JSON.parse(places[0].slice(PLACE.length)), { styles } = readSaved(await zip.file(STYLES)?.async('string') || '')
  return (part, xml) => {
    if (part !== DOCUMENT || !xml.includes('<w:tblCellMar>')) return xml
    const edits = []
    for (const [before, { margins, indent, own, style }] of pairs(was.tables, readSaved(xml).tables)) {
      if (!margins?.to || own || styled(style, styles)) continue
      if (margins.top !== 0 || margins.bottom !== 0 || margins.start !== OURS || margins.end !== OURS) continue
      edits.push([margins.at, margins.to, ''])
      const place = indent?.type === 'dxa' ? indentOf(before, indent, was.mode) : null
      if (place !== null) edits.push([indent.at, indent.to, place])
    }
    let out = '', at = 0
    for (const [from, to, text] of edits.sort((a, b) => a[0] - b[0])) { out += xml.slice(at, from) + text; at = to }
    return out + xml.slice(at)
  }
}
