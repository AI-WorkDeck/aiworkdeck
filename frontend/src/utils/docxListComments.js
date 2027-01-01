// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Comments on words in a table of contents or an index (dev-board#3118): Writer opens them with their paragraphs but
// without a single word, and the next save loses the words for good. So the words travel in the initials of the comment;
// the editor puts them where they belong as soon as the file is open and the initials back (office_thread.js,
// fillComments). They come without the formatting inside the comment.
import { legible } from './docxContents.js'

const LIST = /^\s*(?:TOC|TOA|INDEX|BIBLIOGRAPHY)(?![^\s\\])/i
const COMMENT = /(<w:comment\s[^>]*>)([\s\S]*?)(<\/w:comment>)/g, INITIALS = /\sw:initials="([^"]*)"/
const MARK = 'awd:', LINES = 'comment lines\0'
export const isLinesName = name => name.startsWith(LINES)
const encode = text => btoa(Array.from(new TextEncoder().encode(text), byte => String.fromCharCode(byte)).join(''))
const decode = data => new TextDecoder('utf-8', { fatal: true }).decode(Uint8Array.from(atob(data), c => c.charCodeAt(0)))
// What holdComments wrote as [initials, words], or null: the user's own initials may begin like our mark.
const carried = mark => {
  try {
    const both = JSON.parse(decode(mark.slice(MARK.length)))
    return Array.isArray(both) && both.length === 2 && both.every(one => typeof one === 'string') ? both : null
  } catch { return null }
}
const plain = text => text.replaceAll('&quot;', '"').replaceAll('&lt;', '<').replaceAll('&gt;', '>').replaceAll('&apos;', "'").replaceAll('&amp;', '&')
const escaped = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;')
const INLINE = { '\t': '<w:tab/>', '\n': '<w:br/>' }
// `last` is the start tag of the last paragraph: its id says which comment is an answer or resolved.
const paragraphs = (lines, last = '<w:p>') => lines.map((line, i) => (i === lines.length - 1 ? last : '<w:p>') + '<w:r>' +
  line.split(/([\t\n])/).map(part => INLINE[part] || `<w:t xml:space="preserve">${escaped(part)}</w:t>`).join('') + '</w:r></w:p>').join('')
const SHOWN = { tab: '\t', br: '\n', cr: '\n', noBreakHyphen: '\u2011' }
const paragraphsOf = xml => xml.replace(/<w:p(?:\s[^>]*)?\/>/g, '<w:p></w:p>').split('</w:p>').slice(0, -1).map(p => [...p.replace(/<w:pPr>[\s\S]*?<\/w:pPr>/g, '').matchAll(/<w:t(?:\s[^>]*)?(?<!\/)>([^<]*)<|<w:(tab|br|cr|noBreakHyphen)(?:\s[^>]*)?\/>/g)].map(([, words, special]) => special ? SHOWN[special] : plain(words)).join(''))
const oneLine = lines => lines.join('').replaceAll('\n', '')
const wordsOf = xml => paragraphsOf(xml).join('\n')

// The ids of the comments that stand inside a list of the document, between the start and the end of its field.
function listedIn(xml) {
  const listed = new Set(), open = []
  for (const [token, kind, code, instruction, empty, id] of legible(xml).matchAll(/<w:fldChar\b[^>]*?w:fldCharType="(begin|separate|end)"|<w:instrText\b[^>]*>([^<]*)|<w:fldSimple\b[^>]*?\sw:instr="([^"]*)"[^>]*?(\/?)>|<\/w:fldSimple>|<w:commentReference\s[^>]*?w:id="([^"]*)"/g)) {
    if (id !== undefined) { if (open.some(field => LIST.test(field.code))) listed.add(id) }
    else if (kind === 'begin') open.push({ code: '', reading: true })
    else if (instruction !== undefined) { if (!empty) open.push({ code: instruction }) }
    else if (kind === 'separate') { if (open.length) open.at(-1).reading = false }
    else if (code !== undefined) { if (open.at(-1)?.reading) open.at(-1).code += code }
    else if (kind === 'end' || token === '</w:fldSimple>') open.pop()
  }
  return listed
}

// Every comment with words on a list of the document: [its tag, body, end, words].
function listComments(comments, xml, replace) {
  const listed = listedIn(xml)
  if (!listed.size) return comments
  const own = legible(comments), changed = own.replace(COMMENT, (all, tag, body, end) => {
    const text = wordsOf(body)
    return text.trim() && listed.has(tag.match(/\sw:id="([^"]*)"/)?.[1]) ? replace(tag, body, end, text) : all
  })
  return changed === own ? comments : changed
}

/** The comments part with the words of the comments on a list of the document in their initials. */
export function holdComments(comments, xml) {
  return listComments(comments, xml, (tag, body, end, text) => {
    const mark = MARK + encode(JSON.stringify([plain(tag.match(INITIALS)?.[1] || ''), text]))
    return tag.replace(INITIALS, '').replace(/>$/, ` w:initials="${mark}">`) + body + end
  })
}

/** What the opened file has in those comments with more than one paragraph, as names for the baseline. */
export function commentLines(comments, xml) {
  const names = []
  listComments(comments, xml, (tag, body, end, text) => { if (text.includes('\n')) names.push(LINES + JSON.stringify(paragraphsOf(body))) })
  return names
}

/** The exported comments part without our marks. The editor leaves none; should it, the words of an empty comment come back here. Words the editor filled in come out as one paragraph without the line breaks: they get the paragraphs of the opened file again, as long as they stand on a list of the exported document `xml`. */
export function releaseComments(comments, opened, xml = '') {
  const lines = new Map([...opened || []].filter(isLinesName).map(name => JSON.parse(name.slice(LINES.length))).map(own => [oneLine(own), own]))
  if (!lines.size && !comments.includes(`w:initials="${MARK}`)) return comments
  const listed = lines.size ? listedIn(xml) : new Set()
  return comments.replace(COMMENT, (all, tag, body, end) => {
    const mark = tag.match(INITIALS)?.[1], held = mark?.startsWith(MARK) && carried(mark)
    if (!held) {
      if (!listed.has(tag.match(/\sw:id="([^"]*)"/)?.[1])) return all
      const now = paragraphsOf(body), own = now.length === 1 && lines.get(oneLine(now))
      return own && own.join('\n') !== now[0] ? tag + paragraphs(own, body.match(/<w:p(?:\s(?:[^>]*[^/>])?)?>/)?.[0]) + end : all
    }
    const [initials, text] = held
    const words = wordsOf(body).trim() ? body : paragraphs(text.split('\n'))
    return tag.replace(INITIALS, () => ` w:initials="${escaped(initials)}"`) + words + end
  })
}
