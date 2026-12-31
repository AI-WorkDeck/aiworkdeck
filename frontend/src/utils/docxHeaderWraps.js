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
// What somebody wrote themselves may start like a mark.
const WRITTEN = 'header words\0'
const nameOf = anchor => anchor.match(/<wp:docPr\s[^>]*?\bname="([^"]*)"/)?.[1] || ''
const sizeOf = anchor => anchor.match(/<wp:extent\s[^>]*>/)?.[0].match(/\bc[xy]="\d+"/g)?.sort().join(' ')
const sideOf = wrap => wrap.match(/\bwrapText="(\w+)"/)?.[1] || 'bothSides'
const kindOf = wrap => wrap.match(WRAP)[1]
const escaped = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;')

export const isHeaderPart = name => PART.test(name)

/** What a header or footer of the opened file says about its wrapped pictures, as names for the baseline. */
export function headerWraps(xml) {
  const found = [...xml.matchAll(/"(awdr:[^"]*)"/g)].map(([, text]) => WRITTEN + text)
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

/** What our mark says, or null when it is none of ours. */
function readMark(text) {
  try {
    const said = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(Uint8Array.from(atob(text.slice(MARK.length)), c => c.charCodeAt(0))))
    const [title, kind, side, inCell] = said
    return said.length === 4 && typeof title === 'string' && /^(Square|Tight|Through)$/.test(kind) && /^(bothSides|largest|left|right)$/.test(side) && (inCell === 0 || inCell === 1) ? said : null
  } catch { return null }
}

/** The part with every picture put back that can be, and the texts in it that only look like a mark. */
function putBack(xml, baseline) {
  const names = [...baseline || []], written = new Set(names.filter(name => name.startsWith(WRITTEN)).map(name => name.slice(WRITTEN.length)))
  const opened = names.filter(name => name.startsWith(NAME)).map(name => JSON.parse(name.slice(NAME.length)))
  const own = xml.replace(ANCHOR, anchor => {
    const mark = anchor.match(/ title="(awdr:[^"]*)"/), said = mark && !written.has(mark[1]) && readMark(mark[1])
    if (!said || !/<wp:wrapNone\s*\/>/.test(anchor)) return anchor
    const [title, kind, side, inCell] = said
    written.add(escaped(title))
    const same = opened.filter(([name, , wrap]) => name === nameOf(anchor) && kindOf(wrap) === kind && sideOf(wrap) === side)
    // Resized or not, the outline is relative to the picture.
    const wrap = (same.find(([, size]) => size === sizeOf(anchor)) || same[0])?.[2] || made(kind, side)
    return anchor.replace(/<wp:wrapNone\s*\/>/, () => wrap).replace(/\slayoutInCell="\d"/, ` layoutInCell="${inCell}"`).replace(/<w10:wrap type="none"\/>/, `<w10:wrap type="square"${side === 'bothSides' ? '' : ` side="${side}"`}/>`).replaceAll(mark[0], () => title || !anchor.includes('<mc:Fallback>') ? ` title="${escaped(title)}"` : '')
  })
  return { own, written }
}

/** The exported part with the wrapping back. Throws when a mark cannot be read or is left over. */
export function restoreHeaderWraps(xml, baseline) {
  if (!xml.includes(`"${MARK}`)) return xml
  const { own, written } = putBack(xml, baseline)
  for (const [, text] of own.matchAll(/"(awdr:[^"]*)"/g)) if (!written.has(text)) throw Error('A wrapping mark is left')
  return own
}

/** For the copy when a save is refused: each picture by itself, its title back even where the wrapping has no place. */
export function withoutWrapMarks(xml, baseline) {
  if (!xml.includes(`"${MARK}`)) return xml
  const { own, written } = putBack(xml, baseline)
  return own.replace(/ title="(awdr:[^"]*)"/g, (all, text) => {
    const said = !written.has(text) && readMark(text)
    return !said ? all : said[0] ? ` title="${escaped(said[0])}"` : ''
  })
}
