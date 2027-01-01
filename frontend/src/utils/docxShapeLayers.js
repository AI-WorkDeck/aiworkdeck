// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Whether what floats in a Word file (text boxes, pictures, drawings) lies in front of the text or behind it. The
// engine writes everything that floats in a header or footer, and old groups in the body, as behind: the shading of a
// table then covers it. utils/docxEngineShape.js asks this of the file, of what opening alone made of it, and of each
// save; only what opening put behind is brought back, never what somebody has sent there. Headers and footers are
// compared section by section, and one that cannot be told from another is left where it is.
import { ATTRIBUTES, attr } from './docxShapeLines.js'

const POINTS = { in: 72, mm: 72 / 25.4, cm: 72 / 2.54, pc: 12, px: 0.75 }
const measure = (style, side) => { const m = style.match(new RegExp('(?:^|;)\\s*' + side + ':\\s*([\\d.]+)([a-z]*)')); return m ? m[1] * (POINTS[m[2]] || 1) || 0 : 0 }
const TOKENS = '<(/?)(mc:Fallback|wp:anchor|w:pict|w:object|wp:extent|wp:docPr|v:(?:group|shape|rect|roundrect|oval|line|polyline|arc|curve|image))(?=[\\s/>])' + ATTRIBUTES + '>|<w:t(?:\\s[^<>]*)?>([^<]*)'

/** What floats in one part: { at, end: of its tag, name, words, wide, high (points), behind }. Read once, from start to end. */
export function layersOf(xml) {
  const found = [], open = []
  let words = '', fallback = 0
  const close = layer => { layer.words = words.slice(layer.from); if (layer.at >= 0) found.push(layer) }
  for (const m of xml.matchAll(new RegExp(TOKENS, 'g'))) {
    const [tag, ending, kind, text] = m, top = open[open.length - 1]
    if (kind === 'mc:Fallback') { if (!tag.endsWith('/>')) fallback = Math.max(0, fallback + (ending ? -1 : 1)); continue }
    if (fallback) continue
    // Without digits: page numbers and dates are written as they stand at the time.
    if (!kind) { words += text.replace(/[\s\d]+/g, ''); continue }
    if (/^w(?:p:anchor|:pict|:object)$/.test(kind)) {
      if (ending) { const last = open.findLastIndex(layer => layer.kind === kind); if (last >= 0) open.splice(last).reverse().forEach(close) }
      else if (!tag.endsWith('/>')) open.push({ kind, at: kind === 'wp:anchor' ? m.index : -1, end: m.index + tag.length, from: words.length, name: '', wide: 0, high: 0, behind: /\sbehindDoc="(?:1|true|on)"/.test(tag) })
    } else if (ending || !top) continue
    else if (top.kind === 'wp:anchor') {
      if (kind === 'wp:extent' && !top.sized) Object.assign(top, { sized: true, wide: attr(tag, 'cx') / 12700 || 0, high: attr(tag, 'cy') / 12700 || 0 })
      if (kind === 'wp:docPr' && !top.named) Object.assign(top, { named: true, name: attr(tag, 'name') || '' })
    } else if (kind.startsWith('v:') && !top.sized) {
      const style = attr(tag, 'style') || ''
      Object.assign(top, { sized: true, name: attr(tag, 'id') || '', wide: measure(style, 'width'), high: measure(style, 'height'), behind: /z-index:\s*-\d/.test(style) })
      if (/position:\s*absolute/.test(style)) Object.assign(top, { at: m.index, end: m.index + tag.length })
    }
  }
  open.reverse().forEach(close)
  return found.sort((a, b) => a.at - b.at)
}

/** Where the headers and footers of a file stand: { count: of sections, at: relationship id -> Set of "header 0 default" }; a section without one has that of the one before. */
export function placesOf(document) {
  const at = new Map(), held = {}
  let count = 0, old = 0
  for (const m of document.matchAll(/<(\/?)w:(sectPrChange|sectPr|headerReference|footerReference)(?=[\s/>])[^<>]*>/g)) {
    const empty = m[0].endsWith('/>')
    if (m[2] === 'sectPrChange') { if (!empty) old = Math.max(0, old + (m[1] ? -1 : 1)) }
    else if (old) continue
    else if (m[2] !== 'sectPr') held[m[2].slice(0, 6) + ' ' + (attr(m[0], 'w:type') || 'default')] = attr(m[0], 'r:id')
    else if (m[1] || empty) {
      for (const [place, id] of Object.entries(held)) at.set(id, (at.get(id) || new Set()).add(place.replace(' ', ` ${count} `)))
      count++
    }
  }
  return { count, at }
}

/** The parts of `file` that stand where `part` of `now` does; where that cannot be told, all of its kind. Both files: { count, parts: [{ name, kind, places, layers }] }. */
function standingAt(part, now, file) {
  const same = file.parts.filter(p => p.kind === part.kind)
  if (part.kind === 'body') return same
  if (part.places.size && now.count === file.count) {
    const found = new Set([...part.places].flatMap(place => {
      const own = same.filter(p => p.places.has(place))
      return own.length ? own : same.filter(p => p.places.has(place.replace(/\S+$/, 'default')))
    }))
    if (found.size) return [...found]
  }
  const named = !part.places.size && same.filter(p => !p.places.size && p.name === part.name)
  return named?.length ? named : same
}

