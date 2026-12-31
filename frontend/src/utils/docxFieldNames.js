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
