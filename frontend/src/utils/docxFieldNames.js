// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Field codes Writer rewrites on every save although nobody touched them, unseen
// on screen (dev-board#3118).
//
// Names: Writer knows five kinds of numbered items and gives them the name of its
// own language: SEQ Figure is saved as SEQ 图示, and TOC \c "Figure" likewise. Word's
// next caption is a Figure again, starts at 1 and is not in the table of figures.
// While the file is open such a name has the mark _awd, so Writer does not know it.
const NAMES = '(?:Illustration|Table|Text|Drawing|Figure)'
const QUOTE = '(?:&quot;|")?'
const NAMED = {
  SEQ: new RegExp(`^\\s*SEQ\\s+${QUOTE}${NAMES}(?=[\\s"&\\\\]|$)`, 'i'),
  TOC: new RegExp(`^\\s*TOC\\s[\\s\\S]*?\\\\[ac]\\s+${QUOTE}${NAMES}(?=[\\s"&\\\\]|$)`, 'i'),
}
const MARKED = new RegExp(`(\\bSEQ\\s+${QUOTE}|\\\\[ac]\\s+${QUOTE})(${NAMES})_awd(?![\\w-])`, 'gi')
const LEFT = new RegExp(`\\b${NAMES}_awd(?![\\w-])`, 'i')

/** Where the mark goes in a code given as its pieces [{ at, text }], or -1. */
export function nameMarkAt(type, pieces) {
  let end = NAMED[type]?.exec(pieces.map(piece => piece.text).join(''))?.[0].length
  if (!end) return -1
  for (const { at, text } of pieces) {
    if (end <= text.length) return at + end
    end -= text.length
  }
  return -1
}
/** What Writer needs to read the name of a numbering, as edits [from, to, text]: SEQ in capitals, and a switch after the name. */
export function readableSequence(pieces) {
  const code = pieces.map(piece => piece.text).join(''), edits = []
  if (!/^\s*SEQ\s+[^\s\\]/i.test(code)) return edits
  let word = code.search(/\S/), left = 3
  for (const { at, text } of pieces) {
    const part = left > 0 && word < text.length ? text.slice(Math.max(word, 0), Math.max(word, 0) + left) : ''
    if (part !== part.toUpperCase()) edits.push([at + Math.max(word, 0), at + Math.max(word, 0) + part.length, part.toUpperCase()])
    left -= part.length
    word -= text.length
  }
  const last = pieces.findLast(piece => piece.text.trim()), end = last.at + last.text.trimEnd().length
  if (!code.includes('\\')) edits.push([end, end, ' \\* ARABIC'])
  return edits
}
export const releaseNames = code => code.replace(MARKED, '$1$2')
export const hasNameMark = code => LEFT.test(code)

// Index and contents entries: Writer adds ": " to the words of every XE and drops
// \b, \i, \t and \r; it writes a TC one level lower and without \f. They have to stay
// live, or updating an index would find none. So a save puts back the codes the
// opened file had, found by their words; for equal words by their order, if there are
// still as many. Anything else is the user's, or not certain: it stays as Writer has it.
const plain = code => code.replaceAll('&quot;', '"').replaceAll('&lt;', '<').replaceAll('&gt;', '>').replaceAll('&apos;', "'").replaceAll('&amp;', '&')
const escaped = code => code.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
const ADDED = /^(\s*XE\s+"(?:\\.|[^"\\])*): (?="\s*$)/i
const keyOf = code => {
  const [, type, quoted, bare] = code.match(/^\s*(XE|TC)\s+(?:"((?:\\.|[^"\\])*)"|([^\s"\\]+))/i) || []
  return type && type.toUpperCase() + ' ' + (quoted ?? bare).replace(/\\(.)/g, '$1')
}
const PREFIX = 'entry\0'

