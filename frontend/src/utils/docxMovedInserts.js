// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

const TAG = /<(\/?)([\w:.-]+)((?:[^<>"']|"[^"]*"|'[^']*')*)>/g
const gone = name => name === 'w:moveFrom' || name === 'w:del'
const came = name => name === 'w:ins' || name === 'w:moveTo'
// What may stand between the two without being part of the text.
const AROUND = new Set(['w:sdt', 'w:sdtContent', 'w:smartTag', 'w:customXml', 'w:hyperlink'])

// The elements standing next to each other in a stretch, or null when its tags do not pair up.
function elementsOf(xml) {
  const open = [], found = []
  for (const m of xml.matchAll(TAG)) {
    const end = m.index + m[0].length
    if (!m[1]) {
      const element = { at: m.index, from: end, to: end, end, tag: m[0], name: m[2] }
      if (!m[3].endsWith('/')) open.push(element)
      else if (!open.length) found.push(element)
      continue
    }
    const element = open.pop()
    if (element?.name !== m[2]) return null
    if (!open.length) found.push({ ...element, to: m.index, end })
  }
  return open.length ? null : found
}

// What a move or deletion holds, with its tag put around each stretch of text instead: inside the insertions.
function inward(xml, before, after) {
  let out = '', text = ''
  const close = () => { if (text) out += before + text + after; text = '' }
  let at = 0
  for (const child of elementsOf(xml)) {
    const whole = xml.slice(at, child.end), inner = xml.slice(child.from, child.to)
    at = child.end
    const holds = /<w:(?:ins|moveTo)[\s>]/.test(inner)
    if (came(child.name) && inner) { close(); out += child.tag + inward(inner, before, after) + '</' + child.name + '>' }
    else if (holds && gone(child.name)) { close(); out += inward(inner, before + child.tag, '</' + child.name + '>' + after) }
    else if (holds && AROUND.has(child.name)) { close(); out += child.tag + inward(inner, before, after) + '</' + child.name + '>' }
    else if (child.name === 'w:sdtPr' || child.name === 'w:sdtEndPr') { close(); out += whole }
    else text += holds ? insertsOutside(whole) : whole
  }
  close()
  return out
}

/**
 * Text inserted, or moved here, and then moved away or deleted, with the insertion standing inside the move:
 * <w:moveFrom><w:ins>. The engine reads only the insertion then, so the text is back in the document after a save. The
 * other way round, <w:ins><w:moveFrom>, which means the same, it keeps both. What the move holds next to the insertion
 * stays moved away.
 */
export function insertsOutside(xml) {
  if (!/<w:(?:ins|moveTo)[\s>]/.test(xml) || !/<w:(?:moveFrom|del)[\s>]/.test(xml)) return xml
  const open = [], found = []
  for (const m of xml.matchAll(TAG)) {
    if (!gone(m[2]) && !came(m[2]) || m[3].endsWith('/')) continue
    const end = m.index + m[0].length
    if (!m[1]) {
      open.push({ at: m.index, from: end, tag: m[0], name: m[2], holds: false })
      if (came(m[2])) for (const change of open) change.holds ||= gone(change.name)
      continue
    }
    const change = open.pop()
    if (change?.name !== m[2]) return xml
    if (change.holds && !open.some(({ holds }) => holds)) found.push({ ...change, to: m.index, end })
  }
  if (!found.length || open.length || !elementsOf(xml)) return xml
  let out = '', at = 0
  for (const { at: start, from, to, end, tag, name } of found) {
    out += xml.slice(at, start) + inward(xml.slice(from, to), tag, '</' + name + '>')
    at = end
  }
  return out + xml.slice(at)
}
