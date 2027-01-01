// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Text boxes, for utils/docxEngineShape.js. The engine shows words that do not wrap, but never writes wrap="none"; in a
// group it also writes that a box does not grow with its words, and it writes most boxes up to 0.02 mm narrower. Word then
// breaks the line at the width of the box: a page number WPS centred stands to the left, and the end of a name is gone.
// What the file says is opened as part of the name of the box, which the engine keeps through every edit, and goes back
// into each save; the name is then as it was. The size goes back to a box that still has the size and the words that
// opening gave it.

const attr = (tag, name) => tag.match(new RegExp('\\s' + name + '="([^"]*)"'))?.[1]
const MARK = /\[awdw:(\d+):([a-z]*)\]/, STARTS = '[awdw:'
/** What is kept, each under its letter; g is a box of a group that grows with its words. */
const KEPT = { n: ['wrap', 'none'], s: ['wrap', 'square'], v: ['vertOverflow', 'clip'], e: ['vertOverflow', 'ellipsis'], h: ['horzOverflow', 'clip'], u: ['upright', '1'] }
const OLD = '<v:(shape|rect|roundrect|oval)\\s[^>]*[^/]>', TURNED = /\srot="-?[1-9]/, NO_WRAP = /mso-wrap-style:\s*none/
const EXT = /<a:ext\s+cx="(\d+)"\s+cy="(\d+)"\s*\/>/, EXTENT = /<wp:extent\s[^>]*>/

export const hasWraps = xml => typeof xml === 'string' && xml.includes(STARTS)
const wordsOf = xml => [...xml.matchAll(/<w:t(?:\s[^>]*)?>([^<]*)<\/w:t>/g)].map(m => m[1]).join('').replace(/\s+/g, '')
/** `edits`: [from, length, text], put into the text. */
function edited(xml, edits) {
  let out = '', at = 0
  for (const [from, length, text] of edits.sort((a, b) => a[0] - b[0])) { out += xml.slice(at, from) + text; at = from + length }
  return out + xml.slice(at)
}

const TOKENS = /<(\/?)(w:drawing|wpg:wgp|wpg:grpSp|wpc:wpc|wps:wsp|mc:Fallback|v:shape|v:rect|v:roundrect|v:oval)(?=[\s/>])[^>]*>|<a:xfrm([^>]*)>\s*<a:off\s[^>]*>\s*<a:ext\s+cx="(\d+)"\s+cy="(\d+)"\s*\/>\s*<a:chOff\s[^>]*>\s*<a:chExt\s+cx="(\d+)"\s+cy="(\d+)"/g
/**
 * The boxes with words of a part, but for those of a fallback: where each starts and ends, the tag with its name and
 * where that is, its mark, its words, and, but for the older form, its text properties and its size in EMU.
 */
