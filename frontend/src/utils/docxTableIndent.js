// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// A table nobody touched keeps its left indent (dev-board#3197). In an older Word's mode (11-14), and in a file without a
// mode, the text of a table starts at the indent, so its edge lies the left cell margin before it. Writer saves every
// such file that way. It reads it that way only where the mode is in the file: opened without one, the table stands a
// margin and half a border too far right, and goes there again with each save. So
//   - the mode is left in unless words would be lost by it (endsInBlank), and then
//   - the indent given to Writer is less by what it adds (outdent), also right for a table that is edited or copied;
//   - what a save of the untouched file still has otherwise is put back where the table is where it was (indentsOf,
//     learnIndents, keepIndents). One moved since has the indent it was given.
import { readSaved, styled } from './docxCellMargins.js'

const DOCUMENT = 'word/document.xml', OURS = 108
const attr = (tag, name) => tag?.match(new RegExp('\\sw:' + name + '="([^"]*)"'))?.[1]
const inside = (xml, name) => xml?.match(new RegExp(`<w:${name}(?: [^>]*)?>([^]*?)</w:${name}>`))?.[1] || ''
const first = (list, take) => { for (const one of list) { const found = take(one); if (found) return found } }
const left = name => xml => inside(xml, name).match(/<w:(?:left|start)\s[^>]*>/)?.[0]
const indentIn = xml => xml.match(/<w:tblInd(?:\s[^>]*)?\/>/)?.[0]
// Writer reads one that is not in twips (nil, auto, pct or no type at all) as none.
const twips = tag => attr(tag, 'type') === 'dxa' ? Math.round(Number(attr(tag, 'w')) || 0) : 0

