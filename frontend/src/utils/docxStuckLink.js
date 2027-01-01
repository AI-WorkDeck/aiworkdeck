// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import JSZip from 'jszip'

// Which link keeps a Word file from being saved (dev-board#3118). A link that opens
// with a field straight before a note mark, inline picture or formula: Writer finishes
// the field only after that run and writes the run again with every following one.
// Undoing does not help there; one space after the field does, as it gives the save
// check plain characters to put back behind the field.
// What Writer writes again with every following run, as the next run.
export const REPEATED = /(?:<w:(?:ins|del|bookmarkStart|bookmarkEnd|commentRangeStart|commentRangeEnd)\s[^>]*>|<\/w:(?:ins|del)>|<w:r\/>)*(?:<m:oMath[\s>]|<w:r>(?:<w:rPr>(?:(?!<\/w:rPr>)[\s\S])*<\/w:rPr>)?(?:<w:(?:footnoteReference|endnoteReference)[\s/>]|<w:drawing><wp:inline[\s>]))/y
export function stuckLink(xml) {
  const starts = /<w:hyperlink(?:\s[^>]*)?>(?:<w:(?:ins|del|bookmarkStart|bookmarkEnd|commentRangeStart|commentRangeEnd)\s[^>]*>)*<w:r>(?:<w:rPr>(?:(?!<\/w:rPr>)[\s\S])*<\/w:rPr>)?<w:fldChar w:fldCharType="begin"/g
  const shown = (part, texts = /<w:t(?:\s[^>]*)?>[^<]*/g) => (part.match(texts) || []).map(text => text.slice(text.indexOf('>') + 1)).join('')
    .replaceAll('&lt;', '<').replaceAll('&gt;', '>').replaceAll('&quot;', '"').replaceAll('&amp;', '&')
  const cut = text => { const all = Array.from(text.trim()); return all.length > 20 ? all.slice(0, 20).join('') + '…' : all.join('') }
  for (let match; (match = starts.exec(xml));) {
    const close = xml.indexOf('</w:hyperlink>', starts.lastIndex), inside = xml.slice(starts.lastIndex, close)
    if (close < 0) continue
    let next = inside.slice(inside.indexOf('</w:r>') + 6)
    // Floating pictures finish the field; what is written again then follows its end.
    if (/^<w:r>(?:<w:drawing><wp:anchor|<mc:AlternateContent)[\s>]/.test(next)) next = next.slice(next.indexOf('w:fldCharType="end"')).replace(/^[\s\S]*?<\/w:r>/, '')
    REPEATED.lastIndex = 0
    if (!REPEATED.test(next)) continue
    const from = Math.max(xml.lastIndexOf('<w:p>', match.index), xml.lastIndexOf('<w:p ', match.index)), to = xml.indexOf('</w:p>', close)
    return { paragraph: cut(shown(xml.slice(Math.max(from, 0), to < 0 ? close : to))), link: cut(shown(inside) || shown(inside, /<w:delText(?:\s[^>]*)?>[^<]*/g)) }
  }
  return null
}

/** { paragraph, link } for the message, or undefined. Only called for a save that is refused anyway. */
export async function findStuckLink(bytes) {
  try {
    const zip = await JSZip.loadAsync(bytes)
    for (const entry of zip.file(/^word\/(?:document|footnotes|endnotes|comments|header\d*|footer\d*)\.xml$/)) {
      const link = stuckLink(await entry.async('string'))
      if (link) return link
    }
  } catch { /* the general message then */ }
}
