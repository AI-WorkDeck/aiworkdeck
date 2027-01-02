// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Lines of drawn shapes in a Word file, for utils/docxEngineShape.js. A line without a width is 0.75 pt in Word, but the
// engine takes it for 0 and writes that, which Word leaves out of a PDF: such lines get their width before opening.
// The leader of an old callout (VML) is given as x, y in 1/21600 of the box; the engine writes the same numbers into the
// new form, which wants y, x in 1/100000: they are turned into those in the export.
// Some old shapes come out many times their size: over the text, off the page, or so large that Word cannot open the file.
// The one kind known to be the engine's reading is opened with its measure (measureOutlines); the rest is told by
// comparing the export made on opening with the file (blownUp).
// No pattern here reads past the next "<": a search that runs on to an end that is missing takes the square of the length.

export const ATTRIBUTES = '(?:"[^"<]*"|\'[^\'<]*\'|[^<>"\'])*'
const SHAPE = 'line|rect|roundrect|shape|oval|polyline|arc|curve'
export const attr = (tag, name) => { const m = tag.match(new RegExp('\\s' + name + '\\s*=\\s*(?:"([^"]*)"|\'([^\']*)\')')); return m ? m[1] ?? m[2] : undefined }
const off = value => value === 'f' || value === 'false'