/** Whether a paragraph in a table may end in spaces or tabs: Writer drops those in an older Word's mode. */
export function endsInBlank(xml) {
  const open = []
  let tables = 0
  for (const [tag, run, text] of xml.matchAll(/<\/?w:tbl>|<w:p(?= [^>]*[^/]>|>)|<\/w:p>|<w:p?tab(?: [^>]*)?\/>|<w:(t|delText)(?: [^>]*)?>([^<]*)<\/w:\1>/g)) {
    if (tag === '<w:tbl>') tables++
    else if (tag === '</w:tbl>') tables--
    else if (tag === '<w:p') open.push('')
    else if (tag === '</w:p>') { if (/\s$/.test(open.pop().replace(/&#(x[\da-f]+|\d+);$/i, (_, code) => String.fromCharCode('0' + code))) && tables) return true }
    else if (open.length && !(run && !text) && !/<w:tab [^>]*w:val=/.test(tag)) open[open.length - 1] = run ? text : '\t'
  }
  return false
}

// The table styles as id -> { from, standard, text }, without what they say about single rows and columns.
function stylesOf(xml) {
  const all = new Map()
  for (const [, tag, text] of (xml || '').matchAll(/<w:style(\s[^>]*[^/])>([^]*?)<\/w:style>/g)) {
    if (attr(tag, 'type') !== 'table') continue
    all.set(attr(tag, 'styleId'), { standard: /^(?:1|true|on)$/.test(attr(tag, 'default') || ''), from: attr(text.match(/<w:basedOn\s[^>]*>/)?.[0], 'val'),
      text: text.replace(/<w:tblStylePr[ >][^]*?<\/w:tblStylePr>/g, '') })
  }
  return all
}
function chain(id, styles) {
  const found = new Set()
  for (let style = styles.get(id); style && !found.has(style); style = styles.get(style.from)) found.add(style)
  for (const style of styles.values()) if (style.standard) found.add(style)
  return [...found].map(style => style.text)
}

// Every table of a part, those in others too, in order, each with its own words. The old look of a drawing repeats its
// tables: not counted. Nor are cells merged into the one before (hMerge), which Writer saves as one.
function tablesIn(xml, styles) {
  const all = [], open = []
  let skipped = 0
  for (const m of xml.matchAll(/<(\/?)(?:w:(tbl|tc|txbxContent)|(mc:Fallback))(?: [^>]*[^/])?>|<w:t(?: [^>]*)?>([^<]*)<\/w:t>|(<w:hMerge(?: [^>]*)?\/>)/g)) {
    const [, end, name, old, text, merged] = m
    if (old) skipped += end ? -1 : 1
    if (old || skipped) continue
    if (text !== undefined) { if (open.at(-1)) open.at(-1).words += text }
    else if (merged) { if (open.at(-1) && attr(merged, 'val') !== 'restart') open.at(-1).cells-- }
    else if (name === 'tc') { if (!end && open.at(-1)) open.at(-1).cells++ }
    else if (end) open.pop()
    else if (name === 'txbxContent') open.push(null)
    else {
      const at = m.index + m[0].length, row = xml.indexOf('<w:tr', at), head = xml.slice(at, row < 0 ? at : row), tag = head.match(/<w:tblPr(?: [^>]*)?>/)
      const props = tag && !tag[0].endsWith('/>') ? inside(head, 'tblPr').split(/<w:tblPrChange[ >]/)[0] : '', own = indentIn(props)
      const start = tag ? at + tag.index : at, from = own ? xml.indexOf(own, start) : start, style = attr(props.match(/<w:tblStyle\s[^>]*>/)?.[0], 'val')
      // Where the indent goes: in place of its own, or first in the properties.
      const place = own ? [from, from + own.length, x => x] : !tag ? [at, at, x => `<w:tblPr>${x}</w:tblPr>`]
        : tag[0].endsWith('/>') ? [start, start + tag[0].length, x => `<w:tblPr>${x}</w:tblPr>`] : [start + tag[0].length, start + tag[0].length, x => x]
      const inherited = own ? 0 : twips(first(chain(style, styles), text => indentIn(text)))
      const table = { at: row, props, place, style, nested: !!open.at(-1), own, words: '', cells: 0, value: own ? twips(own) : inherited,
        tag: own || (inherited ? `<w:tblInd w:w="${inherited}" w:type="dxa"/>` : ''), side: attr(props.match(/<w:jc\s[^>]*>/)?.[0], 'val') }
      open.push(table)
      all.push(table)
    }
  }
  return all
}
function edited(xml, edits) {
  let out = '', at = 0
  for (const [from, to, text] of edits) { out += xml.slice(at, from) + text; at = to }
  return out + xml.slice(at)
}

/** A part as Writer has to get it when the mode is taken out: each table where the mode would have put it. */
export function outdent(xml, stylesXml) {
  if (!xml.includes('<w:tbl>')) return xml
  const styles = stylesOf(stylesXml), edits = [], own = readSaved(xml).tables, named = readSaved(stylesXml || '').styles
  tablesIn(xml, styles).forEach((table, i) => {
    const { at, props, nested, style, value, side, place } = table
    // Without any margin Word has none and Writer its own: docxCellMargins.js puts both it and the indent right.
    if (nested || at < 0 || /^(?:center|right|end)$/.test(side) || !own[i] || !own[i].margins && !own[i].own && !styled(style, named)) return
    const row = xml.slice(at, xml.indexOf('<w:p', xml.indexOf('<w:tc', at))), cell = inside(row, 'tcPr'), except = inside(row, 'tblPrEx'), rest = [except, props, ...chain(style, styles)]
    const margin = left('tcMar')(cell) || first(rest, left('tblCellMar')), border = left('tcBorders')(cell) || first(rest, left('tblBorders'))
    const half = !border || /^(?:nil|none)$/.test(attr(border, 'val')) ? 0 : (Number(attr(border, 'sz')) || 0) * 1.25
    edits.push([place[0], place[1], place[2](`<w:tblInd w:w="${Math.round(value - Math.max(margin ? twips(margin) : OURS, half) - half)}" w:type="dxa"/>`)])
  })
  return edited(xml, edits)
}

// The tables of all parts: those of the document itself, and the rest.
function groups(parts, styles) {
  const all = [[], []]
  for (const [name, xml] of parts) {
    if (xml.includes('<w:tbl>')) for (const table of tablesIn(xml, styles)) all[name === DOCUMENT ? 0 : 1].push(Object.assign(table, { part: name }))
  }
  return all
}
const keyOf = ({ words, cells }) => cells + ' ' + words.replace(/[\s\u200b\u2062-\u2064]+/g, '')
// Writer saves the headers and footers in an order and under names of its own: no order between tables of several parts.
const apart = all => all.some(one => one.part !== all[0].part)
const says = (was, { value, side }) => was.saved?.some(([w, to]) => w === value && to === side)
// [opened, saved] in order, as many on both sides and each side in one part; else only where the file says the same of
// all of them, so that it does not matter which is which: with one that was saved like this.
function match(old, those) {
  if (old.length === those.length && !apart(old) && !apart(those)) return those.map((one, i) => [old[i], one])
  return old.every(one => one.tag === old[0].tag) ? those.map(one => [old.find(was => says(was, one)) || old[0], one]) : []
}
// First the tables with the same cells and words; of the others, edited since, only if there are as many as before, each
// with as many cells.
function pairs(was, now) {
  const kinds = new Map(), found = [], rest = [[], []]
  for (const [side, tables] of [was, now].entries()) for (const table of tables) {
    const key = table.key ?? keyOf(table)
    if (!kinds.has(key)) kinds.set(key, [[], []])
    kinds.get(key)[side].push(table)
  }
  const sure = new Set()
  for (const [old, those] of kinds.values()) {
    const list = old.length && those.length ? match(old, those) : []
    if (!list.length) continue
    found.push(...list)
    for (const one of [...old, ...those]) sure.add(one)
  }
  for (const [side, tables] of [was, now].entries()) rest[side] = tables.filter(one => !sure.has(one))
  if (rest[0].length === rest[1].length && rest[0].length && rest[0].every((one, i) => one.cells === rest[1][i].cells)) found.push(...match(...rest))
  return found
}

/** What the tables of the opened file say; `parts`: name -> text. null without any. */
export function indentsOf(parts, stylesXml) {
  const found = groups(parts, stylesOf(stylesXml)).map(tables => tables.map(one => ({ key: keyOf(one), part: one.part, cells: one.cells, tag: one.tag, value: one.value })))
  return found.some(tables => tables.length) ? found : null
}
/** Keeps with them what a save of the untouched file says. */
export function learnIndents(indents, parts) {
  groups(parts, new Map()).forEach((now, i) => {
    for (const [was, one] of pairs(indents[i], now)) if (one.own && one.value !== was.value && !says(was, one)) (was.saved ??= []).push([one.value, one.side])
  })
  indents.learned = indents.some(tables => tables.some(one => one.saved))
}
/** The parts of a save that get an indent back, as name -> text. */
export function keepIndents(indents, parts) {
  const edits = new Map()
  groups(parts, new Map()).forEach((now, i) => {
    for (const [was, one] of pairs(indents[i], now)) {
      if (!one.own || !says(was, one)) continue
      if (!edits.has(one.part)) edits.set(one.part, [])
      edits.get(one.part).push([one.place[0], one.place[1], was.tag])
    }
  })
  return new Map([...edits].map(([name, list]) => [name, edited(parts.get(name), list.sort((a, b) => a[0] - b[0]))]))
}
