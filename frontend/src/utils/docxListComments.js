// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Comments on words in a table of contents or an index (dev-board#3118): Writer opens them with their paragraphs but
// without a single word, and the next save loses the words for good. So the words travel in the initials of the comment;
// the editor puts them where they belong as soon as the file is open and the initials back (office_thread.js,
// fillComments). They come without the formatting inside the comment.
const LIST = /(?:>|instr=")\s*(?:TOC|TOA|INDEX|BIBLIOGRAPHY)[\s\\<"]/i
const COMMENT = /(<w:comment\s[^>]*>)([\s\S]*?)(<\/w:comment>)/g, INITIALS = /\sw:initials="([^"]*)"/
const MARK = 'awd:'
const encode = text => btoa(Array.from(new TextEncoder().encode(text), byte => String.fromCharCode(byte)).join(''))
const decode = data => new TextDecoder('utf-8', { fatal: true }).decode(Uint8Array.from(atob(data), c => c.charCodeAt(0)))
const plain = text => text.replaceAll('&quot;', '"').replaceAll('&lt;', '<').replaceAll('&gt;', '>').replaceAll('&apos;', "'").replaceAll('&amp;', '&')
const escaped = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;')
const SHOWN = { tab: '\t', br: '\n', cr: '\n', noBreakHyphen: '\u2011' }
const wordsOf = xml => xml.split('</w:p>').slice(0, -1).map(p => [...p.replace(/<w:pPr>[\s\S]*?<\/w:pPr>/g, '').matchAll(/<w:t(?: [^>]*)?>([^<]*)<|<w:(tab|br|cr|noBreakHyphen)(?: [^>]*)?\/>/g)].map(([, words, special]) => special ? SHOWN[special] : plain(words)).join('')).join('\n')

/** The comments part with the words of the comments that stand in or after a list of the document in their initials. */
export function holdComments(comments, xml) {
  const from = xml.search(LIST)
  if (from < 0) return comments
  const listed = new Set([...xml.slice(from).matchAll(/<w:commentReference\s[^>]*?w:id="([^"]*)"/g)].map(m => m[1]))
  return comments.replace(COMMENT, (all, tag, body, end) => {
    const text = wordsOf(body)
    if (!text.trim() || !listed.has(tag.match(/\sw:id="([^"]*)"/)?.[1])) return all
    const mark = MARK + encode(JSON.stringify([plain(tag.match(INITIALS)?.[1] || ''), text]))
    return tag.replace(INITIALS, '').replace(/>$/, ` w:initials="${mark}">`) + body + end
  })
}

/** The exported comments part without our marks. The editor leaves none; should it, the words of an empty comment come back here. */
export function releaseComments(comments) {
  if (!comments.includes(`w:initials="${MARK}`)) return comments
  return comments.replace(COMMENT, (all, tag, body, end) => {
    const mark = tag.match(INITIALS)?.[1]
    if (!mark?.startsWith(MARK)) return all
    const [initials, text] = JSON.parse(decode(mark.slice(MARK.length)))
    const words = wordsOf(body).trim() ? body : text.split('\n').map(line => `<w:p><w:r><w:t xml:space="preserve">${escaped(line)}</w:t></w:r></w:p>`).join('')
    return tag.replace(INITIALS, () => ` w:initials="${escaped(initials)}"`) + words + end
  })
}
