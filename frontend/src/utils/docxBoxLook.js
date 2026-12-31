// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Words the engine keeps when it saves a Word file, but writes so that Word no longer shows them, or shows them otherwise
// (dev-board#3200). Used by docxEngineShape.js on every export; a part that says none of this passes as the same string.
//
//   margins    Of a text box whose text runs down or up the page, the engine writes each margin under the name of the next
//              side, those the user has just set included: 180pt at the bottom become 180pt at the left of a box 90pt
//              wide, and no letter fits in it. Always the same turn, so every export is turned back.
//   direction  In a group (wpg), and in a box that is itself turned, the engine does not read that the text is vertical, and
//              writes it horizontal. The direction goes along in the name of the box, which does come back. In a group drawn
//              the old way (VML) it is read, but text up the page is written as text down, and upright text (eaVert) as
//              horizontal; a box of such a group has no name, and is known by its text.
//   marks      Of a note with a sign of its own instead of a number. The engine writes the sign at the start of the note by
//              itself and also reads the one that is there, but for one character of the same style as in the text: "*"
//              becomes "**" when the file is opened again, "(1)" at once. So it is taken out before opening. And it writes
//              it without a font: a sign of Symbol or Wingdings is an empty box then. It gets the one the sign has in the
//              text, which is also the only one of the two the user can change. In the text the engine leaves a mark of
//              several characters behind the note once more, at every opening; saving takes that one out.
//   letters    In the boxes of a VML group the engine reads neither capitals (caps, smallCaps) nor the fonts and colors of the
//              theme. What each run had is kept when the file is opened, and put back where the paragraph still has the same
//              text and the user has not given it a font, a color or capitals of its own.
//   place      Of a VML group aligned with the page or the margins, the engine writes room for effects it does not have, which
//              Word counts when it aligns: the words are 2 cm off.

/** Whether an export says anything restoreMargins, restoreDirections or restoreMarks may have to do with. */
export const looksOtherwise = xml => /<wps:bodyPr(?=\s)[^>]*\svert="/.test(xml) || xml.includes(DIRECTION) || xml.includes('w:customMarkFollows=')

/** The properties of a run; those it had before a tracked change of format are in them. */
const PROPERTIES = '(?:<w:rPr>((?:(?!</w:rPr>|<w:rPrChange[ >])[^])*(?:<w:rPrChange(?:(?!</w:rPrChange>)[^])*</w:rPrChange>)?)</w:rPr>)?'

// ---- margins

const SIDES = ['lIns', 'tIns', 'rIns', 'bIns'], DEFAULTS = { lIns: '91440', tIns: '45720', rIns: '91440', bIns: '45720' }
/** Side -> the name its margin was written under. */
const TURNED = { vert: { lIns: 'tIns', tIns: 'rIns', rIns: 'bIns', bIns: 'lIns' }, vert270: { lIns: 'bIns', tIns: 'lIns', rIns: 'tIns', bIns: 'rIns' } }
TURNED.eaVert = TURNED.vert

