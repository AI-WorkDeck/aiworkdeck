// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Tables of contents, tables of figures and indexes (dev-board#3118). Writer keeps their words, but writes the fields
// around them anew on every save, touched or not:
//   the code     TOC \o "2-3" \n "2-2"        ->  TOC \o "1-3": Word's next update lists other headings
//   an entry     title, tab, [PAGEREF: 4]     ->  title, [PAGEREF: tab, 4], or [PAGEREF: title, tab, 4], or no PAGEREF
//                [SEQ chapter: 1]-[PAGEREF: 4] ->  [PAGEREF: 1-4]
// "Update page numbers only" in Word then replaces the tab or the title by a number. So a save puts the fields of an
// entry back around the same words, and the code of a list that still has most of its entries. An entry with other
// words or another target is the user's or comes from an update: it stays as Writer has it.
import { rewriteEntry } from './docxAppProps.js'

const DOCUMENT = 'word/document.xml', PLACE = 'contents\0'
const LIST = /^\s*(?:TOC|TOA|INDEX)(?![^\s\\])/i
const NUMBER = /^\s*(?:PAGEREF|SEQ)\s/i, LINK = /^\s*HYPERLINK\s/i
export const isContents = code => LIST.test(code)

const plain = text => text.replaceAll('&quot;', '"').replaceAll('&lt;', '<').replaceAll('&gt;', '>').replaceAll('&apos;', "'").replaceAll('&amp;', '&')
const escaped = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
const units = text => text.match(/&[^;]*;|[\s\S]/g) || [] // what counts as one character of a w:t
const SHOWN = { tab: '\t', br: '\n', cr: '\n', noBreakHyphen: '\u2011', softHyphen: '\u00ad' }
const targetOf = code => code.match(/^\s*PAGEREF\s+"?([^\s"\\]+)/i)?.[1] || code.match(/^\s*HYPERLINK\s[\s\S]*?\\l\s+"?([^\s"\\]+)/i)?.[1]

