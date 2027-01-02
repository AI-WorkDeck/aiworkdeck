// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Fields inside an insertion or deletion. The engine writes one in pieces: of a field deleted in the editor the marks
// between code and result and at the end stand outside the deletion, and of one that was deleted in the opened file
// already, everything but its words. Neither can travel in a code again (docxFieldText.js), and the second is no longer
// deleted. So such a field is written in one piece, and files that have it in pieces, as Word may write it run by run,
// are opened as if it were one.

/** First in the data of a field that is inside a revision in the opened file. 15 bytes: 20 characters of base64 whatever follows. */
export const REVISED = '<awd:revision/>'

const TOKENS = /<(\/?)w:(ins|del)(?=[\s>])[^>]*>|<w:r(?:\s[^>]*)?(?:\/>|>([\s\S]*?)<\/w:r>)/g
const MARKS = /<w:fldChar\b[^>]*?w:fldCharType="(begin|separate|end)"|<w:(?:instrText|delInstrText)\b[^>]*>([^<]*)<|<w:fldSimple\b/g
const FORMAT = /<w:rPr\/>|<w:rPr>[\s\S]*?<\/w:rPr>/g
const BETWEEN = /\s+|<w:(?:bookmarkStart|bookmarkEnd|commentRangeStart|commentRangeEnd|proofErr)\s[^>]*\/>/g
const NO_WORDS = /<w:fldChar\b[^>]*?(?:\/>|>(?:<w:ffData>[\s\S]*?<\/w:ffData>)?<\/w:fldChar>)|<w:(instrText|delInstrText|t|delText)\b(?:[^>]*\/>|[^>]*><\/w:\1>)|<w:(instrText|delInstrText)\b[^>]*>[^<]*<\/w:\2>|<w:(?:lastRenderedPageBreak|proofErr)\b[^>]*\/>/g
const EMPTY_RUN = /<w:r(?:\s[^>]*)?(?:\/>|>(?:<w:rPr\/>|<w:rPr>(?:(?!<\/w:rPr>)[\s\S])*<\/w:rPr>)?<\/w:r>)/g
// A revision with nothing in it, past the format of a paragraph and the properties of a table row: there it says that the
// paragraph mark or the row itself was inserted or deleted, and the engine writes the one of a paragraph with two tags.
const EMPTY_REVISION = /<w:(rPr|trPr)>[\s\S]*?<\/w:\1>|<w:(ins|del)\s[^>]*[^>/]><\/w:\2>/g

const who = tag => tag.match(/^<w:(?:ins|del)/)[0] + (tag.match(/\sw:author="[^"]*"/)?.[0] || '')
const when = tag => tag.match(/\sw:date="[^"]*"/)?.[0]
const same = (a, b) => a.length === b.length && a.every((tag, i) => who(tag) === who(b[i]))
const closed = tags => [...tags].reverse().map(tag => `</${tag.slice(1, 6)}>`).join('')

/** How a field with these pieces has to be written, or null when it stays as it is. */
function piece(field, xml, brought) {
  const { from, to, begin, end, runs, tags } = field
  let bare = '', at = from
  for (const [start, stop] of [...runs, ...tags].sort((a, b) => a[0] - b[0])) { bare += xml.slice(at, start); at = stop }
  if (bare.replace(BETWEEN, '')) return null // a link, a paragraph end
  const words = runs.filter(run => run[3])
  if (!words.length && brought && !runs.some(run => run[2].length)) return '' // its revision was resolved
  const whole = words.length ? words[0][2] : begin
  if (!whole.length || !(brought || same(begin, whole))) return null
  if (!words.every(run => same(run[2], whole))) return null
  if (!runs.every(run => run[2].every(tag => whole.some(one => who(one) === who(tag))))) return null
  if (!tags.length && same(begin, whole)) return null
  let out = '', within = begin
  if (!same(begin, whole)) { out = closed(begin) + whole.join(''); within = whole }
  let inside = xml.slice(from, to)
  for (const [start, stop] of [...tags].reverse()) inside = inside.slice(0, start - from) + inside.slice(stop - from)
  inside = inside.replace(EMPTY_RUN, '')
  if (whole.some(tag => tag.startsWith('<w:del'))) inside = inside.replace(/(<\/?w:)instrText(?=[\s/>])/g, '$1delInstrText').replace(/(<\/?w:)t(?=[\s/>])/g, '$1delText')
  const stays = same(within, end) && within.every((tag, i) => when(tag) === when(end[i]))
  return out + inside + (stays ? '' : closed(within) + end.join(''))
}

/**
 * `xml` with every field in one piece that `wanted` says yes to, called with its code, whether others are in the code and
 * whether it has a result. `brought(code)`: whether the whole field was in a revision when the file was opened.
 */
export function joinRevisions(xml, wanted, brought = () => false) {
  if (!/<w:(?:ins|del)\s/.test(xml) && !xml.includes('ADDIN awdx')) return xml
  const stack = [], edits = []
  let field = null, depth = 0
  for (const m of xml.matchAll(TOKENS)) {
    const [token, close, kind, content = ''] = m, to = m.index + token.length
    if (kind) {
      if (token.endsWith('/>')) continue
      if (close) stack.pop(); else stack.push(token)
      if (field) field.tags.push([m.index, to])
      continue
    }
    const bare = content.replace(FORMAT, ''), marks = [...bare.matchAll(MARKS)]
    if (!field && !marks.some(mark => mark[1] === 'begin')) continue
    const run = [m.index, to, [...stack], !!bare.replace(NO_WORDS, '').trim()]
    field?.runs.push(run)
    for (const [mark, type, code] of marks) {
      if (type === 'begin') {
        if (depth++) { if (field.reading && depth === 2) field.inner = true }
        else field = { from: m.index, begin: run[2], runs: [run], tags: [], code: '', inner: false, reading: true, shown: false }
      } else if (!field) continue
      else if (mark.startsWith('<w:fldSimple')) field.inner ||= field.reading
      else if (type === 'separate') { if (depth === 1) { field.reading = false; field.shown = true } }
      else if (type === 'end') {
        if (--depth) continue
        Object.assign(field, { to, end: run[2] })
        const next = wanted(field) ? piece(field, xml, brought(field.code)) : null
        if (next !== null) edits.push([field.from, to, next])
        field = null
      } else if (depth === 1 && field.reading) field.code += code
    }
  }
  if (!edits.length) return xml
  let out = '', at = 0
  for (const [from, to, next] of edits) {
    if (from < at) continue
    out += xml.slice(at, from) + next
    at = to
  }
  out += xml.slice(at)
  for (let before = ''; before !== out;) { before = out; out = out.replace(EMPTY_REVISION, (all, properties) => properties ? all : '') }
  return out
}
