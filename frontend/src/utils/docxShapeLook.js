// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// What a reader sees of the text boxes in a Word file: whether a picture lies over one, which way its gradient runs,
// and which words are WordArt. The engine writes some of them otherwise, so words end up under a picture, white on
// white, or as plain text too large for its box. utils/docxEngineShape.js asks this of the file, of what the engine
// made of it on opening, and of each save; only what opening alone changed counts, never what somebody has edited.

const attr = (tag, name) => tag.match(new RegExp('\\s' + name + '="([^"]*)"'))?.[1]
const WHOLE = /<(mc:AlternateContent|w:drawing|w:pict|w:object)(?=[\s>])/g
const modulo = (n, of) => ((n % of) + of) % of

/** End of the element starting at `at`; -1 when its end is missing. */
function elementEnd(xml, at, name) {
  const tags = new RegExp('<(/?)' + name + '(?=[\\s/>])[^>]*>', 'g')
  tags.lastIndex = at
  let depth = 0, m
  while ((m = tags.exec(xml))) {
    if (m[1]) depth--
    else if (!m[0].endsWith('/>')) depth++
    if (depth <= 0) return tags.lastIndex
  }
  return -1
}
const wordsOf = xml => [...xml.matchAll(/<w:t(?:\s[^>]*)?>([^<]*)<\/w:t>/g)].map(m => m[1]).join('').replace(/\s+/g, '')

