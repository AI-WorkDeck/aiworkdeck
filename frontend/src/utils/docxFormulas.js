// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Formulas written in Word (m:oMath). The engine turns each into a line of its own command language and back, which drops
// or changes words that are commands there (sum, times, in, from), a leading "=" and unpaired brackets (dev-board#3197).
// So each formula is opened with a number in front, in characters nobody sees, as quoted text the engine keeps. A formula
// the engine still writes the way it wrote it right after opening was not touched, and gets back what the file had, letter
// for letter. One that was edited, or was never seen untouched, keeps what the engine wrote. The number is taken out of all.

const OPEN = '\u206a', ZERO = '\u206b', ONE = '\u206c', CLOSE = '\u206d'   // U+2060-2064 are in use elsewhere
/** A number is never shorter than this, so a stray character of the same kind in the user's own text is left alone. */
const MARK = new RegExp(OPEN + '([' + ZERO + ONE + ']{17,})' + CLOSE)
const MARKS = new RegExp(MARK.source, 'g'), MARK_RUNS = new RegExp('<m:r>(?:(?!</m:r>)[^])*?<m:t(?:\\s[^>]*)?>' + MARK.source + '</m:t></m:r>', 'g')
const LOOK = /<w:rPr(?:\s[^>]*)?\/>|<w:rPr(?:\s[^>]*)?>[^]*?<\/w:rPr>/g   // some programs declare w: again on it
const MATH = 'http://schemas.openxmlformats.org/officeDocument/2006/math'
/** The prefixes a formula may use, and what they must stand for in the opened file: the export says the same by them. */
const KNOWN = {
  m: MATH, w: 'http://schemas.openxmlformats.org/wordprocessingml/2006/main',
  w14: 'http://schemas.microsoft.com/office/word/2010/wordml', w15: 'http://schemas.microsoft.com/office/word/2012/wordml',
}
const FORMULA = /(<m:oMath(?:\s[^>]*[^/>]|\s*)>)([^]*?)<\/m:oMath>/g
const written = number => OPEN + number.toString(2).replace(/0/g, ZERO).replace(/1/g, ONE) + CLOSE

/**
 * A formula as it goes back into a file: without what the export writes outside of it (bookmarks, comment ranges) and
 * without changes tracked on its signs and formatting, which the engine does not keep and the user may have settled since.
 * null when anything else in it is not the formula's own.
 */
