// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Text boxes, for utils/docxEngineShape.js. The engine shows words that do not wrap, but never writes wrap="none"; in a
// group it also writes that a box does not grow with its words, and it writes most boxes up to 0.02 mm narrower. Word then
// breaks the line at the width of the box: a page number WPS centred stands to the left, and the end of a name is gone.
// What the file says is opened as part of the name of the box, which the engine keeps through every edit, and goes back
// into each save; the name is then as it was. The size goes back to a box that still has the size and the words that
// opening gave it, and so does the room around it. Of a box alone the older form does say whether its words wrap: where
// that changed since opening, the user changed it, and the save says so.

const attr = (tag, name) => tag.match(new RegExp('\\s' + name + '="([^"]*)"'))?.[1]
const MARK = /\[awdw:(\d+):([a-z]*)\]/, STARTS = '[awdw:'
/** What is kept, each under its letter; g is a box of a group that grows with its words. */
const KEPT = { n: ['wrap', 'none'], s: ['wrap', 'square'], v: ['vertOverflow', 'clip'], e: ['vertOverflow', 'ellipsis'], h: ['horzOverflow', 'clip'], u: ['upright', '1'] }
const OLD = '<v:(shape|rect|roundrect|oval)\\s[^>]*[^/]>', TURNED = /\srot="-?[1-9]/, NO_WRAP = /mso-wrap-style:\s*none/
// The room a shape needs around it for its line and its effects stands right after its size.
const ROOM = /^<wp:extent\s[^>]*>(?:<\/wp:extent>)?\s*(<wp:effectExtent\s[^>]*>)/, EFFECTS = /<a:effectLst(?:\s[^>]*)?>|<a:(?:effectDag|scene3d|sp3d)[\s/>]|<a:effectRef\s+idx="[1-9]|<v:shadow(?![^>]*\son="f)|<o:extrusion(?![^>]*\son="f)|[";\s]rotation:/
const EXT = /<a:ext\s+cx="(\d+)"\s+cy="(\d+)"\s*\/>/, EXTENT = /<wp:extent\s[^>]*>/