function boxesIn(xml) {
  if (typeof xml !== 'string' || !xml.includes('<w:txbxContent')) return []
  const boxes = [], open = []
  for (const m of xml.matchAll(TOKENS)) {
    const [tag, close, name, xfrm] = m, top = open.at(-1)
    if (xfrm !== undefined) {
      if (top?.name.startsWith('wpg:')) Object.assign(top, { scale: [m[4] / m[6] || 1, m[5] / m[7] || 1], turned: TURNED.test(xfrm) })
    } else if (!close) { if (!tag.endsWith('/>')) open.push({ name, tag, at: m.index }) } else if (top?.name === name) {
      open.pop()
      if (/^(?:wps:wsp|v:)/.test(name) && !open.some(o => o.name === 'mc:Fallback')) {
        const end = m.index + tag.length, shape = xml.slice(top.at, end)
        if (shape.includes('<w:txbxContent')) boxes.push(box(xml, top, end, shape, open.slice(open.findLastIndex(o => o.name === 'w:drawing') + 1)))
      }
    }
  }
  return boxes
}
function box(xml, { name, tag, at }, end, shape, around) {
  const found = { at, end, words: wordsOf(shape) }
  if (name !== 'wps:wsp') return { ...found, old: name, tag, tagAt: at, mark: tag.match(MARK), size: [] }
  const grouped = around.length > 0, own = shape.match(/^<wps:wsp[^>]*>\s*(<wps:cNvPr\s[^>]*>)/)
  const docPr = xml.lastIndexOf('<wp:docPr ', at), tagAt = grouped ? own ? at + own[0].length - own[1].length : at + tag.length : docPr
  const named = grouped ? own?.[1] : docPr < 0 ? undefined : xml.slice(docPr, xml.indexOf('>', docPr) + 1)
  // Its own text properties come after its words, which can hold boxes of their own; its size comes before them.
  const body = [...shape.matchAll(/<wps:bodyPr(?=[\s/>])[^>]*>/g)].at(-1), head = shape.slice(0, shape.indexOf('<w:txbxContent'))
  const ext = head.match(EXT), extent = !grouped && docPr >= 0 && xml.slice(0, docPr).lastIndexOf('<wp:extent ')
  const size = [], sizes = []
  if (ext) {
    const scale = [0, 1].map(i => around.reduce((all, o) => all * (o.scale?.[i] || 1), 1))
    size.push(ext[1] * scale[0], ext[2] * scale[1])
    sizes.push({ at: at + ext.index, length: ext[0].length, write: (x, y) => `<a:ext cx="${Math.round(x / scale[0])}" cy="${Math.round(y / scale[1])}"/>` })
  }
  if (extent >= 0 && extent !== false && ext) {
    const all = xml.slice(extent).match(EXTENT)[0]
    size.push(+attr(all, 'cx'), +attr(all, 'cy'))
    sizes.push({ at: extent, length: all.length, write: (x, y) => all.replace(/\scx="[^"]*"/, ` cx="${x}"`).replace(/\scy="[^"]*"/, ` cy="${y}"`) })
  }
  return { ...found, grouped, tag: named, tagAt, mark: named?.match(MARK), body: body?.[0], bodyAt: at + (body?.index ?? 0), fits: body ? shape.slice(body.index + body[0].length) : '', turned: TURNED.test(head.match(/<a:xfrm[^>]*>/)?.[0] || '') || around.some(o => o.turned), size, sizes }
}

/**
 * The boxes of a file: `marked` by number, and the words of `others`, without a mark; `unsure` should have had one.
 * `names` are the ones the engine gave boxes whose mark it dropped, each with that mark.
 */
export const noBoxes = () => ({ count: 0, marked: new Map(), others: [], unsure: new Set(), opened: new Map(), names: new Map(), adrift: false })