function ownContent(inner, declared) {
  const own = inner.replace(/<w:rPrChange[\s>][^]*?<\/w:rPrChange>/g, '')
    .replace(/<w:(?:(?:bookmark|commentRange|moveFromRange|moveToRange)(?:Start|End)|proofErr)(?:\s[^>]*)?\/>/g, '')
    .replace(/<m:ctrlPr>[^]*?<\/m:ctrlPr>|<w:rPr(?:\s[^>]*)?>[^]*?<\/w:rPr>/g, properties => properties.replace(/<\/?w:(?:ins|del|moveFrom|moveTo)(?:\s[^>]*)?>/g, ''))
  if (!/<m:t[\s>]|<m:chr\s/.test(own) || /<w:(?!br[\s/>])/.test(own.replace(LOOK, ''))) return null
  const prefixes = new Set([...own.matchAll(/<\/?([\w-]+):|\s([\w-]+):[\w-]+=["']/g)].map(m => m[1] || m[2]))
  prefixes.delete('xml'); prefixes.delete('xmlns')
  return [...prefixes].every(prefix => KNOWN[prefix] && declared.get(prefix) === KNOWN[prefix]) ? own : null
}
/** What a formula says to the engine: its look is not part of it. */
const said = inner => inner.replace(LOOK, '').replace(/\sxmlns:[\w-]+="[^"]*"/g, '')

/** The brackets the engine reads as a pair, one or both of { } may be missing. With two that do not belong together it gives up on the formula. */
const PAIRS = new Set(['( )', '[ ]', '{ }', '| |', '\u2016 \u2016', '\u27e6 \u27e7', '\u27e8 \u27e9', '\u2329 \u232a', ' ', '{ ', ' }'])
const BRACKET = /[()[\]{}|\u2016\u27e6-\u27e9\u2329\u232a]/
const quoted = words => words && `<m:r><m:rPr><m:nor/></m:rPr><m:t>${words}</m:t></m:r>`
/** Brackets such as [0;1[ as quoted text around the same content, for the engine to read. The kept formula has its own. */
function pairedBrackets(inner) {
  const closing = []
  return inner.replace(/<m:d(?:\s[^>]*)?>(?:\s*<m:dPr>([^]*?)<\/m:dPr>)?|<\/m:d>/g, (tag, properties = '') => {
    if (tag === '</m:d>') return tag + closing.pop()
    const bracket = (name, usual) => { const found = properties.match(new RegExp(`<m:${name}(?:\\sm:val="([^"]*)")?\\s*/>`)); return found ? found[1] || '' : usual }
    const [open, close] = [bracket('begChr', '('), bracket('endChr', ')')]
    const read = PAIRS.has(open + ' ' + close) || !BRACKET.test(open + close)
    closing.push(read ? '' : quoted(close))
    if (read) return tag
    const separator = properties.match(/<m:sepChr[^>]*\/>/)?.[0] || ''
    return `${quoted(open)}<m:d><m:dPr><m:begChr m:val=""/>${separator}<m:endChr m:val=""/>${properties.replace(/<m:(?:begChr|sepChr|endChr)[^>]*\/>/g, '')}</m:dPr>`
  })
}

/** How often each character is in a formula: its words, brackets and signs. Written alike where the engine has its own form. */
function characters(inner) {
  const counts = new Map(), words = [...inner.matchAll(/<m:t(?:\s[^>]*)?>([^<]*)|<m:(?:chr|begChr|endChr)\sm:val="([^"]*)"/g)].map(m => m[1] || m[2] || '').join('')
    .replace(/&(lt|gt|quot|apos|amp);/g, (_, name) => ({ lt: '<', gt: '>', quot: '"', apos: "'", amp: '&' })[name])
  for (const c of words.normalize('NFKC').replace(/[\s\p{Z}\p{Cf}]/gu, '').replace(/\u2212/g, '-').replace(/\u3008/g, '\u27e8').replace(/\u3009/g, '\u27e9').replace(/\u2225/g, '\u2016')) counts.set(c, (counts.get(c) || 0) + 1)
  return counts
}
/** Did opening the file drop something from this formula that is still missing? How it was opened is unknown when the check on opening ran in another engine: then all that is missing counts. */
function stillLost(formula, inner) {
  const own = characters(formula.own), opened = formula.opened ? characters(formula.opened) : new Map(), now = characters(inner)
  return [...own].some(([c, count]) => (opened.get(c) || 0) < count && (now.get(c) || 0) < count)
}

/** What the formulas of one opened document are kept in. The random part tells them from those pasted from another one. */
export const formulaStore = () => ({ first: (1 + Math.floor(Math.random() * 0xffff)) * 0x10000, kept: new Map(), learning: false, lost: false })

/** Numbers the formulas of a part, and keeps them in `store`. */
export function markFormulas(xml, store) {
  if (!xml.includes('<m:oMath')) return xml
  const declared = new Map()
  for (const [, prefix, uri] of xml.matchAll(/\sxmlns:([\w-]+)=["']([^"']*)["']/g)) declared.set(prefix, declared.has(prefix) && declared.get(prefix) !== uri ? null : uri)
  return xml.replace(FORMULA, (all, start, inner) => {
    const own = store.kept.size < 0x10000 && !/[\u206a-\u206d]/.test(inner) && ownContent(inner, declared)
    if (!own) return all
    const number = store.first + store.kept.size
    store.kept.set(number, { own, written: new Set() })
    return start + '<m:r><m:rPr><m:nor/></m:rPr><m:t>' + written(number) + '</m:t></m:r>' + pairedBrackets(inner) + '</m:oMath>'
  })
}

/**
 * Puts the untouched formulas of an exported part back, and takes the numbers out. While `learning`, all are untouched.
 * Sets `lost` on the store when one that is not put back lacks what the engine dropped on opening: the save must not replace the file.
 */
export function restoreFormulas(xml, stores) {
  if (!xml.includes(OPEN)) return xml
  const missing = new Set()
  const next = xml.replace(FORMULA, (all, start, inner) => {
    const mark = inner.match(MARK)
    if (!mark) return all
    const number = parseInt(mark[1].replaceAll(ZERO, '0').replaceAll(ONE, '1'), 2)
    const store = stores.find(s => s.kept.has(number)), formula = store?.kept.get(number)
    if (store?.learning) { formula.written.add(said(inner)); formula.opened ??= inner }
    if (!formula?.written.has(said(inner))) {
      if (formula && stillLost(formula, inner)) store.lost = true
      return start + withoutNumbers(inner) + '</m:oMath>'
    }
    for (const prefix of ['w14', 'w15']) if (formula.own.includes(prefix + ':') && !xml.includes(' xmlns:' + prefix + '="')) missing.add(prefix)
    return start + formula.own + '</m:oMath>'
  })
  return withoutNumbers(next).replace(/<w:(?:document|hdr|ftr|footnotes|endnotes)(?=\s)/, root => root + [...missing].map(prefix => ` xmlns:${prefix}="${KNOWN[prefix]}"`).join(''))
}

/** Every number taken out, with the run it stood in when nothing else is in there. */
export const withoutNumbers = xml => xml.includes(OPEN) ? xml.replace(MARK_RUNS, '').replace(MARKS, '') : xml
