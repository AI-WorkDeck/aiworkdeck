// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Tables of contents, tables of figures and indexes (dev-board#3118). Writer keeps their words, but writes the fields
// around them anew on every save, touched or not:
//   the code     TOC \o "2-3" \n "2-2"        ->  TOC \o "1-3": Word's next update lists other headings
//   an entry     title, tab, [PAGEREF: 4]     ->  title, [PAGEREF: tab, 4], or [PAGEREF: title, tab, 4], or no PAGEREF
//                [SEQ chapter: 1]-[PAGEREF: 4] ->  [PAGEREF: 1-4]
// "Update page numbers only" in Word then replaces the tab or the title by a number. So a save puts the fields of an
// entry back around the same words, and the code of a list that still has most of its entries. An entry with other
// words or another target is the user's or comes from an update: only the tab before its number leaves the page field.
import { rewriteEntry } from './docxAppProps.js'

const DOCUMENT = 'word/document.xml', PLACE = 'contents\0'
const LIST = /^\s*(?:TOC|TOA|INDEX)(?![^\s\\])/i
const NUMBER = /^\s*(?:PAGEREF|SEQ)\s/i, LINK = /^\s*HYPERLINK\s/i
export const isContents = code => LIST.test(code)
export const isContentsName = name => name.startsWith(PLACE)

const plain = text => text.replaceAll('&quot;', '"').replaceAll('&lt;', '<').replaceAll('&gt;', '>').replaceAll('&apos;', "'").replaceAll('&amp;', '&')
const escaped = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
/** The same XML for reading with patterns, never for writing: no tags in comments or processing instructions, and no CDATA sections. Writer writes none of them. */
export function legible(xml) {
  if (!xml.includes('<!') && !xml.includes('<?', 1)) return xml
  const kept = []
  let at = 0
  for (const m of xml.matchAll(/<!--[\s\S]*?-->|<!\[CDATA\[([\s\S]*?)\]\]>|<\?(?!xml\s)[\s\S]*?\?>/g)) {
    kept.push(xml.slice(at, m.index), escaped(m[1] || ''))
    at = m.index + m[0].length
  }
  return kept.join('') + xml.slice(at)
}
const units = text => text.match(/&[^;]*;|[\s\S]/g) || [] // what counts as one character of a w:t
const SHOWN = { tab: '\t', br: '\n', cr: '\n', noBreakHyphen: '\u2011', softHyphen: '\u00ad' }
const targetOf = code => code.match(/^\s*PAGEREF\s+"?([^\s"\\]+)/i)?.[1] || code.match(/^\s*HYPERLINK\s[\s\S]*?\\l\s+"?([^\s"\\]+)/i)?.[1]

// Where the paragraph that `at` stands in starts, past those of a text box before it; 0 when it stands in none.
function paragraphAt(xml, at) {
  for (let i = at, closed = 0; (i = xml.lastIndexOf('w:p', i - 1)) > 0;) {
    if (xml.startsWith('</', i - 2)) { if (xml[i + 3] === '>') closed++ }
    else if (xml[i - 1] === '<' && /[\s>]/.test(xml[i + 3]) && xml[xml.indexOf('>', i) - 1] !== '/' && !closed--) return i - 1
  }
  return 0
}