/** A part as the engine opens it; its boxes are added to `all`. */
export function markBoxes(xml, all) {
  if (hasWraps(xml)) return xml
  const edits = [], ids = new Map()
  for (const b of boxesIn(xml)) {
    let letters = b.old && NO_WRAP.test(b.tag) ? 'n' : ''
    if (b.body) {
      letters = Object.keys(KEPT).filter(key => attr(b.body, KEPT[key][0]) === KEPT[key][1]).join('') + (b.grouped && b.fits.includes('<a:spAutoFit') ? 'g' : '')
      // Wrapping is what Word does without a word, and standing upright shows only in a shape that is turned.
      if (!/[nvehg]/.test(letters) && !(b.turned && letters.includes('u'))) letters = ''
    }
    const mark = `${STARTS}${all.count}:${letters}]`
    const id = b.old && attr(b.tag, 'id')
    if (b.old ? !letters || ids.has(id) : !letters && !(b.words && b.size.length)) { if (b.words) all.others.push(b.words); continue }
    if (b.old) {
      // Older files hold their boxes as VML only, where the name is the id, which other places can point to. The engine
      // keeps it only next to an o:spid, and for a v:shape only sometimes: see namesGiven.
      if (b.old !== 'v:shape' && !attr(b.tag, 'o:spid')) edits.push([b.tagAt + b.old.length + 1, 0, ` o:spid="${id?.startsWith('_x0000_s') ? id : '_x0000_s' + (90000 + all.count)}"`])
      if (id) ids.set(id, (id.startsWith('_x0000_') ? '' : id) + mark)
      else edits.push([b.tagAt + b.old.length + 1, b.tag.length - b.old.length - 1, ` id="${mark}"` + b.tag.slice(b.old.length + 1).replace(/\sid=""/, '')])
    } else if (b.tag && / name="/.test(b.tag)) edits.push([b.tagAt, b.tag.length, b.tag.replace(/( name="[^"]*)"/, `$1${mark}"`)])
    else if (b.grouped && !b.tag) edits.push([b.tagAt, 0, `<wps:cNvPr id="0" name="${mark}"/>`])
    else { if (b.words) (letters ? all.unsure.add(b.words) : all.others.push(b.words)); continue }
    all.marked.set(String(all.count++), { words: b.words, size: b.size, needed: !!letters, old: !!b.old, mark })
  }
  let out = edited(xml, edits)
  for (const [id, name] of ids) {
    const own = id.replace(/[^\w]/g, '\\$&')
    out = out.replace(new RegExp(`(?<!\\so:spid=)"${own}"|#${own}(?![\\w-])`, 'g'), found => found[0] === '#' ? '#' + name : `"${name}"`)
  }
  return out
}
/** Adds the boxes of a part that is opened as it is: one that does not wrap will be written wrapping. */
export function noteUnmarked(xml, all) {
  const part = noBoxes()
  markBoxes(typeof xml === 'string' ? xml : '', part)
  for (const { words, needed } of part.marked.values()) if (words) (needed ? all.unsure.add(words) : all.others.push(words))
  for (const words of part.unsure) all.unsure.add(words)
  all.others.push(...part.others)
}

/**
 * Names the engine gave to boxes of older files it opened as frames, without their mark: a frame has the words of such a
 * box and no other box has them. Two with the same words say the same, as only their wrapping is kept.
 */
