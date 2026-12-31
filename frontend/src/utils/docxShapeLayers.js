// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Whether what floats in a Word file (text boxes, pictures, drawings) lies in front of the text or behind it. The
// engine writes everything that floats in a header or footer, and old groups in the body, as behind: the shading of a
// table then covers it. utils/docxEngineShape.js asks this of the file, of what opening alone made of it, and of each
// save; only what opening put behind is brought back, never what somebody has sent there.

const attr = (tag, name) => tag.match(new RegExp('\\s' + name + '="([^"]*)"'))?.[1]
/** End of the element starting at `at`; the end of the text when its end is missing. */
function elementEnd(xml, at, name) {
  const tags = new RegExp('<(/?)' + name + '(?=[\\s/>])[^>]*>', 'g')
  tags.lastIndex = at
  let depth = 0, m
  while ((m = tags.exec(xml))) {
    if (m[1]) depth--
    else if (!m[0].endsWith('/>')) depth++
    if (depth <= 0) return tags.lastIndex
  }
  return xml.length
}
// Without digits: page numbers and dates are written as they stand at the time.
const wordsOf = xml => [...xml.matchAll(/<w:t(?:\s[^>]*)?>([^<]*)<\/w:t>/g)].map(m => m[1]).join('').replace(/[\s\d]+/g, '')
const POINTS = { in: 72, mm: 72 / 25.4, cm: 72 / 2.54, pc: 12, px: 0.75 }
const measure = (style, side) => { const m = style.match(new RegExp('(?:^|;)\\s*' + side + ':\\s*([\\d.]+)([a-z]*)')); return m ? m[1] * (POINTS[m[2]] || 1) : 0 }

/** What floats in one part: { at, end: of its tag, body, name, words, wide, high (points), behind }. */
export function layersOf(xml, body) {
  const found = [], starts = /<(mc:Fallback|wp:anchor|w:pict|w:object)(?=[\s>])[^>]*>/g
  for (let m; (m = starts.exec(xml));) {
    if (m[1] === 'mc:Fallback') { starts.lastIndex = elementEnd(xml, m.index, m[1]); continue }
    const inner = xml.slice(m.index, elementEnd(xml, m.index, m[1])), base = { body, words: wordsOf(inner.replace(/<mc:Fallback(?=[\s>])[^]*?<\/mc:Fallback>/g, '')) }
    if (m[1] === 'wp:anchor') {
      const extent = inner.match(/<wp:extent\s[^>]*>/)?.[0] || ''
      found.push({ ...base, at: m.index, end: starts.lastIndex, name: attr(inner.match(/<wp:docPr\s[^>]*>/)?.[0] || '', 'name') || '',
        wide: attr(extent, 'cx') / 12700 || 0, high: attr(extent, 'cy') / 12700 || 0, behind: /\sbehindDoc="(?:1|true|on)"/.test(m[0]) })
      continue
    }
    const shape = inner.match(/<v:(?:group|shape|rect|roundrect|oval|line|polyline|arc|curve|image)\s[^>]*>/), style = shape && attr(shape[0], 'style') || ''
    if (!/position:\s*absolute/.test(style)) continue
    const at = m.index + shape.index
    found.push({ ...base, at, end: at + shape[0].length, name: attr(shape[0], 'id') || '', wide: measure(style, 'width'), high: measure(style, 'height'), behind: /z-index:\s*-\d/.test(style) })
  }
  return found
}

const sized = (a, b) => Math.abs(a.wide - b.wide) <= 3 && Math.abs(a.high - b.high) <= 3
/**
 * What lies behind the text once the file is opened; `stays` for what did so in the file, or cannot be told. Where the
 * file has nothing behind the text, opening put it all there; elsewhere each is found by its words and size.
 */
export function sentBehind(original, opened) {
  const all = opened.filter(o => o.behind).map(o => {
    const were = original.filter(f => f.body === o.body), named = were.filter(f => f.words === o.words), same = named.filter(f => sized(f, o))
    const from = !were.some(f => f.behind) ? were : same.length || !o.words ? same : named
    return { ...o, stays: !from.length || from.some(f => f.behind) }
  })
  return all.some(o => !o.stays) ? all : []
}
/** The one of `sent` that a layer of a save is, though its words, its size or its name may have been changed since. */
function originOf(layer, sent) {
  let best = null, most = 2
  for (const s of sent) {
    if (s.body !== layer.body) continue
    const alike = (s.words === layer.words) * 2 + sized(s, layer) * 2 + (!!s.name && s.name === layer.name)
    if (alike > most || (alike === most && best && s.stays)) { best = s; most = alike }
  }
  return best
}
/** Those of `layers` a save has behind the text through opening alone. */
export const stillBehind = (layers, sent) => layers.filter(l => { const from = l.behind && originOf(l, sent); return from && !from.stays })
/** What a save has in front already is somebody's from then on: later saves leave it where it is. */
export function leaveBroughtForward(layers, sent) {
  const behind = new Set(layers.filter(l => l.behind).map(l => originOf(l, sent)))
  for (const l of layers) { const from = !l.behind && originOf(l, sent); if (from && !behind.has(from)) from.stays = true }
}
/** One part with those in front of the text again. */
export function bringForward(xml, body, sent) {
  for (const { at, end } of stillBehind(layersOf(xml, body), sent).reverse()) {
    xml = xml.slice(0, at) + xml.slice(at, end).replace(/(\sbehindDoc=)"[^"]*"/, '$1"0"').replace(/(z-index:\s*)-(?=\d)/, '$1') + xml.slice(end)
  }
  return xml
}