/** Names for the codes of a part's entries, to be kept in the set of things known about the opened file. */
export function entryNames(part, codes) {
  const seen = new Map()
  return codes.filter(keyOf).map(code => {
    const key = [part, keyOf(code)].join('\0'), count = seen.get(key) || 0
    seen.set(key, count + 1)
    return PREFIX + [key, count, code].join('\0')
  })
}

export function restoreEntries(xml, part, opened) {
  const CODE = /(<w:(instrText|delInstrText)\b[^>]*>)(\s*(?:XE|TC)\s[^<]*)(?=<\/w:\2>)/gi
  if (!/<w:(?:instrText|delInstrText)\b[^>]*>\s*(?:XE|TC)\s/i.test(xml)) return xml
  const own = new Map(), count = new Map(), seen = new Map()
  for (const name of opened || []) {
    if (!name.startsWith(PREFIX + part + '\0')) continue
    const [, , key, index, code] = name.split('\0')
    if (!own.has(key)) own.set(key, [])
    own.get(key)[index] = [...own.get(key)[index] || [], code]
  }
  const bare = code => plain(code).replace(ADDED, '$1')
  for (const [, , , code] of xml.matchAll(CODE)) count.set(keyOf(bare(code)), (count.get(keyOf(bare(code))) || 0) + 1)
  return xml.replace(CODE, (all, tag, element, code) => {
    const now = bare(code), key = keyOf(now), codes = own.get(key)
    if (!codes) return tag + (now === plain(code) ? code : escaped(now))
    const index = seen.get(key) || 0
    seen.set(key, index + 1)
    const possible = codes.length === count.get(key) ? new Set(codes[index]) : new Set(codes.flat())
    return tag + escaped(possible.size === 1 ? [...possible][0] : now)
  })
}

// Numberings: Writer keeps the name of a SEQ and one of five formats, and drops all
// else: \s 1 (count anew in every chapter), \r 5, \h, \* CHINESENUM3, \* MERGEFORMAT.
// So a save puts back the codes of the opened file here as well. A code belongs to the
// same name in the same format; if those differ, to the one showing the same number, or
// after an update of the numbers to the same place among as many. Otherwise it stays.
const NUMBERING = 'numbering\0'
const FORMATS = /^\\\*\s*(ARABIC|ROMAN|roman|ALPHABETIC|alphabetic)(?![^\s\\])/
const numberingOf = code => {
  const [, name, switches = ''] = plain(code).match(/^\s*SEQ\s+("[^"]*"|[^\\]*[^\\\s])\s*(\\[\s\S]*)?$/i) || []
  return name && name.replaceAll('"', '').toLowerCase() + ' ' + (switches.match(/\\\*[^\\]*/)?.[0].match(FORMATS)?.[1] || 'ARABIC')
}
// The fields of a part that `keyOf` gives a key: { key, code, shown, at, to }, the code standing from `at` to `to` if it
// is in one piece (blank ones beside it do not count), else `at` is -1.
export function fieldsOf(xml, keyOf) {
  const found = [], open = []
  const tokens = /<w:fldChar\b[^>]*?w:fldCharType="(begin|separate|end)"|<w:(?:instrText|delInstrText)\b[^>]*?(?:\/>|>([^<]*))|<w:(?:t|delText)(?:\s[^>]*)?>([^<]*)|<w:fldSimple\b[^>]*?\sw:instr="([^"]*)"[^>]*?(\/?)>|<\/w:fldSimple>/g
  for (let m; (m = tokens.exec(xml));) {
    const field = open.at(-1), [token, kind, code, words, instruction, empty] = m
    if (kind === 'begin' || instruction !== undefined) {
      if (field?.reading) field.inner = true
      if (!empty) open.push({ code: instruction || '', shown: '', reading: instruction === undefined, inner: false, at: [] })
    } else if (code !== undefined) {
      if (!field?.reading) continue
      field.code += code
      if (code.trim()) field.at.push([m.index + token.length - code.length, m.index + token.length])
    } else if (words !== undefined) { for (const outer of open) if (!outer.reading) outer.shown += words }
    else if (kind === 'separate') { if (field) field.reading = false }
    else if (token.startsWith('</') || kind === 'end') {
      const done = open.pop(), key = done && !done.inner && keyOf(done.code)
      if (key) found.push({ key, code: done.code, shown: done.shown, at: done.at.length === 1 ? done.at[0][0] : -1, to: done.at[0]?.[1] })
    }
  }
  return found
}
// The names whose numbers Writer counts wrong, given all SEQ codes of a file: it knows nothing of \s, of the bookmark
// after a name, of \h or of other formats, makes every number of a quoted name 1, and takes two spellings of a name for
// two names. An update leaves them alone. With a bookmark behind the name, Writer takes both for the name: both are given.
const COUNTED = /^\s*[Ss][Ee][Qq]\s+[^\s\\"]+(?:\s*\\(?:r\s*\d+|[nc]|\*(?:\s*(?:MERGEFORMAT(?![\s\S]*\\\*)|ARABIC|Arabic|arabic)|\s+(?:ROMAN|roman|ALPHABETIC|alphabetic)))(?![^\s\\]))*\s*$/
export function uncountedNames(codes) {
  const spellings = new Map(), names = new Set()
  for (const code of codes) {
    const all = (code.match(/^\s*SEQ\s+([^\\]*)/i)?.[1] || '').trim(), written = all.match(/^"[^"]*"|^[^\s"]*/)[0]
    const [name, whole] = [written, all].map(v => v.replaceAll('"', '').trim().toLowerCase())
    if (!name) continue
    if (!COUNTED.test(code) || (spellings.get(name) ?? written) !== written) names.add(name).add(whole)
    spellings.set(name, written)
  }
  return [...names]
}
export const isNumbering = code => /^\s*SEQ\s/i.test(code)
export const numberingNames = (part, xml) => fieldsOf(xml, numberingOf).map(({ key, code, shown }, index) => NUMBERING + [part, index, key, shown, code].join('\0'))

