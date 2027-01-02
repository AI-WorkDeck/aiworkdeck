// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Notes with a sign of their own instead of a number (dev-board#3200). Used by docxEngineShape.js on every export; a file
// without them passes as the same string.
//
// The engine writes the sign at the start of the note by itself and also reads the one that is there, but for one character
// of the same style as in the text: "*" becomes "**" when the file is opened again, "(1)" at once. So it is taken out before
// opening. And it writes it without a font: a sign of Symbol or Wingdings is an empty box in Word then. It gets the one the
// sign has in the text, which is also the only one of the two the user can change. In the text the engine leaves a mark of
// several characters behind the note once more, at every opening; saving takes that one out.

/** Whether a part has anything to do with these notes. */
export const hasOwnMarks = xml => xml.includes('w:customMarkFollows=')

/** The properties of a run; those it had before a tracked change of format are in them. Never looks beyond the run. */
export const PROPERTIES = '(?:\\s*<w:rPr>((?:(?!</w:rPr>|<w:rPrChange[ >]|</?w:r[ >])[^])*(?:<w:rPrChange(?:(?!</w:rPrChange>|</?w:r[ >])[^])*</w:rPrChange>)?)</w:rPr>)?'

const SIGN_FONT = /^(?:Symbol|Webdings|Wingdings(?: [23])?|Marlett)$/
const OWN_MARK = kind => new RegExp('<w:r(?: [^<>]*)?>' + PROPERTIES + '\\s*(<w:' + kind + 'Reference(?=[^<>]*\\sw:customMarkFollows="(?:1|true|on)")(?=[^<>]*\\sw:id="(\\d+)")[^<>]*/>)((?:(?!</w:r>)[^])*)', 'g')
const PIECE = /<w:(t|delText|sym)(?:\s[^<>]*)?(?:\/>|>([^<]*)<\/w:\1>)/g
const letterOf = sym => String.fromCharCode(parseInt(sym.match(/\sw:char="([0-9A-Fa-f]{1,4})"/)?.[1] || '0', 16))
/** What a mark says; a sign the same whether written as w:sym, from the private range or as the letter on its key. */
const plain = text => text.replace(/[\uf000-\uf0ff]/g, c => String.fromCharCode(c.charCodeAt(0) - 0xf000))
const markIn = inner => [...inner.matchAll(PIECE)].map(([tag, name, text = '']) => name === 'sym' ? letterOf(tag) : text).join('')

/**
 * Before opening: `notes` (footnotes or endnotes, see `kind`) without the marks the engine writes by itself. With `cover`,
 * one character, the letters of the marks read as that instead and nothing moves: for comparing a note with its export.
 */
export function dropMarks(notes, document, kind, cover = '') {
  if (!document.includes('w:customMarkFollows=')) return notes
  const marks = new Map()
  for (const [, , , id, inner] of document.matchAll(OWN_MARK(kind))) marks.set(id, plain(markIn(inner)))
  if (!marks.size) return notes
  return notes.replace(new RegExp('<w:' + kind + '\\s[^<>]*>(?:(?!</w:' + kind + '>)[^])*', 'g'), note => {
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
      const rest = says.slice(taken)
      out += note.slice(at, from + m.index) + (!cover ? rest && '<w:t xml:space="preserve">' + rest + '</w:t>'
        : name === 'sym' || !says ? piece : piece.slice(0, piece.indexOf('>') + 1) + cover.repeat(taken) + rest + '</w:t>')
      at = from + m.index + piece.length
      if (!(left = left.slice(taken))) return out + note.slice(at)
    }
    return note
  })
}

/** A mark as the engine writes it, as signs of its font. In a paragraph with nothing else the engine reads only those. */
const signs = (inner, font) => SIGN_FONT.test(font) ? inner.replace(/<w:t(?:\s[^>]*)?>([\uf000-\uf0ff]+)<\/w:t>/g, (_, text) =>
  [...text].map(c => `<w:sym w:font="${font}" w:char="${c.charCodeAt(0).toString(16).toUpperCase()}"/>`).join('')) : inner
