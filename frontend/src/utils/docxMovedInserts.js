// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

const CHANGE = /<(\/?)w:(ins|del|moveFrom|moveTo)(?:\s(?:[^>]*[^/>])?)?>/g
const depthOf = xml => {
  let depth = 0
  for (const [, close, alone] of xml.matchAll(/<(\/?)[\w:]+(?:\s[^>]*?)?(\/?)>/g)) depth += close ? -1 : alone ? 0 : 1
  return depth
}

/**
 * Text inserted and then moved away or deleted, with the insertion standing inside the move: <w:moveFrom><w:ins>. The
 * engine reads only the insertion then, so the text is back in the document after a save. The other way round,
 * <w:ins><w:moveFrom>, which means the same, it keeps both. What the move holds next to the insertion stays moved away.
 */
export function insertsOutside(xml) {
  if (!/<w:ins[\s>]/.test(xml) || !/<w:(?:moveFrom|del)[\s>]/.test(xml)) return xml
  const open = [], found = []
  for (const m of xml.matchAll(CHANGE)) {
    const end = m.index + m[0].length
    if (!m[1]) { open.push({ at: m.index, from: end, tag: m[0], name: m[2], inserts: [] }); continue }
    const change = open.pop(), around = open[open.length - 1]
    if (!change || change.name !== m[2]) return xml
    if (change.inserts.length) found.push({ ...change, to: m.index, end })
    if (change.name === 'ins' && (around?.name === 'moveFrom' || around?.name === 'del') && !depthOf(xml.slice(around.from, change.at))) {
      around.inserts.push({ ...change, to: m.index, end })
    }
  }
  let out = '', at = 0
  for (const { at: start, from, to, end, tag, name, inserts } of found.sort((a, b) => a.at - b.at)) {
    if (start < at) continue // in a text box of one already done
    const gone = part => part && tag + part + '</w:' + name + '>'
    out += xml.slice(at, start)
    at = from
    for (const insert of inserts) {
      out += gone(xml.slice(at, insert.at)) + insert.tag + gone(xml.slice(insert.from, insert.to)) + '</w:ins>'
      at = insert.end
    }
    out += gone(xml.slice(at, to))
    at = end
  }
  return at ? out + xml.slice(at) : xml
}