/** Degrees a fill is turned with its shape; NaN for a mirrored shape, whose fill is not judged. */
const turned = (rotation, mirrored) => mirrored ? NaN : rotation || 0
/** Direction of a gradient in degrees, as DrawingML counts them; of one that is the same from both ends only 0-179. */
function drawnGradient(xml) {
  const own = xml.split(/<a:ln[\s>]/)[0], fill = own.match(/<a:gradFill(?=[\s>])[^]*?<\/a:gradFill>/)?.[0], angle = fill && attr(fill.match(/<a:lin\s[^>]*>/)?.[0] || '', 'ang')
  if (angle === undefined) return null
  const stops = [...fill.matchAll(/<a:gs\s[^>]*pos="(\d+)"[^>]*>([^]*?)<\/a:gs>/g)].map(m => [+m[1], m[2]])
  const same = stops.every(([at, colour]) => stops.some(([other, its]) => Math.abs(at + other - 100000) < 1500 && its === colour))
  const frame = own.match(/<a:xfrm(?=[\s>])[^>]*>/)?.[0] || '', still = /\srotWithShape="(?:0|false)"/.test(fill)
  return gradient(angle / 60000 + turned(still ? 0 : attr(frame, 'rot') / 60000, /\sflip[HV]="(?:1|true)"/.test(frame)), same, fill)
}
/** The same for VML. Word runs a gradient with a negative angle the other way round, and one without a focus from its far end. */
function vmlGradient(xml) {
  const fill = [...xml.matchAll(/<v:fill\s[^>]*>/g)].map(m => m[0]).find(tag => attr(tag, 'type') === 'gradient')
  if (!fill) return null
  const focus = attr(fill, 'focus') || '0', share = focus.endsWith('f') ? parseFloat(focus) / 65536 : focus.endsWith('%') ? parseFloat(focus) / 100 : +focus
  const angle = parseFloat(attr(fill, 'angle')) || 0, rotation = xml.match(/rotation:\s*(-?[\d.]+)(fd)?/) || []
  const own = (share >= 0.75 ? 90 : 270) - angle + (angle < 0 ? 180 : 0)
  return gradient(own + turned(/\srotate="(?:t|true)"/.test(fill) ? rotation[1] / (rotation[2] ? 65536 : 1) : 0, /[";]\s*flip:/.test(xml)), share >= 0.25 && share < 0.75 || share < 0, fill)
}
const gradient = (angle, same, fill) => Number.isNaN(angle) ? null : { angle: modulo(angle, same ? 180 : 360), same, fill }

/** One drawing: null when it is neither a text box nor a picture. */
function readShape(xml) {
  const own = xml.startsWith('<mc:') ? xml.match(/<mc:Choice(?=[\s>])[^]*?(?=<mc:Fallback(?=[\s>])|<\/mc:AlternateContent>$)/)?.[0] || xml : xml
  const box = own.includes('<w:txbxContent')
  const anchor = own.match(/<wp:(anchor|inline)(?=[\s>])[^>]*>/), style = attr(own.match(/<v:(?!shapetype|formulas|f |path|stroke|fill)[a-z]+\s[^>]*style="[^>]*>/)?.[0] || '', 'style') || ''
  const floating = anchor ? anchor[1] === 'anchor' : /position:\s*absolute/.test(style)
  const height = anchor ? +attr(anchor[0], 'relativeHeight') || 0 : +style.match(/z-index:\s*(-?\d+)/)?.[1] || 0
  const behind = floating && (anchor ? /\sbehindDoc="(?:1|true|on)"/.test(anchor[0]) : height < 0)
  if (!box && !/<pic:pic[\s>]|<v:imagedata\s|<c:chart\s|<w:object[\s>]/.test(own)) return null
  const gradients = !box ? [] : [...own.matchAll(anchor ? /<wps:wsp(?=[\s>])[^]*?<\/wps:wsp>/g : /<v:(shape|rect|roundrect|oval)(?=\s)[^]*?<\/v:\1>/g)].map(m => m[0])
    .filter(shape => shape.includes('<w:txbxContent')).map(shape => anchor ? drawnGradient(shape.split(/<wps:txbx[\s>]/)[0]) : vmlGradient(shape.split(/<w:txbxContent/)[0]))
  return { box, floating, words: box ? wordsOf(own) : '', layer: !floating ? 1 : behind ? 0 : 2, height, gradients }
}

const NAMED = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" }
const plain = text => text.replace(/&(?:#(\d+)|#x([\da-f]+)|(\w+));/gi, (all, dec, hex, name) => dec || hex ? String.fromCodePoint(dec || parseInt(hex, 16)) : NAMED[name] ?? all).replace(/\s+/g, '')
/** The words of the WordArt in one part, as each is shown: bent or stretched to its shape. */
function artOf(xml) {
  const shown = xml.replace(/<mc:Fallback(?=[\s>])[^]*?<\/mc:Fallback>/g, '')
  const old = [...shown.matchAll(/<v:textpath\s[^>]*>/g)].map(m => m[0]).filter(tag => !/\son="(?:f|false)"/.test(tag)).map(tag => plain(attr(tag, 'string') || ''))
  const drawn = [...shown.matchAll(/<wps:wsp(?=[\s>])[^]*?<\/wps:wsp>/g)].map(m => m[0]).filter(shape => /<a:prstTxWarp\s[^>]*prst="(?!textNoShape")/.test(shape)).map(shape => plain(wordsOf(shape)))
  return [...old, ...drawn].filter(Boolean)
}

/** The text boxes of one part, each with whether a picture lies over it and a key it is found again by; and its WordArt. */
export function boxesOf(xml, body) {
  const art = /<v:textpath\s|<a:prstTxWarp\s/.test(xml) ? artOf(xml).map(words => ({ art: words, body })) : []
  return xml.includes('<w:txbxContent') ? [...art, ...textBoxes(xml, body)] : art
}
function textBoxes(xml, body) {
  const shapes = [], seen = new Map()
  for (let m, starts = new RegExp(WHOLE); (m = starts.exec(xml));) {
    const end = elementEnd(xml, m.index, m[1])
    if (end < 0) return []
    const shape = readShape(xml.slice(m.index, end))
    if (shape) shapes.push({ ...shape, at: m.index })
    starts.lastIndex = end
  }
  const pictures = shapes.filter(s => !s.box), part = body ? '' : wordsOf(xml).replace(/\d/g, '')
  return shapes.filter(s => s.box).map(b => {
    // The engine writes a header again for every section, so a box is known by its words, or by those of its header.
    const name = [body, b.words.replace(/\d/g, '') || '/' + part].join('|'), count = (seen.get(name) || 0) + 1
    seen.set(name, count)
    const covered = !!b.words && b.floating && pictures.some(p => p.layer > b.layer || (p.layer === b.layer && p.height > b.height))
    return { key: name + '|' + count, name, at: b.at, body, words: b.words, front: b.layer === 2, covered, pictured: !!b.words && b.floating && pictures.length > 0, gradients: b.gradients }
  })
}
/** Whether a file has boxes that can go wrong at all. */
export const worthWatching = boxes => boxes.some(b => b.art || b.pictured || b.gradients.some(Boolean))

const sameWay = (a, b) => { const of = a.same || b.same ? 180 : 360, off = modulo(a.angle - b.angle, of); return Math.min(off, of - off) <= 1 }
const turnedGradients = (from, to) => from.gradients.length !== to.gradients.length ? [] : to.gradients.filter((g, i) => g && from.gradients[i] && !sameWay(from.gradients[i], g)).map(g => g.fill)

const count = (looks, art, body) => looks.filter(b => b.art === art && b.body === body).length
const inBox = (looks, art, body) => looks.some(b => b.words && b.body === body && plain(b.words).includes(art))
/**
 * WordArt that opening alone made something else of. In a header only when its words are now in a plain box: headers
 * no page shows, the engine leaves out.
 */
function turnedArt(original, opened) {
  return [...new Map(original.filter(b => b.art).map(b => [b.body + b.art, b])).values()].flatMap(({ art, body }) => {
    const left = count(opened, art, body), boxed = inBox(opened, art, body)
    return (body ? left < count(original, art, body) : !left && boxed) ? [{ art, body, left, boxed }] : []
  })
}

/** What opening alone changed: `opened` is the file as the engine writes it before anyone edits it. */
export function turnedBoxes(original, opened) {
  const known = original.reduce((m, b) => b.art ? m : m.set(b.key, [...(m.get(b.key) || []), b]), new Map())
  return [...turnedArt(original, opened), ...opened.flatMap(b => {
    const from = known.get(b.key)
    if (b.art || !from) return []
    const covered = from.every(f => f.covered !== b.covered), fills = from.map(f => turnedGradients(f, b)).sort((x, y) => x.length - y.length)[0]
    return covered || fills.length ? [{ key: b.key, body: b.body, covered: covered ? b.covered : null, lift: b.covered && !b.front && from.every(f => f.front && !f.covered), fills }] : []
  })]
}
/** Whether `words` are `art` with a part of it rewritten: they begin and end alike for a third of it or more. */
function rewordedFrom(art, words) {
  const most = Math.min(art.length, words.length)
  let start = 0, end = 0
  while (start < most && art[start] === words[start]) start++
  while (end < most - start && art.at(-1 - end) === words.at(-1 - end)) end++
  return (start + end) * 3 >= art.length
}
/** Whether a save still has one of them that way. A box somebody has since put right, deleted, or given another fill, is theirs. */
export function stillTurned(turned, opened, saved) {
  const boxes = looks => looks.filter(b => !b.art), before = new Set(boxes(opened).map(b => b.key)), now = new Set(boxes(saved).map(b => b.key))
  return turned.some(t => t.art
    ? count(saved, t.art, t.body) <= t.left && (!t.boxed || inBox(saved, t.art, t.body) || boxes(saved).some(b => b.body === t.body && !before.has(b.key) && rewordedFrom(t.art, plain(b.words))))
    : boxes(saved).some(b => b.body === t.body && (b.key === t.key || (!now.has(t.key) && !before.has(b.key))) &&
      ((t.covered !== null && b.covered === t.covered && b.pictured) || b.gradients.some(g => g && t.fills.includes(g.fill)))))
}

// ---- put right, so that a save shows them as the file did

const FALLBACK_OR = what => new RegExp('<mc:Fallback(?=[\\s>])[^]*?</mc:Fallback>|' + what, 'g')
/** Negative angles of VML gradients, which the engine reads the other way round, as the positive ones that mean the same. */
export function positiveGradients(xml) {
  if (!/<v:fill\s[^>]*angle="-/.test(xml)) return xml
  return xml.replace(FALLBACK_OR('<v:fill\\s[^>]*>'), tag => !tag.startsWith('<v:') || attr(tag, 'type') !== 'gradient' ? tag
    : tag.replace(/\sangle="(-[\d.]+)"/, (all, angle) => +angle < 0 ? ` angle="${modulo(+angle + 180, 360)}"` : all))
}

/**
 * The body with the boxes that opening put behind the text back in front of it; each is found by its words. One that a
 * save has in front already is somebody's from then on: later saves leave it where it is.
 */
export function liftBoxes(xml, turned, opened) {
  const all = textBoxes(xml, true), named = (boxes, name) => boxes.filter(b => b.body && b.name === name).length
  for (const b of all.reverse()) {
    const from = turned.find(t => t.lift && t.key === b.key)
    if (!from || named(all, b.name) !== named(opened, b.name)) continue
    if (b.front) Object.assign(from, { lift: false, covered: null })
    else xml = xml.slice(0, b.at) + xml.slice(b.at).replace(/(<wp:anchor\s(?:[^>]*\s)?behindDoc=)"[^"]*"/, '$1"0"')
  }
  return xml
}

const TEXT_SHAPE = '<wps:wsp(?=[\\s>])[^]*?</wps:wsp>', BODY = /<wps:bodyPr(?=[\s/>])[^>]*>/
const warpOf = shape => shape.match(/<a:prstTxWarp\s[^>]*?(?:\/>|>[^]*?<\/a:prstTxWarp>)/)?.[0] || ''
const straight = warp => !warp || warp.includes('prst="textNoShape"')
/** Bent words of shapes (DrawingML) -> how they are bent. Words that also stand in a straight shape, or bent in two ways, are left out. */
export function bendsOf(xml, bends = new Map()) {
  if (!xml.includes('<a:prstTxWarp')) return bends
  for (const [shape] of xml.matchAll(FALLBACK_OR(TEXT_SHAPE))) {
    const words = shape.startsWith('<wps') && plain(wordsOf(shape))
    if (!words) continue
    const warp = warpOf(shape), bend = straight(warp) ? null : { warp, wrap: attr(shape.match(BODY)?.[0] || '', 'wrap') }
    bends.set(words, bends.has(words) && bends.get(words)?.warp !== warp ? null : bend)
  }
  return bends
}
/** Bends them again where the engine wrote them straight; in a group it always does. */
export function bendAgain(xml, bends) {
  return xml.replace(FALLBACK_OR(TEXT_SHAPE), shape => {
    const bend = shape.startsWith('<wps') && straight(warpOf(shape)) && bends.get(plain(wordsOf(shape)))
    if (!bend) return shape
    return shape.replace(/<a:prstTxWarp\s[^>]*?(?:\/>|>[^]*?<\/a:prstTxWarp>)/, '').replace(BODY, tag => {
      const open = tag.replace(/\s(?:wrap|fromWordArt)="[^"]*"|\s*\/?>$/g, '') + (bend.wrap ? ` wrap="${bend.wrap}"` : '') + ' fromWordArt="1">'
      return open + bend.warp + (tag.endsWith('/>') ? '</wps:bodyPr>' : '')
    })
  })
}

/** XML without its comments, cut out by position; again until none is left, as what stood around one can form another. */
export function withoutComments(xml) {
  while (xml.includes('<!--')) xml = xml.split('<!--').map((part, i) => i ? part.split('-->').slice(1).join('-->') : part).join('')
  return xml
}