const fontIn = (properties = '') => properties.split('<w:rPrChange')[0].match(/<w:rFonts(?=[^<>]*\sw:ascii="([^"]+)")[^<>]*\/>/) || []
export const restoreSigns = xml => !xml.includes('w:customMarkFollows=') ? xml : ['footnote', 'endnote'].reduce((next, kind) =>
  next.replace(OWN_MARK(kind), (run, properties, reference, id, inner) => oneFont(run.slice(0, run.length - inner.length)) + signs(inner, fontIn(properties)[1])), xml)
/** Of a sign the user has given another font the engine writes both, the user's first; Word shows the last. */
const oneFont = run => run.replace(/(<w:rFonts\s[^<>]*\/>)<w:rFonts\s[^<>]*\/>/, '$1')

const TRACKED = 'w:(?:ins|del|moveFrom|moveTo)'
/** The changes open at `at`, without their numbers. */
function openAt(xml, at) {
  const open = []
  for (const [tag] of xml.slice(Math.max(xml.lastIndexOf('<w:p>', at), xml.lastIndexOf('<w:p ', at), 0), at).matchAll(new RegExp('<' + TRACKED + ' [^<>]*[^/<>]>|</' + TRACKED + '>', 'g'))) {
    if (tag[1] === '/') open.pop(); else open.push(unnumbered(tag))
  }
  return open
}
const unnumbered = tag => tag.replace(/ w:id="[^"]*"/, '')
/**
 * Without the letters a mark of several characters leaves behind the note. Behind a note in a change they stand in the same
 * change once more, and in several runs where the mark is of several scripts. Letters in any other change are the user's.
 */
export function dropDoubled(xml) {
  if (!xml.includes('w:customMarkFollows=')) return xml
  const edits = []
  for (const kind of ['footnote', 'endnote']) for (const note of xml.matchAll(OWN_MARK(kind))) {
    const own = [], next = new RegExp('((?:</' + TRACKED + '>)*)((?:<' + TRACKED + ' [^<>]*[^/<>]>)*)<w:r(?: [^<>]*)?>(?:<w:rPr/>|<w:rPr>(?:(?!</w:rPr>|</?w:r[ >])[^])*</w:rPr>)?<w:(t|delText)(?: [^<>]*)?>([^<]*)(</w:\\3></w:r>)?', 'y')
    let left = markIn(note[4]), at = note.index + note[0].length + '</w:r>'.length
    if (left.length < 2) continue
    const open = openAt(xml, note.index)
    while (left) {
      next.lastIndex = at
      const [all, closed, opened, , text, end = ''] = next.exec(xml) || [], again = opened?.match(/<[^>]*>/g) || []
      if (!text || closed.split('</').length - 1 !== again.length || again.some((tag, i) => unnumbered(tag) !== open.at(i - again.length))) break
      const whole = end && left.startsWith(text)
      if (!whole && !text.startsWith(left)) break
      const start = at + all.length - end.length - text.length
      own.push(whole ? [at, at + all.length] : [start, start + left.length])
      left = whole ? left.slice(text.length) : ''
      at += all.length
    }
    if (!left) edits.push(...own)
  }
  let out = '', at = 0
  for (const [from, to] of edits.sort((a, b) => a[0] - b[0])) { out += xml.slice(at, from); at = to }
  return out + xml.slice(at)
}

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
  return xml.replace(new RegExp('<w:' + kind + '\\s[^<>]*>(?:(?!</w:' + kind + '>)[^])*', 'g'), note => {
    const [mark, font, tag] = marks.get(note.slice(0, note.indexOf('>')).match(/\sw:id="(\d+)"/)?.[1]) || []
    return !mark ? note : note.replace(/(<w:r><w:rPr><w:rStyle [^>]*\/>)(<\/w:rPr>)(<w:t(?: [^>]*)?>([^<]*)<\/w:t>)/, (run, style, end, inner, text) => {
      if (text !== mark) return run
      const sign = signs(inner, font)
      return style + (sign === inner ? tag : '') + end + sign
    })
  })
}