// The lists of a document: { code, at, to, entries }, the code standing from `at` to `to`; it is null when there is more
// than text in it. An entry is a paragraph: { text, target, fields: [{ from, to, code }], whole, start, end }; `whole` if nothing in it is in doubt.
function listsOf(xml) {
  const lists = [], open = []
  let list = null, entry = null
  const codes = [...xml.matchAll(/(?:>|instr=")\s*(?:TOC|TOA|INDEX)[\s\\<"]/gi)]
  if (!codes.length) return lists
  const first = codes[0].index, last = codes.at(-1).index
  const begin = Math.max(xml.lastIndexOf('<w:p ', first), xml.lastIndexOf('<w:p>', first), 0)
  const startEntry = at => { entry = { text: '', target: undefined, fields: [], whole: true, start: at, end: -1 }; list?.entries.push(entry) }
  // The paragraph a list starts or ends in may show nothing of the list: it is no entry then.
  const leave = () => { if (entry && !entry.fields.length && entry.text.length === (entry.before || 0)) entry.outside = true }
  const tokens = /<w:p(?=[ >])(?:[^>]*[^/>])?>|<\/w:p>|<w:fldChar\b[^>]*?w:fldCharType="(begin|separate|end)"[^>]*>|<w:(?:instrText|delInstrText)\b[^>]*?(?:\/>|>([^<]*))|<w:t(?: [^>]*)?>([^<]*)|<w:(tab|br|cr|noBreakHyphen|softHyphen)(?: w:(?:type|clear)="[^"]*")*\/>|<w:fldSimple\b[^>]*?\sw:instr="([^"]*)"[^>]*?(\/?)>|<\/w:fldSimple>|<w:hyperlink\b[^>]*>|<w:(?:ins|del|moveFrom|moveTo|txbxContent|sym|delText)[ >]/g
  tokens.lastIndex = begin
  for (let m; (m = tokens.exec(xml));) {
    const [token, kind, code, words, special, instruction, empty] = m, field = open.at(-1)
    if (kind === 'begin' || instruction !== undefined) {
      if (field?.reading) field.inner = true
      if (empty) continue
      open.push({ code: instruction || '', reading: instruction === undefined, inner: false, at: [], entry, from: entry?.text.length ?? 0 })
      if (instruction !== undefined && !list && isContents(instruction)) { open.at(-1).list = list = { code: instruction, at: -1, to: -1, entries: [entry] }; lists.push(list); if (entry) entry.before = entry.text.length }
    } else if (code !== undefined) {
      if (!field?.reading) continue
      field.code += code
      field.at.push(m.index + token.length - code.length, m.index + token.length)
    } else if (kind === 'separate') {
      if (!field) continue
      field.reading = false
      field.from = entry?.text.length ?? 0
      if (!list && isContents(field.code)) {
        const [at, to] = [field.at[0], field.at.at(-1)], between = xml.slice(at, to).replace(/<w:rPr>(?:(?!<\/?w:rPr>)[\s\S])*<\/w:rPr>|<\/?w:(?:r|instrText)(?: [^>]*)?>/g, '')
        // Only whole runs may go when the code is put back: a revision or a paragraph that starts or ends in between would lose one of its tags.
        const apart = field.inner || between.replaceAll('<w:tab/>', '') !== field.code
        field.list = list = { code: between === field.code ? field.code : null, at: apart ? -1 : at, to, entries: entry ? [entry] : [] }
        lists.push(list)
        if (entry) entry.before = entry.text.length
      }
    } else if (kind === 'end' || token === '</w:fldSimple>') {
      const done = open.pop()
      if (!done) continue
      if (done.list) { leave(); list = null; continue }
      if (!list || !entry) continue
      if (LINK.test(done.code)) { entry.target ??= targetOf(plain(done.code)); continue }
      if (done.entry !== entry || done.inner || !NUMBER.test(done.code) || open.some(outer => !outer.list && !LINK.test(outer.code))) entry.whole = false
      else {
        entry.fields.push({ from: done.from, to: entry.text.length, code: done.code })
        entry.target ??= targetOf(plain(done.code))
      }
    } else if (token === '</w:p>') { if (entry) entry.end = m.index; if (list) leave(); entry = null; if (!list && m.index > last) break }
    else if (token.startsWith('<w:p')) startEntry(m.index)
    else if (!entry) continue
    else if (words !== undefined) { if (!field?.reading) entry.text += plain(words) }
    else if (special) { if (!field?.reading) entry.text += SHOWN[special] }
    else if (token.startsWith('<w:hyperlink')) entry.target ??= token.match(/\sw:anchor="([^"]*)"/)?.[1]
    else entry.whole = false
  }
  for (const one of lists) one.entries = one.entries.filter(e => e && !e.outside && (e.text || e.fields.length))
  return lists
}

// Word shows nothing but the number in a page field. A tab in it is from Writer, as is the title before the tab: older
// versions saved that, and Word's next "page numbers only" would replace both by the number.
const mended = (text, field) => {
  const tab = /^\s*PAGEREF\s/i.test(field.code) ? text.lastIndexOf('\t', field.to - 1) : -1
  return tab >= field.from && tab + 1 < field.to ? { ...field, from: tab + 1 } : field
}

/** What a save has to know of the lists of the opened document, as one name for the set of such things. */
export function contentsNames(xml) {
  const lists = listsOf(xml).map(({ code, entries }) => ({ code, entries: entries.map(({ text, target, fields, whole }) => ({ text, target, fields: fields.map(field => mended(text, field)), whole })) }))
  return lists.length ? [PLACE + JSON.stringify(lists)] : []
}

// A paragraph with its PAGEREF and SEQ fields around the characters they had, or null when a run cannot be told apart.
function withFields(paragraph, fields) {
  if (paragraph.includes('<w:fldSimple')) return null
  const pieces = [], open = [], places = []
  let at = 0, place = 0
  for (const [piece, content] of paragraph.matchAll(/<w:r(?: [^>]*)?>([\s\S]*?)<\/w:r>|<[^>]*>|[^<]+/g)) {
    if (content === undefined) {
      if (/^<w:(?:hyperlink|sdt|smartTag|customXml)[ >]/.test(piece) && !piece.endsWith('/>')) places.push(place = pieces.length + 1)
      else if (/^<\/w:(?:hyperlink|sdt|smartTag|customXml)>/.test(piece)) { places.pop(); place = places.at(-1) || 0 }
      pieces.push({ xml: piece })
      continue
    }
    const format = content.match(/^\s*<w:rPr>[\s\S]*?<\/w:rPr>/)?.[0] || '', inside = content.slice(format.length)
    const kind = inside.match(/<w:fldChar\b[^>]*?w:fldCharType="(begin|separate|end)"/)?.[1], code = inside.match(/<w:instrText\b[^>]*>([^<]*)/)?.[1]
    if (kind || code !== undefined) {
      if (inside.replace(/<w:fldChar\b[^>]*?(?:\/>|><\/w:fldChar>)|<w:instrText\b[^>]*>[^<]*<\/w:instrText>/, '').trim()) return null
      const mark = { xml: piece }
      if (kind === 'begin') open.push({ marks: [], code: '' })
      const field = open.at(-1)
      field?.marks.push(mark)
      if (field && code !== undefined) field.code += code
      pieces.push(mark)
      if (kind === 'separate' && field && LINK.test(field.code)) { field.link = true; places.push(place = pieces.length) }
      if (kind === 'end' && field) {
        open.pop()
        if (NUMBER.test(field.code)) for (const one of field.marks) one.xml = ''
        if (field.link) { places.pop(); place = places.at(-1) || 0 }
      }
      continue
    }
    const start = piece.slice(0, piece.indexOf('>') + 1)
    const parts = [...inside.replaceAll('<w:lastRenderedPageBreak/>', '').matchAll(/<w:t( [^>]*)?>([^<]*)<\/w:t>|<w:(tab|br|cr|noBreakHyphen|softHyphen)(?: [^>]*)?\/>|<[^>]*>|[^<]+/g)]
    if (parts.some(([, , words, special]) => words === undefined && !special)) { // a note mark, a picture: shows no characters of ours
      if (parts.some(([, , words, special]) => words !== undefined || special)) return null
      pieces.push({ xml: piece })
      continue
    }
    // One run may be cut where a field starts or ends.
    const cuts = new Set(fields.flatMap(({ from, to }) => [from, to]))
    let held = '', from = at
    const flush = () => { if (held) pieces.push({ xml: start + format + held + '</w:r>', from, to: at, place, format }); held = ''; from = at }
    for (const [part, , words, special] of parts) {
      if (cuts.has(at)) flush()
      if (special) { held += part; at++; continue }
      let text = ''
      const put = () => { if (text) held += `<w:t xml:space="preserve">${text}</w:t>`; text = '' }
      for (const unit of units(words)) {
        if (cuts.has(at) && text) { put(); flush() }
        text += unit
        at += plain(unit).length
      }
      put()
    }
    flush()
  }
  if (open.length > 1) return null
  for (const { from, to, code } of fields) {
    const first = pieces.find(piece => piece.from === from), last = pieces.find(piece => piece.to === to)
    if (!first || !last || first.place !== last.place || from >= to) return null
    const run = content => `<w:r>${first.format}${content}</w:r>`, mark = kind => run(`<w:fldChar w:fldCharType="${kind}"/>`)
    first.xml = mark('begin') + run(`<w:instrText xml:space="preserve">${escaped(plain(code))}</w:instrText>`) + mark('separate') + first.xml
    last.xml += mark('end')
  }
  return pieces.map(piece => piece.xml).join('')
}

const alike = (now, was) => now.text === was.text && (!now.target || !was.target || now.target === was.target)
// The entry of `was` for every one of `now`, or undefined: the same words, and as many of them or the same target.
function pairs(now, was) {
  const byText = new Map()
  for (const one of was) byText.has(one.text) ? byText.get(one.text).push(one) : byText.set(one.text, [one])
  const count = new Map(), seen = new Map()
  for (const { text } of now) count.set(text, (count.get(text) || 0) + 1)
  return now.map(one => {
    const same = byText.get(one.text) || [], index = seen.get(one.text) || 0
    seen.set(one.text, index + 1)
    if (same.length === count.get(one.text)) return alike(one, same[index]) ? same[index] : undefined
    const own = same.filter(other => one.target && one.target === other.target)
    return own.length === 1 ? own[0] : undefined
  })
}

function restore(xml, opened) {
  const left = [...opened], edits = []
  for (const list of listsOf(xml)) {
    const [best] = left.map(was => ({ was, found: pairs(list.entries, was.entries) })).map(one => ({ ...one, count: one.found.filter(Boolean).length })).sort((a, b) => b.count - a.count)
    if (!best?.count) continue
    left.splice(left.indexOf(best.was), 1)
    const { was: { code, entries }, found, count } = best
    // An update gives the entries other targets. Without any, only a list that still has every entry is the opened one.
    const most = Math.max(list.entries.length, entries.length), kept = list.entries.some(one => one.target) ? count * 2 >= most : count === most
    let ownCode = kept && list.at >= 0 && code && list.code !== code
    list.entries.forEach((now, i) => {
      const was = found[i]
      if (!was || !now.whole || !was.whole || JSON.stringify(now.fields) === JSON.stringify(was.fields)) return
      let paragraph = xml.slice(now.start, now.end)
      const at = list.at - now.start, first = ownCode && at >= 0 && list.to <= now.end // the code of a list stands in its first entry
      if (first) paragraph = paragraph.slice(0, at) + code + paragraph.slice(list.to - now.start)
      const own = withFields(paragraph, was.fields)
      if (!own) return
      edits.push([now.start, now.end, own])
      if (first) ownCode = false
    })
    if (ownCode) edits.push([list.at, list.to, code])
  }
  let out = '', at = 0
  for (const [from, to, text] of edits.sort((a, b) => a[0] - b[0])) if (from >= at) { out += xml.slice(at, from) + text; at = to }
  return out + xml.slice(at)
}

/** The exported bytes with the lists of the opened document as they were, `opened` being what readDocxBaseline knows of it and `current` the document part of these bytes. What is put back is written only when `sound` accepts the whole part. */
export async function restoreContents(bytes, opened, current, sound) {
  const lists = [...opened || []].filter(name => name.startsWith(PLACE)).flatMap(name => JSON.parse(name.slice(PLACE.length)))
  if (!lists.length) return bytes
  const xml = await current(), restored = restore(xml, lists)
  if (restored === xml || !await sound(restored)) return bytes
  return rewriteEntry(bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes), DOCUMENT, () => restored)
}