/** A part as its reader takes it: without comments, and with what stands in CDATA written as text. The same string when it has neither. */
export function plain(xml) {
  let out = '', from = 0
  for (const open = /<!--|<!\[CDATA\[/g; ;) {
    open.lastIndex = from
    const m = open.exec(xml)
    if (!m) return from ? out + xml.slice(from) : xml
    const comment = m[0] === '<!--', close = comment ? '-->' : ']]>', end = xml.indexOf(close, open.lastIndex)
    out += xml.slice(from, m.index)
    if (!comment) out += xml.slice(open.lastIndex, end < 0 ? xml.length : end).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    from = end < 0 ? xml.length : end + close.length
  }
}
/** The part with `change` made to what stands outside of mc:Fallback, which Word does not read. */
function besideFallback(xml, change, inside = text => text) {
  let out = '', from = 0, depth = 0
  for (const m of xml.matchAll(/<(\/?)mc:Fallback(?=[\s/>])[^<>]*>/g)) {
    if (m[0].endsWith('/>')) continue
    if (!m[1] && !depth++) { out += change(xml.slice(from, m.index)); from = m.index }
    else if (m[1] && depth && !--depth) { out += inside(xml.slice(from, m.index)); from = m.index }
  }
  return out + (depth ? inside : change)(xml.slice(from))
}
const withoutFallback = xml => xml.includes('<mc:Fallback') ? besideFallback(xml, text => text, () => '') : xml

/** What an old shape or type holds of its own, from the end of its tag: up to its text, the next shape or its end. */
function heldBy(xml, at) {
  const next = new RegExp('</?v:(?:shapetype|group|image|' + SHAPE + ')(?=[\\s/>])|<w:txbxContent', 'g')
  next.lastIndex = at
  return xml.slice(at, next.exec(xml)?.index)
}
/** The shape types of a part, by id: the tag of each, and of its line. */
const typesOf = xml => new Map([...xml.matchAll(new RegExp('<v:shapetype\\s' + ATTRIBUTES + '>', 'g'))].map(m => [attr(m[0], 'id'), m[0] + (m[0].endsWith('/>') ? '' : strokeOf(heldBy(xml, m.index + m[0].length)))]))
const strokeOf = xml => xml.match(new RegExp('<v:stroke\\s' + ATTRIBUTES + '>'))?.[0] || ''
const typeOf = (types, tag) => types.get((attr(tag, 'type') || '').replace(/^#/, '')) || ''

/** The width a file gives to old shapes that name none; `kind`: w:shapeDefaults, or w:hdrShapeDefaults for headers and footers. */
export function usualWeight(settings, kind) {
  const at = settings ? settings.indexOf('<' + kind + '>') : -1, end = at < 0 ? -1 : settings.indexOf('</' + kind + '>', at)
  return end < 0 ? '.75pt' : attr(strokeOf(settings.slice(at, end)), 'weight') || '.75pt'
}

/** The part with the width written out for every line that is drawn without one. */
export function widenLines(xml, weight = '.75pt') {
  const old = new RegExp('<v:(?:' + SHAPE + ')\\s').test(xml), drawn = new RegExp('<a:ln(?:>|\\s(?!' + ATTRIBUTES + '\\bw\\s*=))').test(xml)
  if (!old && !drawn) return xml
  const types = old && typesOf(xml)
  return besideFallback(xml, text => {
    const next = old ? widenOld(text, types, weight) : text
    return drawn ? widenNew(next) : next
  })
}
const widenOld = (xml, types, weight) => xml.replace(new RegExp('<v:(' + SHAPE + ')(\\s' + ATTRIBUTES + '>)', 'g'), (tag, name, rest, at) => {
  const type = typeOf(types, tag), held = tag.endsWith('/>') ? '' : heldBy(xml, at + tag.length), own = strokeOf(held), usual = strokeOf(type)
  if (off(attr(tag, 'stroked') ?? attr(type, 'stroked')) || off(attr(own, 'on') ?? attr(usual, 'on'))) return tag
  if ((attr(tag, 'strokeweight') ?? attr(type, 'strokeweight') ?? attr(own, 'weight') ?? attr(usual, 'weight')) !== undefined) return tag
  if (attr(tag, 'o:hr') || held.includes('<v:imagedata') && attr(tag, 'stroked') === undefined) return tag
  return `<v:${name} strokeweight="${weight}"${rest}`
})
// Each shape up to the next one, which stands in its text. One that refers to a line of the theme has its width from there.
const widenNew = xml => xml.split(/(?=<(?:wps:wsp|wps:cxnSp|pic:pic)[\s>])/).map(shape => {
  const name = shape.match(/^<(wps:wsp|wps:cxnSp|pic:pic)[\s>]/)?.[1], end = name ? shape.indexOf('</' + name + '>') : 0, own = end < 0 ? shape : shape.slice(0, end)
  if (!name || /<a:lnRef\s[^<>]*idx="0*[1-9]/.test(own)) return shape
  return own.replace(/<a:ln(?=[\s>])([^<>]*)>(?=\s*<a:(?:solid|grad|patt)Fill[\s>])/, (tag, rest) => attr(tag, 'w') === undefined ? `<a:ln w="9525"${rest}>` : tag) + shape.slice(own.length)
}).join('')

// The one kind of old callout the engine gives the new form without counting its numbers anew, and those it puts for the
// ones a file leaves out.
const CALLOUT = '180', USUAL = [-1800, 24500, -1800, 4000]
const POINTS = /(<a:prstGeom\s[^<>]*prst="borderCallout1"[^<>]*>\s*<a:avLst>)((?:\s*<\/?a:gd[^<>]*>)*)(?=\s*<\/a:avLst>)/g
const valuesOf = list => [...list.matchAll(/<a:gd\s[^<>]*fmla="val (-?\d+)"/g)].map(m => +m[1])

/** Adds the leaders of the part's old callouts to `leaders`: the numbers they are given in. */
export function leadersOf(xml, leaders = []) {
  if (!xml.includes('<v:shape')) return leaders
  const types = typesOf(xml)
  for (const [tag] of withoutFallback(xml).matchAll(new RegExp('<v:shape\\s' + ATTRIBUTES + '>', 'g'))) {
    const type = typeOf(types, tag), kind = attr(type, 'o:spt') || attr(tag, 'type')?.match(/^#_x0000_t(\d+)$/)?.[1] || ''
    if (kind !== CALLOUT) continue
    const own = (attr(tag, 'adj') || '').split(',')
    leaders.push(USUAL.map((value, i) => Number((own[i] || '').trim() || value)))
  }
  return leaders
}
/** The export with the leaders that still have those numbers as the new form counts them; a leader somebody moved has others. */
export function turnLeaders(xml, leaders) {
  const known = new Set(leaders.map(String))
  return xml.replace(POINTS, (all, open, list) => {
    const values = valuesOf(list)
    if (values.length !== 4 || !known.has(String(values))) return all
    let i = 0
    return open + list.replace(/(fmla="val )-?\d+"/g, (gd, head) => { const value = values[i % 2 ? i - 1 : i + 1]; i++; return head + Math.round(value / 0.216) + '"' })
  })
}

// What Word takes at most, in EMU, and the usual page where the file names none.
const LARGEST = 0x7fffffff, UNITS = { pt: 12700, in: 914400, cm: 360000, mm: 36000, pc: 152400, px: 9525 }, PAGE = 16838, TWIP = 635
const inEmu = written => { const m = (written || '').match(/^\s*(-?[\d.]+)(pt|in|cm|mm|pc|px)?\s*$/); return m && (m[2] || +m[1] === 0) ? Math.abs(m[1]) * (UNITS[m[2]] || 1) || 0 : null }
const NO_SIZES = () => ({ largest: 0, page: 0, beyond: [], inner: [], all: [], unsure: false })

/**
 * The sizes the drawings of a part are given in, either form, added to `sizes`, in EMU: { largest, page, beyond: those
 * Word cannot take, inner: the same of what a group counts in or Word does not read, which it opens all the same, all: [width, height] of each, unsure: whether one is given as a part of the page, as a line across it or without a unit }.
 */
export function sizesOf(part, sizes = NO_SIZES()) {
  const xml = withoutFallback(part)
  // What Word does not read says nothing of the size, but one beyond all measure there tells that the drawing is lost.
  if (xml.length !== part.length) {
    const unread = sizesOf(besideFallback(part, () => '', text => text.replace(/<(\/?)mc:Fallback(?=[\s/>])/g, '<$1mc:Read')))
    sizes.inner.push(...unread.beyond, ...unread.inner)
  }
  const add = (...sides) => {
    sizes.largest = Math.max(sizes.largest, ...sides)
    sizes.beyond.push(...sides.filter(size => size >= LARGEST))
    sizes.all.push(sides)
  }
  for (const [tag, kind] of xml.matchAll(/<(wp:extent|a:ext|a:chExt|w:pgSz)\s[^<>]*>/g)) {
    if (kind === 'w:pgSz') { for (const side of ['w:w', 'w:h']) sizes.page = Math.max(sizes.page, attr(tag, side) * TWIP || 0); continue }
    const sides = ['cx', 'cy'].map(side => Math.abs(attr(tag, side)) || 0)
    if (kind === 'wp:extent') add(...sides)
    else sizes.inner.push(...sides.filter(size => size >= LARGEST))
  }
  if (/<wp14:pct(?:Width|Height)>0*[1-9]/.test(xml)) sizes.unsure = true
  if (xml.includes('<v:')) {
    // Inside a group shapes are measured in parts of it.
    let groups = 0
    for (const [tag, close, name] of xml.matchAll(new RegExp('<(/?)v:(group|image|' + SHAPE + ')(?=[\\s/>])' + ATTRIBUTES + '>', 'g'))) {
      if (name === 'group' && close) groups = Math.max(0, groups - 1)
      if (close) continue
      const style = attr(tag, 'style') || '', [wide, high] = ['width', 'height'].map(side => inEmu(style.match(new RegExp('(?:^|[;\\s])' + side + ':([^;]*)'))?.[1]))
      const ends = ['from', 'to'].map(end => (attr(tag, end) || '').split(',').map(inEmu))
      if (/mso-(?:width|height)-percent:\s*[1-9]/.test(style) || attr(tag, 'o:hr')) sizes.unsure = true
      if (wide || high) add(wide || 0, high || 0)
      else if (ends.some(end => end[0] || end[1])) add(...[0, 1].map(i => Math.max(ends[0][i] || 0, ends[1][i] || 0)))
      else if (!groups) sizes.unsure = true
      if (name === 'group' && !tag.endsWith('/>')) groups++
    }
  }
  return sizes
}
/** What sizesOf gave for several files, as one; null without any. */
export const joinSizes = all => all.length ? { largest: Math.max(...all.map(s => s.largest)), page: Math.max(...all.map(s => s.page)), beyond: all.flatMap(s => s.beyond), inner: all.flatMap(s => s.inner), all: all.flatMap(s => s.all), unsure: all.some(s => s.unsure) } : null
/** Whether an export has a size that Word cannot take, where the file had none such. */
export const beyondWord = (now, before) => newIn(now.beyond, before.beyond)
/** Whether it has one within a group, or in the form that Word does not read: drawn many times its size, but opened by Word. */
export const beyondInside = (now, before) => newIn(now.inner, before.inner)
const newIn = (now, before) => { const had = new Set(before); return now.some(size => !had.has(size)) }
/** Whether the drawings of an export are more than twice the largest one of the file and well over the page, for want of the export made on opening. */
export const outgrown = (now, before) => before.largest > 0 && now.largest > 2 * before.largest && now.largest > 1.2 * pageOf(now, before)
const pageOf = (...sizes) => Math.max(...sizes.map(s => s.page)) || PAGE * TWIP

const NEAR = 3 * 12700, near = (a, b) => a.every((size, i) => Math.abs(size - b[i]) <= Math.max(NEAR, size / 50))
/** Looks up sizes by what they are near to, without comparing each with each. */
function lookup(sizes) {
  const sorted = [...sizes].sort((a, b) => a[0] - b[0])
  return size => {
    const room = Math.max(NEAR, size[0] / 20)
    let low = 0, high = sorted.length
    while (low < high) { const middle = (low + high) >> 1; if (sorted[middle][0] < size[0] - room) low = middle + 1; else high = middle }
    for (; low < sorted.length && sorted[low][0] <= size[0] + room; low++) if (near(size, sorted[low])) return true
    return false
  }
}
/**
 * The sizes of `opened`, the export made on opening, that the engine made many times what they were: not in the file, and
 * three times the largest one of it that is no longer found. Where the file leaves a size open, or none is missing,
 * only what is well over the page counts.
 */
export function blownUp(opened, file) {
  const held = lookup(file.all), kept = lookup(opened.all), changed = opened.all.filter(size => !held(size))
  if (!changed.length) return []
  const lost = file.all.filter(size => !kept(size)), page = pageOf(opened, file)
  const most = Math.min(lost.length && !file.unsure ? 3 * lost.reduce((most, size) => Math.max(most, ...size), 0) : Infinity, Math.max(2 * file.largest, (file.largest ? 1.2 : 2) * page))
  return changed.filter(size => Math.max(...size) > most)
}
/** Whether a save still has one of those sizes; one that somebody has changed since is theirs. */
export const stillBlown = (now, blown) => blown.length > 0 && now.all.some(lookup(blown))

// The old callout as Word writes its type. Files of other programs may name it without holding it.
const CALLOUT_TYPE = '<v:shapetype id="_x0000_t180" coordsize="21600,21600" o:spt="180" adj="-1800,24300,-1800,4050" path="m@0@1l@2@3nfem,l21600,r,21600l,21600xe"><v:stroke joinstyle="miter"/>' +
  '<v:formulas><v:f eqn="val #0"/><v:f eqn="val #1"/><v:f eqn="val #2"/><v:f eqn="val #3"/></v:formulas><v:path arrowok="t" o:extrusionok="f" gradientshapeok="t" o:connecttype="custom" textboxrect="0,0,21600,21600"/></v:shapetype>'

/**
 * The part with the measure given to shapes whose outline is in it, but whose type, which would say so, is not in the
 * file. A callout named that way is opened as the callout it is, or the engine would leave out its leader.
 */
export function measureOutlines(xml) {
  if (!/<v:shape\s/.test(xml) || !xml.includes('21600')) return xml
  const types = typesOf(xml)
  let held = types.has('_x0000_t180')
  return besideFallback(xml, text => text.replace(new RegExp('<v:shape(\\s' + ATTRIBUTES + '>)', 'g'), (tag, rest) => {
    const type = attr(tag, 'type')
    if (!type || typeOf(types, tag) || attr(tag, 'coordsize') !== undefined || !/(?<!\d)21600(?!\d)/.test(attr(tag, 'path') || '')) return tag
    if (type !== '#shapetype_180') return `<v:shape coordsize="21600,21600"${rest}`
    const callout = tag.replace(/\s(?:type|path|o:spt)\s*=\s*(?:"[^"]*"|'[^']*')/g, '').replace('<v:shape', '<v:shape type="#_x0000_t180"')
    const added = held ? '' : CALLOUT_TYPE
    held = true
    return added + callout
  }))
}