// The lists of a document: { code, at, to, entries }, the code standing from `at` to `to`; it is null when there is more
// than text in it. An entry is a paragraph: { text, target, fields: [{ from, to, code }], whole, start, end }; `whole` if nothing in it is in doubt,
// `target` null for a link whose target stands in another part: Writer saves it in the document part.
// The paragraphs of a text box in an entry are neither entries nor words of it.
function listsOf(xml) {
  const lists = [], open = [], around = [] // around: the paragraphs with the text box we are in
  let list = null, entry = null
  const codes = [...xml.matchAll(/(?:>|instr=")\s*(?:TOC|TOA|INDEX)[\s\\<"]/gi)]
  if (!codes.length) return lists
  const first = codes[0].index, last = codes.at(-1).index
  const startEntry = at => {
    const inside = entry && list && entry.of === list
    if (entry) { entry.whole = false; around.push(entry) }
    entry = { text: '', target: undefined, fields: [], whole: true, start: at, end: -1, of: list }
    if (list && !inside) list.entries.push(entry)
  }
  const starts = made => { list = made; lists.push(list); if (entry) { entry.before = entry.text.length; entry.of = list } return list }
  // The paragraph a list starts or ends in may show nothing of the list: it is no entry then.
  const leave = () => { if (entry && !entry.fields.length && entry.text.length === (entry.before || 0)) entry.outside = true }
  const tokens = /<w:p(?=[\s>])(?:[^>]*[^/>])?>|<\/w:p>|<w:fldChar\b[^>]*?w:fldCharType="(begin|separate|end)"[^>]*>|<w:(?:instrText|delInstrText)\b[^>]*?(?:\/>|>([^<]*))|<w:t(?:\s[^>]*)?(?<!\/)>([^<]*)|<w:(tab|br|cr|noBreakHyphen|softHyphen)(?:\s+w:(?:type|clear)="[^"]*")*\s*\/>|<w:fldSimple\b[^>]*?\sw:instr="([^"]*)"[^>]*?(\/?)>|<\/w:fldSimple>|<w:hyperlink\b[^>]*>|<w:(?:del|moveFrom|moveTo|txbxContent|sym|delText)[\s>]/g
  tokens.lastIndex = paragraphAt(xml, first)
  for (let m; (m = tokens.exec(xml));) {
    const [token, kind, code, words, special, instruction, empty] = m, field = open.at(-1)
    if (kind === 'begin' || instruction !== undefined) {
      if (field?.reading) field.inner = true
      if (empty) continue
      open.push({ code: instruction || '', reading: instruction === undefined, inner: false, at: [], entry, from: entry?.text.length ?? 0 })
      if (instruction !== undefined && !list && isContents(instruction)) { open.at(-1).list = starts({ code: instruction, at: -1, to: -1, entries: [entry] }) }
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
        field.list = starts({ code: between === field.code ? field.code : null, at: apart ? -1 : at, to, entries: entry ? [entry] : [] })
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
    } else if (token === '</w:p>') { if (entry) entry.end = m.index; if (list) leave(); entry = around.pop() || null; if (!entry && !list && m.index > last) break }
    else if (/^<w:p[\s>]/.test(token)) startEntry(m.index)
    else if (!entry) continue
    else if (words !== undefined) { if (!field?.reading) entry.text += plain(words) }
    else if (special) { if (!field?.reading) entry.text += SHOWN[special] }
    else if (token.startsWith('<w:hyperlink')) entry.target ??= token.match(/\sw:anchor="([^"]*)"/)?.[1] || (/\sr:id="/.test(token) ? null : undefined)
    else entry.whole = false
  }
  for (const one of lists) one.entries = one.entries.filter(e => e && !e.outside && e.end > e.start && (e.text || e.fields.length))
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
  const lists = listsOf(legible(xml)).map(({ code, entries }) => ({ code, entries: entries.map(({ text, target, fields, whole }) => ({ text, target, fields: fields.map(field => mended(text, field)), whole })) }))
  return lists.length ? [PLACE + JSON.stringify(lists)] : []
}