/** Only in a tag: the same characters in the text of a document are words. */
export const hasWraps = xml => typeof xml === 'string' && xml.includes(STARTS) && /<[^<>]*\[awdw:/.test(xml)
export const withoutWraps = xml => hasWraps(xml) ? xml.replace(/<[^<>]*\[awdw:[^<>]*>/g, tag => tag.replace(new RegExp(MARK, 'g'), '')) : xml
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
  const found = { at, end, words: wordsOf(shape), effects: EFFECTS.test(shape) }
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
  const room = extent >= 0 && extent !== false && xml.slice(extent, docPr).match(ROOM)
  if (room) Object.assign(found, { room: ['l', 't', 'r', 'b'].map(side => +attr(room[1], side)), roomAt: extent + room[0].length - room[1].length, roomLength: room[1].length })
  return { ...found, lined: !/<a:ln(?:\s[^>]*)?>\s*<a:noFill\/>/.test(head), grouped, tag: named, tagAt, mark: named?.match(MARK), body: body?.[0], bodyAt: at + (body?.index ?? 0), fits: body ? shape.slice(body.index + body[0].length) : '', turned: TURNED.test(head.match(/<a:xfrm[^>]*>/)?.[0] || '') || around.some(o => o.turned), size, sizes }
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
    if (b.old ? !letters : !letters && !(b.words && b.size.length)) { if (b.words) all.others.push(b.words); continue }
    if (b.old) {
      // Older files hold their boxes as VML only, where the name is the id, which other places can point to. The engine
      // keeps it only next to an o:spid, and for a v:shape only sometimes: see namesGiven.
      const id = attr(b.tag, 'id'), name = (!id || id.startsWith('_x0000_') ? '' : id) + mark
      const spid = b.old !== 'v:shape' && !attr(b.tag, 'o:spid') ? ` o:spid="${id?.startsWith('_x0000_s') ? id : '_x0000_s' + (90000 + all.count)}"` : ''
      const own = id ? b.tag.replace(/(\sid=")[^"]*/, (found, before) => before + name) : b.tag.replace(/\sid=""/, '').replace(/^<[\w:]+/, `$& id="${mark}"`)
      edits.push([b.tagAt, b.tag.length, own.replace(/^<[\w:]+/, found => found + spid)])
      if (id) ids.set(id, name)
    } else if (b.tag) edits.push([b.tagAt, b.tag.length, / name="/.test(b.tag) ? b.tag.replace(/( name="[^"]*)"/, `$1${mark}"`) : b.tag.replace(/\s*\/?>$/, ` name="${mark}"$&`)])
    else if (b.grouped) edits.push([b.tagAt, 0, `<wps:cNvPr id="0" name="${mark}"/>`])
    else { if (b.words) (letters ? all.unsure.add(b.words) : all.others.push(b.words)); continue }
    all.marked.set(String(all.count++), { words: b.words, size: b.size, room: b.room, effects: b.effects || b.turned, needed: !!letters, old: !!b.old, mark })
  }
  const out = edited(xml, edits)
  if (!ids.size) return out
  // What points to such a box follows it, unless the id is that of more than one.
  const count = new Map()
  for (const [tag] of xml.matchAll(/<v:\w+\s[^>]*>/g)) { const id = attr(tag, 'id'); count.set(id, (count.get(id) || 0) + 1) }
  return out.replace(/(\s(?:idref="#|ShapeID="|w:shapeid=")|mso-next-textbox:\s*#)([^";]+)/g, (found, before, id) => count.get(id) === 1 && ids.has(id) ? before + ids.get(id) : found)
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

/** What the older forms of an export say of each mark, in their order: whether its words wrap, or undefined. */
function wrapsIn(xml) {
  const found = new Map()
  for (const [tag] of xml.matchAll(new RegExp(OLD, 'g'))) {
    const mark = tag.match(MARK), style = mark && tag.match(/mso-wrap-style:\s*(none|square)/)?.[1]
    if (mark) found.set(mark[1], [...(found.get(mark[1]) || []), style && style === 'square'])
  }
  return found
}

/** Keeps the boxes as opening alone made them; `parts` is the text of the parts of the export made then. */
export function noteOpened(parts, all) {
  namesGiven(parts, all)
  parts = parts.map(xml => nameMarked(xml, all))
  for (const xml of parts) {
    const wraps = wrapsIn(xml)
    for (const { mark, words, size, room } of boxesIn(xml)) if (mark) all.opened.set(mark[1], { words, size, room, wraps: wraps.get(mark[1])?.[0] })
  }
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

/** A tag, or its attributes, with `name` set to `value` in its style. */
function styled(tag, name, value) {
  const has = new RegExp(`(\\sstyle="(?:[^"]*;)?\\s*${name}:)[^;"]*`)
  return has.test(tag) ? tag.replace(has, '$1' + value) : /\sstyle="/.test(tag) ? tag.replace(/\sstyle="(?=(.?))/, (found, next) => `${found}${name}:${value}${next === '"' ? '' : ';'}`) : tag.replace(/>?$/, ` style="${name}:${value}"$&`)
}
const same = (a, b) => a.length === b.length && a.every((n, i) => Math.abs(n - b[i]) < 10)
const points = (body, side, usual) => +((attr(body, side) ?? usual) / 12700).toFixed(2)
/** An exported part with what the marks say, the sizes of the file where nobody changed them, and without the marks. */
export function restoreBoxes(xml, all) {
  xml = nameMarked(xml, all)
  if (!hasWraps(xml)) return xml
  const edits = [], grows = new Map(), named = new Set(all?.names.values()), wraps = wrapsIn(xml)
  for (const b of boxesIn(xml)) {
    if (!b.mark || !b.body) continue
    const number = b.mark[1], source = all?.marked.get(number), opened = all?.opened.get(number)
    // A copy of a box has the same mark: the nth box goes with the nth older form.
    const now = wraps.get(number)?.[grows.get(b.mark[0])?.length || 0], was = opened ? opened.wraps : b.grouped ? now : false
    const changed = now !== undefined && was !== undefined && now !== was
    const letters = changed ? b.mark[2].replace(/[ns]/g, '') + (now ? 's' : 'n') : b.mark[2]
    let body = b.body
    for (const key of letters) if (KEPT[key]) body = body.replace(new RegExp('\\s' + KEPT[key][0] + '="[^"]*"'), '').replace(/^<wps:bodyPr/, `$& ${KEPT[key][0]}="${KEPT[key][1]}"`)
    edits.push([b.bodyAt, b.body.length, body])
    // The older form of a frame has no name: it is the next one.
    const next = named.has(b.mark[0]) && xml.slice(b.end).match(/^(?:(?!<w:drawing[\s>])[^])*?<mc:Fallback>(?:(?!<\/mc:Fallback>)[^])*?<v:\w+\s[^>]*?style="(?![^"]*mso-wrap-style)/)
    if (next) edits.push([b.end + next[0].length, 0, 'mso-wrap-style:none;'])
    const fixed = letters.includes('g') ? b.fits.indexOf('<a:noAutofit/>') : -1
    if (fixed >= 0) edits.push([b.bodyAt + b.body.length + fixed, '<a:noAutofit/>'.length, '<a:spAutoFit/>'])
    const asOpened = opened?.words === b.words && same(opened.size, b.size)
    // Where the file says nothing of the room, the engine writes up to 0.1 pt of rounding, and Word moves the box by it.
    const rounding = !source?.room && !source?.effects && !b.effects && !b.turned && !b.lined && b.room?.every(n => n >= 0 && n <= 1270)
    const room = source && b.room && (source.room ? asOpened && String(opened.room) === String(b.room) && source.room : rounding && [0, 0, 0, 0])
    if (room && room.every(Number.isInteger)) edits.push([b.roomAt, b.roomLength, `<wp:effectExtent l="${room[0]}" t="${room[1]}" r="${room[2]}" b="${room[3]}"/>`])
    if (source?.size.length === b.size.length && asOpened) {
      b.sizes.forEach((s, i) => edits.push([s.at, s.length, s.write(source.size[2 * i], source.size[2 * i + 1])]))
    }
    grows.set(b.mark[0], [...(grows.get(b.mark[0]) || []), { none: letters.includes('n'), grows: fixed >= 0 || b.fits.includes('<a:spAutoFit'), inset: [['lIns', 91440], ['tIns', 45720], ['rIns', 91440], ['bIns', 45720]].map(([side, usual]) => points(body, side, usual) + 'pt').join(',') }])
  }
  // The same box again, for programs that read only the older form.
  const out = edited(xml, edits).replace(new RegExp('(' + OLD + ')((?:(?!<v:textbox|</?v:(?:shape|rect|roundrect|oval|group)[\\s>])[^])*<v:textbox)(\\s[^>]*)?>', 'g'), (all, tag, kind, between, own = '') => {
    const mark = tag.match(MARK), now = mark && grows.get(mark[0])?.shift()
    if (!mark || !(mark[2] || now?.none)) return all
    if (now ? now.none : mark[2].includes('n')) tag = styled(tag, 'mso-wrap-style', 'none')
    if (now?.grows) own = styled(own, 'mso-fit-shape-to-text', 't')
    if (now && !/\sinset=/.test(own) && now.inset !== '7.2pt,3.6pt,7.2pt,3.6pt') own += ` inset="${now.inset}"`
    return tag + between + own + '>'
  })
  return withoutWraps(out)
}