export function restoreMargins(xml) {
  return xml.replace(/<wps:bodyPr(?=\s)[^>]*\svert="(vert|eaVert|vert270)"[^>]*>/g, (tag, vert) => {
    // A single box opened from VML goes through another writer of the engine, which turns nothing and names every side, in this
    // order. The usual one names the left, right, top and bottom, and leaves out a margin that has the usual size.
    if (/ lIns="[^"]*" tIns="[^"]*" rIns="/.test(tag)) return tag
    const margin = name => tag.match(new RegExp('\\s' + name + '="(-?\\d+)"'))?.[1] ?? DEFAULTS[name]
    return tag.replace(/\s[ltrb]Ins="[^"]*"/g, '').replace('<wps:bodyPr', () => '<wps:bodyPr' + SIDES.map(side => ` ${side}="${margin(TURNED[vert][side])}"`).join(''))
  })
}

// ---- direction

const DIRECTION = '_awdvert_', NAMED = /^<[^>]*>\s*<wps:cNvPr\s/
/** Before opening: every box of a wpg group, and every turned one, whose text is not horizontal says so in its name. */
export function nameDirections(xml) {
  if (!xml.includes(' vert="') || xml.includes(DIRECTION)) return xml
  const single = xml.replace(DRAWING, drawing => {
    const vert = !drawing.includes('<wpg:') && / rot="-?[1-9]/.test(drawing.match(/<a:xfrm(?=[\s>])[^>]*>/)?.[0]) && drawing.match(/<wps:bodyPr(?=\s)[^>]*?\svert="(\w+)"/)?.[1]
    return vert && vert !== 'horz' ? drawing.replace(/<wp:docPr\s[^>]*?\sname="[^"]*/, name => name + DIRECTION + vert) : drawing
  })
  return !xml.includes('<wpg:wgp') ? single : inGroups(single, group => group.replace(BOX, box => {
    const vert = box.match(/<wps:bodyPr(?=\s)[^>]*?\svert="(\w+)"/)?.[1]
    if (!vert || vert === 'horz') return box
    if (!NAMED.test(box)) return box.replace(/^<[^>]*>/, tag => tag + `<wps:cNvPr id="0" name="${DIRECTION}${vert}"/>`)
    return box.replace(/^(<[^>]*>\s*<[^>]*\sname="[^"]*)"/, (_, name) => `${name}${DIRECTION}${vert}"`)
  }))
}
/** Every box that says so gets its direction back, unless the user has given it another, and its name. */
export function restoreDirections(xml, looks = new Map()) {
  let next = xml.includes(DIRECTION) ? xml.replace(BOX, box => {
    const vert = box.match(new RegExp('^<[^>]*>\\s*<wps:cNvPr [^>]*' + DIRECTION + '(\\w+)"'))?.[1]
    return vert ? turned(box, vert, /\svert="(?!horz")/) : box
  }).replace(DRAWING, drawing => {
    const vert = drawing.match(new RegExp('<wp:docPr [^>]*' + DIRECTION + '(\\w+)"'))?.[1]
    return vert ? turned(drawing, vert, /\svert="(?!horz")/) : drawing
  }).replace(new RegExp(DIRECTION + '\\w*', 'g'), '') : xml
  if ([...looks.keys()].some(key => key.startsWith(OF_BOX))) next = inGroups(next, group => group.replace(BOX, box => {
    const vert = !NAMED.test(box) && looks.get(OF_BOX + said(box))
    return vert ? turned(box, vert, vert === 'eaVert' ? /\svert="(?!horz")/ : /\svert="(?!eaVert")|^(?!.*\svert=)/) : box
  }))
  return next
}
const DRAWING = /<w:drawing(?=[\s>])(?:(?!<\/w:drawing>)[^])*/g
const BOX = /<wps:wsp(?=[\s>])(?:(?!<\/wps:wsp>)[^])*/g
const turned = (box, vert, not) => box.replace(/<wps:bodyPr(?=[\s/>])[^>]*>/, tag => not.test(tag) ? tag : tag.replace(/\svert="\w+"/, '').replace('<wps:bodyPr', `<wps:bodyPr vert="${vert}"`))

// ---- marks

const SIGN_FONT = /^(?:Symbol|Webdings|Wingdings(?: [23])?|Marlett)$/
const OWN_MARK = kind => new RegExp('<w:r(?: [^>]*)?>\\s*' + PROPERTIES + '\\s*(<w:' + kind + 'Reference\\s(?=[^>]*w:customMarkFollows="(?:1|true|on)")[^>]*?\\sw:id="(\\d+)"[^>]*/>)((?:(?!</w:r>)[^])*)', 'g')
const PIECE = /<w:(t|delText|sym)(?:\s[^>]*)?(?:\/>|>([^<]*)<\/w:\1>)/g
const letterOf = sym => String.fromCharCode(parseInt(sym.match(/\sw:char="([0-9A-Fa-f]{1,4})"/)?.[1] || '0', 16))
/** What a mark says; a sign the same whether written as w:sym, from the private range or as the letter on its key. */
const plain = text => text.replace(/[\uf000-\uf0ff]/g, c => String.fromCharCode(c.charCodeAt(0) - 0xf000))
const markIn = inner => [...inner.matchAll(PIECE)].map(([tag, name, text = '']) => name === 'sym' ? letterOf(tag) : text).join('')

/** Before opening: `notes` (footnotes or endnotes, see `kind`) without the marks the engine writes by itself. */
export function dropMarks(notes, document, kind) {
  if (!document.includes('w:customMarkFollows=')) return notes
  const marks = new Map()
  for (const [, , , id, inner] of document.matchAll(OWN_MARK(kind))) marks.set(id, plain(markIn(inner)))
  if (!marks.size) return notes
  return notes.replace(new RegExp('<w:' + kind + '\\s[^>]*>(?:(?!</w:' + kind + '>)[^])*', 'g'), note => {
    let left = marks.get(note.slice(0, note.indexOf('>')).match(/\sw:id="(\d+)"/)?.[1])
    if (!left) return note
    const from = note.match(/^<[^>]*>\s*<w:p(?:\s[^>]*)?>\s*(?:<w:pPr>(?:(?!<\/w:pPr>)[^])*<\/w:pPr>)?/)?.[0].length
    if (!from) return note
    let out = note.slice(0, from), at = from
    for (const m of note.slice(from).matchAll(/<\/w:p>|<w:(t|sym|delText|tab|br|cr|ptab|drawing|pict|object|fldChar|fldSimple|instrText|footnoteRef|endnoteRef|noBreakHyphen|softHyphen)(?=[\s/>])[^>]*>(?:([^<]*)<\/w:t>)?/g)) {
      const [piece, name, text = ''] = m, says = name === 'sym' ? letterOf(piece) : text
      if (name !== 't' && name !== 'sym') return note
      const taken = Math.min(left.length, says.length)
      if (plain(says.slice(0, taken)) !== left.slice(0, taken)) return note
      out += note.slice(at, from + m.index) + (taken < says.length ? '<w:t xml:space="preserve">' + says.slice(taken) + '</w:t>' : '')
      at = from + m.index + piece.length
      if (!(left = left.slice(taken))) return out + note.slice(at)
    }
    return note
  })
}

/** A mark as the engine writes it, as signs of its font. In a paragraph with nothing else the engine reads only those. */
const signs = (inner, font) => SIGN_FONT.test(font) ? inner.replace(/<w:t(?:\s[^>]*)?>([\uf000-\uf0ff]+)<\/w:t>/g, (_, text) =>
  [...text].map(c => `<w:sym w:font="${font}" w:char="${c.charCodeAt(0).toString(16).toUpperCase()}"/>`).join('')) : inner
const fontIn = (properties = '') => properties.split('<w:rPrChange')[0].match(/<w:rFonts(?=\s)[^>]*\sw:ascii="([^"]+)"[^>]*\/>/) || []
export const restoreSigns = xml => !xml.includes('w:customMarkFollows=') ? xml : ['footnote', 'endnote'].reduce((next, kind) =>
  next.replace(OWN_MARK(kind), (run, properties, reference, id, inner) => oneFont(run.slice(0, run.length - inner.length)) + signs(inner, fontIn(properties)[1])), xml)
/** Of a sign the user has given another font the engine writes both, the user's first; Word reads no file that says so twice. */
const oneFont = run => run.replace(/(<w:rFonts\s[^>]*\/>)<w:rFonts\s[^>]*\/>/, '$1')

/** Without the letters a mark of several characters leaves behind the note. */
export const dropDoubled = xml => !xml.includes('w:customMarkFollows=') ? xml : ['footnote', 'endnote'].reduce((next, kind) =>
  next.replace(new RegExp(OWN_MARK(kind).source + '</w:r>(<w:r>(?:<w:rPr>(?:(?!</w:rPr>)[^])*</w:rPr>)?<w:t(?: [^>]*)?>)([^<]*)', 'g'), (all, properties, reference, id, inner, start, text) => {
    const mark = markIn(inner)
    return mark.length > 1 && text.startsWith(mark) ? all.slice(0, all.length - text.length) + text.slice(mark.length) : all
  }), xml)

/** The marks of `kind` that need their font inside the note, note id -> [the mark, its font, the font's tag]. */
export function marksOf(document, kind) {
  const found = new Map()
  for (const [, properties, , id, inner] of document.matchAll(OWN_MARK(kind))) {
    const [tag, font] = fontIn(properties)
    if (SIGN_FONT.test(font)) found.set(id, [markIn(inner), font, tag])
  }
  return found
}
export function restoreMarks(xml, kind, marks) {
  if (!marks.size) return xml
  return xml.replace(new RegExp('<w:' + kind + '\\s[^>]*>(?:(?!</w:' + kind + '>)[^])*', 'g'), note => {
    const [mark, font, tag] = marks.get(note.slice(0, note.indexOf('>')).match(/\sw:id="(\d+)"/)?.[1]) || []
    return !mark ? note : note.replace(/(<w:r><w:rPr><w:rStyle [^>]*\/>)(<\/w:rPr>)(<w:t(?: [^>]*)?>([^<]*)<\/w:t>)/, (run, style, end, inner, text) => {
      if (text !== mark) return run
      const sign = signs(inner, font)
      return style + (sign === inner ? tag : '') + end + sign
    })
  })
}

// ---- letters

const GROUPS = /<(v:group|wpg:wgp)[ >]/g, BOXES = /<w:txbxContent>(?:(?!<\/w:txbxContent>)[^])*/g
const PARAGRAPH = /<w:p[ >](?:(?!<\/w:p>)[^])*/g, RUN = new RegExp('<w:r(?: [^>]*)?>\\s*' + PROPERTIES + '((?:(?!</w:r>)[^])*)</w:r>', 'g')
const TEXT = /<w:t(?: [^>]*)?>([^<]*)<\/w:t>/g
const said = inner => [...inner.matchAll(TEXT)].map(([, text]) => text).join('')
/** The outermost groups as [start, end, whether VML]. */
function groupsOf(xml) {
  const found = []
  let end = 0
  for (const m of xml.matchAll(GROUPS)) {
    if (m.index < end) continue
    const tags = new RegExp('<(/?)' + m[1] + '(?=[\\s>])[^>]*>', 'g')
    tags.lastIndex = m.index
    for (let depth = 0, tag; (tag = tags.exec(xml));) if (!(depth += tag[1] ? -1 : 1)) break
    if (!tags.lastIndex) return found
    found.push([m.index, end = tags.lastIndex, m[1] === 'v:group'])
  }
  return found
}
function inGroups(xml, change) {
  let out = '', done = 0
  for (const [start, end] of groupsOf(xml)) {
    out += xml.slice(done, start) + change(xml.slice(start, end))
    done = end
  }
  return out + xml.slice(done)
}
/** The theme font, the capitals and the theme color of a run, each as a tag or ''. */
function lettersIn(properties = '') {
  const own = properties.split('<w:rPrChange')[0]
  const caps = (own.match(/<w:(?:caps|smallCaps)(?: [^>]*)?\/>/g) || []).filter(tag => !/ w:val="(?:0|false|off)"/.test(tag)).join('')
  return [own.match(/<w:rFonts\s[^>]*Theme="[^>]*\/>/)?.[0] || '', caps, own.match(/<w:color\s[^>]*\sw:themeColor=[^>]*\/>/)?.[0] || '']
}

const OF_BOX = 'box:', OF_PARAGRAPH = 'p:'
const directionIn = style => !/layout-flow:\s*vertical/.test(style) ? 'horz' : style.includes('bottom-to-top') ? 'vert270' : style.includes('vertical-ideographic') ? 'eaVert' : 'vert'
/**
 * What the boxes in the VML groups of a file to be opened look like: the text of a paragraph -> its runs as [end, font,
 * capitals, color], and the text of a box -> its direction. Two that say the same and look different cannot be told apart later.
 */
export function looksOf(xml) {
  const found = new Map()
  if (!xml.includes('<v:group')) return found
  const add = (key, look) => { found.set(key, found.has(key) && JSON.stringify(found.get(key)) !== JSON.stringify(look) ? null : look) }
  // Beside a drawing written the new way, its VML copy is not read.
  const read = xml.replace(/<mc:Fallback>(?:(?!<\/mc:Fallback>)[^])*<\/mc:Fallback>/g, '')
  for (const [start, end, vml] of groupsOf(read)) for (const [box, style = ''] of read.slice(start, end).matchAll(/(?:<v:textbox((?:\s[^>]*)?)>\s*)?<w:txbxContent>(?:(?!<\/w:txbxContent>)[^])*/g)) {
    if (vml && said(box)) add(OF_BOX + said(box), directionIn(style))
    for (const [paragraph] of box.matchAll(PARAGRAPH)) {
      let at = 0
      const runs = [...paragraph.matchAll(RUN)].map(([, properties, inner]) => [at += said(inner).length, ...vml ? lettersIn(properties) : ['', '', '']])
      if (said(paragraph)) add(OF_PARAGRAPH + said(paragraph), runs)
    }
  }
  // What the engine writes right by itself.
  for (const [key, look] of found) if (!look || look === 'horz' || Array.isArray(look) && !look.some(([, ...had]) => had.some(Boolean))) found.delete(key)
  return found
}
/** The properties with what they lost, in the order of the schema, unless they name a font, a color or capitals the opened file did not have. */
function withLetters(given, font, caps, color) {
  const change = given.indexOf('<w:rPrChange')
  if (change >= 0) return withLetters(given.slice(0, change), font, caps, color) + given.slice(change)
  const properties = !color ? given : given.replace(/<w:color\s+w:val="(\w+)"\s*\/>/, (tag, value) => color.includes(` w:val="${value}"`) ? color : tag)
  const now = properties.match(/<w:rFonts\s[^>]*>/)?.[0] || '', style = properties.match(/^<w:rStyle\s[^>]*\/>/)?.[0] || ''
  const chosen = [...now.matchAll(/\sw:(?:ascii|hAnsi|eastAsia|cs)="[^"]+"/g)].some(([value]) => !font.includes(value))
  const [, before, after] = properties.replace(now, '').slice(style.length).match(/^((?:<w:(?:b|bCs|i|iCs)(?:\s[^>]*)?\/>)*)([^]*)$/)
  return style + (font && !chosen ? font : now) + before + (/<w:(?:caps|smallCaps)[ /]/.test(properties) ? '' : caps) + after
}
export function restoreLetters(xml, looks) {
  if (!looks.size) return xml
  const inParagraph = paragraph => {
    const runs = looks.get(OF_PARAGRAPH + said(paragraph))
    let at = 0
    return !runs ? paragraph : paragraph.replace(RUN, (run, properties = '', inner) => {
      const text = said(inner), from = at, to = at += text.length, had = runs.filter(([end], i) => end > from && (runs[i - 1]?.[0] || 0) < to)
      // A run with more than text in it is not cut up.
      if (!had.some(([, ...look]) => look.some(Boolean)) || had.length > 1 && inner.replace(TEXT, '').trim()) return run
      return had.map(([end, ...look], i) => {
        const next = withLetters(properties, ...look)
        return '<w:r>' + (next && '<w:rPr>' + next + '</w:rPr>') + (had.length < 2 ? inner : '<w:t xml:space="preserve">' + text.slice(i && had[i - 1][0] - from, end - from) + '</w:t>') + '</w:r>'
      }).join('')
    })
  }
  return inGroups(xml, group => group.replace(BOXES, box => box.replace(PARAGRAPH, inParagraph)))
}

// ---- place

/** Aligned groups without a line, an effect or a turn take no room beside them. */
export const restorePlace = (xml, looks) => !looks.size ? xml : xml.replace(DRAWING, drawing =>
  !drawing.includes('<wpg:') || !/<wp:position[HV](?=\s)[^>]*><wp:align>/.test(drawing) || / rot="-?[1-9]|<a:effect(?:Lst|Dag)[ >]|<a:ln w="[1-9]/.test(drawing) ? drawing
    : drawing.replace(/<wp:effectExtent\s[^>]*\/>/, '<wp:effectExtent l="0" t="0" r="0" b="0"/>'))
