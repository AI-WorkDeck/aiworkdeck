// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Text wrapping around pictures in headers and footers (dev-board#3164): with some files Writer never finishes the
// export while the text wraps around such a picture. The editor then exports with the wrapping switched off for that
// moment and says in the title of the picture what it was (office_thread.js, unwrapHeaderPictures). Here the wrapping of
// the opened file goes back into the export.
const MARK = 'awdr:'
const PART = /^word\/(?:header|footer)\d*\.xml$/
// A shape also has a copy for old readers behind it, which says the wrapping once more.
const ANCHOR = /<wp:anchor\s[\s\S]*?<\/wp:anchor>(?:<\/w:drawing><\/mc:Choice><mc:Fallback>(?:(?!<\/mc:Fallback>)[\s\S])*<\/mc:Fallback>)?/g
const WRAP = /<wp:wrap(Square|Tight|Through)\b[^>]*?(?:\/>|>[\s\S]*?<\/wp:wrap\1>)/
const NAME = 'header wrap\0'
const nameOf = anchor => anchor.match(/<wp:docPr\s[^>]*?\bname="([^"]*)"/)?.[1] || ''
const sizeOf = anchor => anchor.match(/<wp:extent\s[^>]*>/)?.[0].match(/\bc[xy]="\d+"/g)?.sort().join(' ')
const sideOf = wrap => wrap.match(/\bwrapText="(\w+)"/)?.[1] || 'bothSides'
const kindOf = wrap => wrap.match(WRAP)[1]
const escaped = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;')

export const isHeaderPart = name => PART.test(name)

/** What a header or footer of the opened file says about its wrapped pictures, as names for the baseline. */
export function headerWraps(xml) {
  const found = []
  for (const [anchor] of xml.matchAll(ANCHOR)) {
    const wrap = anchor.match(WRAP)?.[0]
    if (wrap) found.push(NAME + JSON.stringify([nameOf(anchor), sizeOf(anchor), wrap]))
  }
  return found
}

function made(kind, side) {
  if (kind === 'Square') return `<wp:wrapSquare wrapText="${side}"/>`
  return `<wp:wrap${kind} wrapText="${side}"><wp:wrapPolygon edited="0"><wp:start x="0" y="0"/><wp:lineTo x="0" y="21600"/><wp:lineTo x="21600" y="21600"/><wp:lineTo x="21600" y="0"/><wp:lineTo x="0" y="0"/></wp:wrapPolygon></wp:wrap${kind}>`
}

/** The exported part with the wrapping back. Throws when a mark cannot be read or is left over. */
export function restoreHeaderWraps(xml, baseline) {
  if (!xml.includes(`"${MARK}`)) return xml
  const opened = [...baseline || []].filter(name => name.startsWith(NAME)).map(name => JSON.parse(name.slice(NAME.length)))
  const own = xml.replace(ANCHOR, anchor => {
    const mark = anchor.match(/\btitle="awdr:([^"]*)"/)
    if (!mark) return anchor
    const [title, kind, side, inCell] = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(Uint8Array.from(atob(mark[1]), c => c.charCodeAt(0))))
    if (!/<wp:wrapNone\s*\/>/.test(anchor)) throw Error('No place for the wrapping of a picture')
    const same = opened.filter(([name, , wrap]) => name === nameOf(anchor) && kindOf(wrap) === kind && sideOf(wrap) === side)
    // Resized or not, the outline is relative to the picture.
    const wrap = (same.find(([, size]) => size === sizeOf(anchor)) || same[0])?.[2] || made(kind, side)
    return anchor.replace(/<wp:wrapNone\s*\/>/, () => wrap).replace(/\slayoutInCell="\d"/, ` layoutInCell="${inCell}"`).replace(/<w10:wrap type="none"\/>/, `<w10:wrap type="square"${side === 'bothSides' ? '' : ` side="${side}"`}/>`).replaceAll(' ' + mark[0], () => title || !anchor.includes('<mc:Fallback>') ? ` title="${escaped(title)}"` : '')
  })
  if (own.includes(`"${MARK}`)) throw Error('A wrapping mark is left')
  return own
}

/** For the copy when a save is refused: the part without our marks, with the wrapping back unless a mark in it is broken. */
export function withoutWrapMarks(xml, baseline) {
  try { return restoreHeaderWraps(xml, baseline) } catch { return xml.replace(/\stitle="awdr:[^"]*"/g, '') }
}