export const groupsOf = (list, keyOf) => {
  const all = new Map()
  for (const one of list) all.has(keyOf(one)) ? all.get(keyOf(one)).push(one) : all.set(keyOf(one), [one])
  return all
}
export function restoreNumberings(xml, part, opened) {
  if (!/<w:(?:instrText|delInstrText)\b[^>]*>\s*SEQ\s/i.test(xml)) return xml
  const own = []
  for (const name of opened || []) {
    if (!name.startsWith(NUMBERING + part + '\0')) continue
    const [, , index, key, shown, code] = name.split('\0')
    own[index] = { key, shown, code }
  }
  if (!own.length) return xml
  const before = groupsOf(own, one => one.key), edits = []
  // Codes for `now` out of `was`, when they are certain.
  const pair = (now, was = []) => {
    if (new Set(was.map(one => one.code)).size === 1) return now.map(() => was[0].code)
    return now.length === was.length ? was.map(one => one.code) : null
  }
  for (const [key, now] of groupsOf(fieldsOf(xml, numberingOf), one => one.key)) {
    const was = before.get(key)
    if (!was) continue
    const shownNow = groupsOf(now, one => one.shown), shownWas = groupsOf(was, one => one.shown)
    const updated = now.length === was.length && [...shownNow].some(([shown, list]) => list.length !== shownWas.get(shown)?.length)
    const put = (list, codes) => codes?.forEach((code, i) => { if (list[i].at >= 0) edits.push([list[i].at, list[i].to, code]) })
    if (updated || new Set(was.map(one => one.code)).size === 1) put(now, pair(now, was))
    else for (const [shown, list] of shownNow) put(list, pair(list, shownWas.get(shown)))
  }
  let out = '', at = 0
  for (const [from, to, code] of edits.sort((a, b) => a[0] - b[0])) { out += xml.slice(at, from) + code; at = to }
  return out + xml.slice(at)
}