const sized = (a, b) => Math.abs(a.wide - b.wide) <= 3 && Math.abs(a.high - b.high) <= 3
function cameFrom(layer, were) {
  if (!were.some(f => f.behind)) return were
  const named = were.filter(f => f.words === layer.words), same = named.filter(f => sized(f, layer))
  return same.length || !layer.words ? same : named
}
/**
 * What opening made of the file, with `stays` for what lay behind the text in the file too, or cannot be told; null when
 * opening put nothing there. Where the file has nothing behind the text in that place, opening put it all there;
 * elsewhere each is found by its words and size. The engine gives a section a header for first or even pages that is
 * the usual one again: what such a header did not hold is looked for in the usual one.
 */
export function sentBehind(file, opened) {
  let sent = false
  for (const part of opened.parts) {
    if (!part.layers.some(l => l.behind)) continue
    const usual = { ...part, places: new Set([...part.places].map(place => place.replace(/\S+$/, 'default'))) }
    const own = standingAt(part, opened, file).flatMap(p => p.layers), others = standingAt(usual, opened, file).flatMap(p => p.layers)
    for (const layer of part.layers.filter(l => l.behind)) {
      const found = cameFrom(layer, own), from = found.length ? found : cameFrom(layer, others)
      layer.stays = !from.length || from.some(f => f.behind)
      sent ||= !layer.stays
    }
  }
  return sent ? opened : null
}

const grouped = (list, key) => { const map = new Map(); for (const item of list) { const k = key(item); map.has(k) ? map.get(k).push(item) : map.set(k, [item]) } return map }
// A picture that came out another size is still itself; one many times as large is another that took its name.
const resized = (a, b) => [[a.wide, b.wide], [a.high, b.high]].every(([x, y]) => Math.max(x, y) <= 3 * Math.max(1, Math.min(x, y)))
/**
 * Compares the layers of one part of a save with those opening left there. Each is found by its name, words and size; one
 * changed since, by its name, when nothing else goes by it. Adds to `seen` what is still there, to `front` what
 * somebody has brought forward, to `lifts` layer -> what it was, and to `stay` the layers that are left behind the text.
 */
function compare(layers, known, { seen, front, lifts, stay }) {
  const judge = (now, were) => {
    were.forEach(w => seen.add(w))
    const inFront = now.filter(l => !l.behind).length, before = were.filter(w => !w.behind).length, more = now.length > were.length
    const lift = !more && inFront >= before && !were.some(w => w.stays)
    if (inFront > before && (more || inFront === now.length)) were.forEach(w => front.add(w))
    for (const l of now) if (l.behind) { if (lift) lifts.set(l, [...lifts.get(l) || [], ...were]); else stay.add(l) }
  }
  const key = l => l.name + '\n' + l.words, groups = new Map(), rest = [], spare = []
  for (const w of known) {
    const list = groups.get(key(w)) || groups.set(key(w), []).get(key(w)), group = list.find(g => sized(g.were[0], w))
    if (group) group.were.push(w); else list.push({ were: [w], now: [] })
  }
  for (const l of layers) { const group = groups.get(key(l))?.find(g => sized(g.were[0], l)); if (group) group.now.push(l); else rest.push(l) }
  for (const { now, were } of [...groups.values()].flat()) { if (now.length) judge(now, were); else spare.push(...were) }
  const left = grouped(spare, w => w.name)
  for (const [name, now] of grouped(rest, l => l.name)) {
    const were = left.get(name) || []
    if (now.length > were.length) { were.forEach(w => seen.add(w)); continue }
    for (const l of now) {
      const alike = were.filter(w => l.words ? w.words === l.words : name && !w.words && sized(w, l)), from = alike.length || !name ? alike : were.filter(w => sized(w, l) || resized(w, l))
      if (from.length) judge([l], from.every(w => w.behind && !w.stays) || from.length === 1 ? from : from.map(w => ({ ...w, stays: true })))
    }
  }
}
/**
 * The layers of a save that are behind the text through opening alone: part name -> its layers. `opened`, from
 * sentBehind, remembers what somebody has brought forward or deleted: later saves leave that where it is.
 */
export function stillBehind(now, opened) {
  const found = { seen: new Set(), front: new Set(), lifts: new Map(), stay: new Set() }, parts = new Map(), kept = new Set()
  for (const part of now.parts) {
    for (const from of standingAt(part, now, opened)) compare(part.layers, from.layers, found)
    const layers = part.layers.filter(l => found.lifts.has(l) && !found.stay.has(l))
    layers.forEach(l => found.lifts.get(l).forEach(w => kept.add(w)))
    if (layers.length) parts.set(part.name, layers)
  }
  for (const w of opened.parts.flatMap(p => p.layers)) if (w.behind && !kept.has(w) && (found.front.has(w) || !found.seen.has(w))) w.stays = true
  return parts
}
/** One part with those in front of the text again. */
export function bringForward(xml, layers) {
  let out = '', from = 0
  for (const { at, end } of layers) {
    out += xml.slice(from, at) + xml.slice(at, end).replace(/(\sbehindDoc=)"[^"]*"/, '$1"0"').replace(/(z-index:\s*)-(?=\d)/, '$1')
    from = end
  }
  return out + xml.slice(from)
}