function namesGiven(parts, all) {
  const boxes = parts.flatMap(boxesIn), seen = new Set(boxes.map(b => b.mark?.[1]))
  for (const [number, { words, old, mark }] of all.marked) {
    if (!old || !words || seen.has(number) || all.others.includes(words) || all.unsure.has(words)) continue
    for (const b of boxes) {
      const name = !b.mark && !b.grouped && b.words === words && attr(b.tag || '', 'name')
      if (name && !all.names.has(name) && boxes.every(o => o.grouped || o.words === words || attr(o.tag || '', 'name') !== name)) all.names.set(name, mark)
    }
  }
}
/** A part with the marks of `names` on the boxes that have such a name. */
const nameMarked = (xml, all) => all?.names.size ? xml.replace(/(<wp:docPr\s[^>]*?\sname=")([^"]*)(?=")/g, (found, before, name) => all.names.has(name) ? found + all.names.get(name) : found) : xml

/** Keeps the boxes as opening alone made them; `parts` is the text of the parts of the export made then. */
export function noteOpened(parts, all) {
  namesGiven(parts, all)
  parts = parts.map(xml => nameMarked(xml, all))
  for (const { mark, words, size } of parts.flatMap(boxesIn)) if (mark) all.opened.set(mark[1], { words, size })
  all.adrift = lostWraps(parts, all)
}
/**
 * Whether an export holds a box that lost a mark it needs: there are then more boxes with its words than there were
 * without a mark, or, after opening already took the mark, more boxes without one altogether.
 */
export function lostWraps(parts, all) {
  const seen = new Set(), now = [], named = new Set([...all.names.values()].map(mark => mark.match(MARK)[1]))
  const boxes = parts.flatMap(xml => boxesIn(nameMarked(xml, all)))
  for (const { mark, words } of boxes) if (mark) seen.add(mark[1]); else if (words) now.push(words)
  // A copy gets a name of its own, and the name of a deleted box can go to another one: then it has the words of that one.
  if (boxes.some(({ mark, words }) => mark && named.has(mark[1]) && words !== all.marked.get(mark[1]).words && (now.includes(words) || all.others.includes(words)))) return true
  const gone = [...all.marked].filter(([number]) => !seen.has(number) || named.has(number)).map(([, b]) => b), others = [...all.others, ...gone.filter(b => !b.needed).map(b => b.words)]
  const more = words => now.filter(w => w === words).length > others.filter(w => w === words).length
  return [...all.unsure, ...gone.filter(b => b.needed && b.words).map(b => b.words)].some(more) || (all.adrift && now.length > others.length)
}

const same = (a, b) => a.length === b.length && a.every((n, i) => Math.abs(n - b[i]) < 10)
const points = (body, side, usual) => +((attr(body, side) ?? usual) / 12700).toFixed(2)
/** An exported part with what the marks say, the sizes of the file where nobody changed them, and without the marks. */
export function restoreBoxes(xml, all) {
  xml = nameMarked(xml, all)
  if (!hasWraps(xml)) return xml
  const edits = [], grows = new Map(), named = new Set(all?.names.values())
  for (const b of boxesIn(xml)) {
    if (!b.mark || !b.body) continue
    const [, number, letters] = b.mark, source = all?.marked.get(number), opened = all?.opened.get(number)
    let body = b.body
    for (const key of letters) if (KEPT[key]) body = body.replace(new RegExp('\\s' + KEPT[key][0] + '="[^"]*"'), '').replace(/^<wps:bodyPr/, `$& ${KEPT[key][0]}="${KEPT[key][1]}"`)
    edits.push([b.bodyAt, b.body.length, body])
    // The older form of a frame has no name: it is the next one.
    const next = named.has(b.mark[0]) && xml.slice(b.end).match(/^(?:(?!<w:drawing[\s>])[^])*?<mc:Fallback>(?:(?!<\/mc:Fallback>)[^])*?<v:\w+\s[^>]*?style="(?![^"]*mso-wrap-style)/)
    if (next) edits.push([b.end + next[0].length, 0, 'mso-wrap-style:none;'])
    const fixed = letters.includes('g') ? b.fits.indexOf('<a:noAutofit/>') : -1
    if (fixed >= 0) edits.push([b.bodyAt + b.body.length + fixed, '<a:noAutofit/>'.length, '<a:spAutoFit/>'])
    if (source?.size.length === b.size.length && opened?.words === b.words && same(opened.size, b.size)) {
      b.sizes.forEach((s, i) => edits.push([s.at, s.length, s.write(source.size[2 * i], source.size[2 * i + 1])]))
    }
    grows.set(b.mark[0], { grows: fixed >= 0 || b.fits.includes('<a:spAutoFit'), inset: [['lIns', 91440], ['tIns', 45720], ['rIns', 91440], ['bIns', 45720]].map(([side, usual]) => points(body, side, usual) + 'pt').join(',') })
  }
  // The same box again, for programs that read only the older form.
  const out = edited(xml, edits).replace(new RegExp('(' + OLD + ')((?:(?!<v:textbox|</?v:(?:shape|rect|roundrect|oval|group)[\\s>])[^])*<v:textbox)(\\s[^>]*)?>', 'g'), (all, tag, kind, between, own = '') => {
    const mark = tag.match(MARK), now = mark && grows.get(mark[0])
    if (!mark?.[2]) return all
    if (mark[2].includes('n')) tag = tag.replace(/mso-wrap-style:\s*\w+/, 'mso-wrap-style:none')
    if (now?.grows && !/\sstyle=/.test(own)) own += ' style="mso-fit-shape-to-text:t"'
    if (now && !/\sinset=/.test(own) && now.inset !== '7.2pt,3.6pt,7.2pt,3.6pt') own += ` inset="${now.inset}"`
    return tag + between + own + '>'
  })
  return out.replace(new RegExp(MARK, 'g'), '')
}