// The format of a run; the one before a change of it stands inside.
const FORMAT = String.raw`(?:<w:rPr>(?:(?!</w:r>|<w:(?:t|tab|fldChar|instrText|delInstrText)[\s>/])[\s\S])*</w:rPr>)?`, RUN = `<w:r(?:\\s[^>]*)?>${FORMAT}`
const OWN_FORMAT = new RegExp(String.raw`^\s*${FORMAT}`)
// A paragraph with its PAGEREF and SEQ fields around the characters they had, or null when a run cannot be told apart.
function withFields(paragraph, fields) {
  if (paragraph.includes('<w:fldSimple')) return null
  const pieces = [], open = [], places = []
  let at = 0, place = 0
  for (const [piece, content] of paragraph.matchAll(/<w:r(?:\s[^>]*)?>([\s\S]*?)<\/w:r>|<[^>]*>|[^<]+/g)) {
    if (content === undefined) {
      if (/^<w:(?:hyperlink|sdt|smartTag|customXml|ins)[\s>]/.test(piece) && !piece.endsWith('/>')) places.push(place = pieces.length + 1)
      else if (/^<\/w:(?:hyperlink|sdt|smartTag|customXml|ins)>/.test(piece)) { places.pop(); place = places.at(-1) || 0 }
      pieces.push({ xml: piece })
      continue
    }
    const format = content.match(OWN_FORMAT)?.[0] || '', inside = content.slice(format.length)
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
    if (!parts.some(([, , words, special]) => words || special)) { pieces.push({ xml: piece }); continue }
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

const alike = (now, was) => now.text === was.text && (!now.target || was.target === null || now.target === was.target)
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

// The fields of an entry whose title the user edited, when everything from the tab before its number on is as it was.
function fieldsAfter(now, was) {
  if (!was?.whole || now.target && was.target !== null && now.target !== was.target) return undefined
  // Writer puts a page field around the title of an entry that had none.
  if (!was.fields.length) return now.fields.every(({ to, code }) => to === now.text.length && /^\s*PAGEREF\s/i.test(code)) && now.text.endsWith(was.text) ? [] : undefined
  const end = was.text.slice(Math.min(...was.fields.map(field => field.from)) - 1), by = now.text.length - was.text.length
  return end.startsWith('\t') && now.text.endsWith(end) ? was.fields.map(({ from, to, code }) => ({ from: from + by, to: to + by, code })) : undefined
}

// A page field with the tab in it, in an entry with revisions: the tab and the title before it go in front, in the same revision.
const TAB_INSIDE = new RegExp(String.raw`(${RUN}<w:fldChar\b[^>]*?w:fldCharType="begin"[^>]*?(?:/>|></w:fldChar>)</w:r>${RUN}<w:(instrText|delInstrText)\b[^>]*>\s*PAGEREF\s[^<]*</w:\2></w:r>${RUN}<w:fldChar\b[^>]*?w:fldCharType="separate"[^>]*?(?:/>|></w:fldChar>)</w:r>)(${RUN})((?:<w:tab/>|<w:(?:t|delText)\b[^>]*>[^<]*</w:(?:t|delText)>)*<w:tab/>)((?:<w:(t|delText)\b[^>]*>[^<]*</w:\6>)?)</w:r>`, 'g')
// Not in a text box: what stands there is not of the entry.
const tabsOut = paragraph => paragraph.split(/(<w:txbxContent[\s>][\s\S]*<\/w:txbxContent>)/).map((part, i) => i % 2 ? part : part.replace(TAB_INSIDE, (all, field, kind, run, title, number) => `${run}${title}</w:r>${field}${number && `${run}${number}</w:r>`}`)).join('')

// Two lists in one content control: Writer keeps their entries and drops the fields around them. Such a field goes back
// around paragraphs that are exactly the entries of the opened list, in its order.
function relist(xml, { code, entries }) {
  const targets = entries.map(one => one.target)
  if (!code || !targets.length || targets.some(target => !target)) return null
  const [first, last] = [targets[0], targets.at(-1)].map(target => {
    const link = `<w:hyperlink w:anchor="${target}"`, at = xml.indexOf(link)
    return at === xml.lastIndexOf(link) ? at : -1
  })
  if (first < 0 || last < first) return null
  const start = paragraphAt(xml, first), end = xml.indexOf('</w:p>', last)
  if (!start || end < 0) return null
  const head = xml.slice(start, first).match(/^<w:p(?:\s[^>]*)?>(?:<w:pPr>(?:(?!<w:pPr[ >]|<\/w:pPr>)[\s\S])*<\/w:pPr>)?/)?.[0]
  if (!head) return null
  const mark = kind => `<w:r><w:fldChar w:fldCharType="${kind}"/></w:r>`, at = start + head.length
  const open = mark('begin') + '<w:r><w:instrText xml:space="preserve">'
  const own = xml.slice(0, at) + open + code + '</w:instrText></w:r>' + mark('separate') + xml.slice(at, end) + mark('end') + xml.slice(end)
  const list = listsOf(own).find(one => one.at === at + open.length)
  return list?.entries.length === entries.length && list.entries.every((one, i) => one.whole && one.text === entries[i].text && one.target === targets[i]) ? own : null
}

// For every list the opened one it is: { was, found, count }, the share of common entries being the best of both. Two that
// fit equally well are not told apart, unless they say the same: a guess would give a new list the code of an old one.
function matches(lists, opened) {
  const copies = new Map(), claims = new Map()
  for (const was of opened) { const key = JSON.stringify(was); copies.has(key) ? copies.get(key).push(was) : copies.set(key, [was]) }
  for (const [index, list] of lists.entries()) {
    const fits = [...copies].map(([key, [was]]) => {
      const found = pairs(list.entries, was.entries), count = found.filter(Boolean).length
      return { key, index, found, count, rank: count / Math.max(list.entries.length, was.entries.length, 1) + count / 1e9 }
    }).filter(fit => fit.count).sort((a, b) => b.rank - a.rank)
    if (!fits.length || fits[1]?.rank === fits[0].rank) continue
    const { key } = fits[0]
    claims.has(key) ? claims.get(key).push(fits[0]) : claims.set(key, [fits[0]])
  }
  const best = new Map()
  for (const [key, fits] of claims) {
    const own = copies.get(key), next = fits.sort((a, b) => b.rank - a.rank)[own.length]
    for (const fit of fits.filter(fit => !next || fit.rank > next.rank).sort((a, b) => a.index - b.index)) {
      // Of lists that say the same, the one at the same place: another list may be the other one, with all its words deleted.
      const at = own.indexOf(opened[fit.index])
      best.set(fit.index, { ...fit, was: own.splice(at < 0 ? 0 : at, 1)[0] })
    }
  }
  return best
}

// `kept`: the editor knows that no list was updated, added or removed.
function restore(xml, opened, kept) {
  let lists = listsOf(xml)
  if (kept && lists.length < opened.length) {
    const known = new Set(lists.flatMap(list => list.entries.map(one => one.target)))
    for (const was of opened) if (!was.entries.some(one => known.has(one.target))) xml = relist(xml, was) ?? xml
    lists = listsOf(xml)
  }
  const best = matches(lists, opened), left = new Set(opened), edits = [], targets = list => new Set(list.entries.map(one => one.target).filter(Boolean))
  // The opened list at the same place, unless its entries all have other targets now.
  const same = (list, i) => {
    if (!kept || lists.length !== opened.length || (best.has(i) ? best.get(i).was !== opened[i] : !left.has(opened[i]))) return undefined
    const now = targets(list), was = targets(opened[i])
    return (now.size ? [...now].some(target => was.has(target)) || opened[i].entries.some(one => one.target === null) : list.entries.length === opened[i].entries.length) ? opened[i] : undefined
  }
  for (const { was } of best.values()) left.delete(was)
  for (const [index, list] of lists.entries()) {
    const own = same(list, index), match = best.get(index) || own && { was: own, found: pairs(list.entries, own.entries), count: 0 }
    if (!match) continue
    left.delete(match.was)
    const { was: { code, entries }, found, count } = match
    // An update gives the entries other targets. Without any, or when a list is gone, only one that still has every entry is the opened one.
    const most = Math.max(list.entries.length, entries.length), enough = own === match.was || (kept && list.entries.some(one => one.target) ? count * 2 >= most : count === most)
    let ownCode = enough && list.at >= 0 && code && list.code !== code
    list.entries.forEach((now, i) => {
      const edited = own === match.was && list.entries.length === entries.length && !found[i] ? fieldsAfter(now, entries[i]) : undefined
      const fields = found[i]?.whole ? found[i].fields : edited || now.fields.map(field => mended(now.text, field))
      if (now.whole && JSON.stringify(now.fields) === JSON.stringify(fields)) return
      let paragraph = xml.slice(now.start, now.end)
      const at = list.at - now.start, first = ownCode && at >= 0 && list.to <= now.end // the code of a list stands in its first entry
      if (first) paragraph = paragraph.slice(0, at) + code + paragraph.slice(list.to - now.start)
      edits.push([now.start, now.end, now.whole && withFields(paragraph, fields) || tabsOut(paragraph)])
      if (first) ownCode = false
    })
    if (ownCode) edits.push([list.at, list.to, code])
  }
  let out = '', at = 0
  for (const [from, to, text] of edits.sort((a, b) => a[0] - b[0])) if (from >= at) { out += xml.slice(at, from) + text; at = to }
  return out + xml.slice(at)
}

/** The exported bytes with the lists of the opened document as they were, `opened` being what readDocxBaseline knows of it, `current` the document part of these bytes and `kept` whether the editor knows that no list was updated, added or removed. What is put back is written only when `sound` accepts the whole part. */
export async function restoreContents(bytes, opened, current, sound, kept) {
  const lists = [...opened || []].filter(isContentsName).flatMap(name => JSON.parse(name.slice(PLACE.length)))
  if (!lists.length) return bytes
  const xml = await current()
  if (legible(xml) !== xml) return bytes
  const restored = restore(xml, lists, kept)
  if (restored === xml || !await sound(restored)) return bytes
  return rewriteEntry(bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes), DOCUMENT, () => restored)
}
