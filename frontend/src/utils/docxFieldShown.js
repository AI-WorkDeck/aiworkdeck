// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// EQ and SYMBOL fields without a result (dev-board#3118). Word works these two out
// whenever it shows them and stores no result, so the file has only the code: that is
// how Word writes a circled number (eq \o\ac(○,1)), a fraction or a root. Writer drops
// such an EQ on opening, unseen, and turns a SYMBOL into a character. So the editor
// gets the characters of the code as an ordinary result, and saving takes them out
// again while they are still the ones put in.
const CIRCLES = /^[○◯〇]$/

/** The characters of an EQ code in one line, '' when it has none or is not understood. Layout is not shown. */
function equationText(code) {
  const open = [{ op: '', args: [''] }]
  let op = ''
  const add = text => { const { args } = open.at(-1); args[args.length - 1] += text }
  for (const [token, name, literal] of code.replace(/^\s*EQ(?![A-Za-z])|\\\*\s*\w+/gi, '').matchAll(/\\([A-Za-z]+)\s*-?\d*\s*|\\([\s\S])|[\s\S]/g)) {
    if (name !== undefined) {
      const option = name.toLowerCase()
      if (option.length === 1) op = option
    } else if (literal !== undefined) { if (!op) add(literal) } // else the bracket of \lc\[ and the like
    else if (token === '(') { open.push({ op, args: [''] }); op = '' }
    else if (token === ')') {
      if (open.length < 2) return ''
      const { op: done, args } = open.pop()
      const number = done === 'o' && args.length === 2 && CIRCLES.test(args[0].trim()) && /^\s*(?:1?\d|20)\s*$/.test(args[1]) ? Number(args[1]) : 0
      add(number ? String.fromCharCode(0x245F + number) : done === 'f' ? args.join('/') : done === 'r' ? args.slice(0, -1).join('') + '√' + args.at(-1) : done === '' || done === 'b' ? `(${args.join(',')})` : args.join(''))
    } else if (/[,;]/.test(token) && open.at(-1).op) open.at(-1).args.push('')
    else add(token)
  }
  return open.length === 1 ? open[0].args[0].trim() : ''
}

const escaped = text => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
const plain = text => text.replaceAll('&lt;', '<').replaceAll('&gt;', '>').replaceAll('&quot;', '"').replaceAll('&apos;', "'").replaceAll('&amp;', '&')

/** Whether Writer drops the field when it has no result. Phonetic guides (\* jc) are EQ too, but Writer reads those. */
export const isEquation = code => /^\s*EQ(?![A-Za-z])/i.test(code) && !/\\\*\s*jc/i.test(code)

/** What a code without a result shows: { text } or { font, char }; null when that is not known. */
export function shownByCode(code) {
  const own = plain(code)
  if (isEquation(own)) {
    const text = equationText(own)
    return text ? { text } : null
  }
  const [, number, font] = own.match(/^\s*\\?SYMBOL\s+(\d+|0x[0-9a-f]+)\s+\\f\s+"([^"]+)"(?:\s+\\s\s+\d+)?\s*$/i) || []
  return number && Number(number) > 31 && Number(number) < 256 ? { font, char: Number(number) } : null
}

const asRun = ({ text, font, char }, deleted) => text
  ? `<w:${deleted ? 'delText' : 't'} xml:space="preserve">${escaped(text)}</w:${deleted ? 'delText' : 't'}>`
  : `<w:sym w:font="${escaped(font).replaceAll('"', '&quot;')}" w:char="F0${char.toString(16).toUpperCase().padStart(2, '0')}"/>`

/** The result part for the editor, from inside the run of the code to inside the run of the end. */
export const resultFor = (shown, format, deleted) => `</w:r><w:r>${format}<w:fldChar w:fldCharType="separate"/></w:r><w:r>${format}${asRun(shown, deleted)}</w:r><w:r>${format}`

// Tags opened and closed between two places, without what is complete in between.
function crossed(xml) {
  const closed = [], opened = []
  for (const [, close, name, empty] of xml.matchAll(/<(\/?)([^\s/>]+)[^>]*?(\/?)>/g)) {
    if (empty) continue
    if (!close) opened.push(name)
    else if (opened.length) { if (opened.pop() !== name) return null }
    else closed.push(name)
  }
  return closed.reverse().join() === opened.join() ? closed : null
}

/** Whether `xml`, from after the code to before the end mark, has nothing but the characters put there. */
export function untouchedResult(xml, shown, deleted) {
  if (!shown || !crossed(xml) || xml.includes(deleted ? '<w:t' : '<w:delText')) return false
  const bare = xml.replace(/<w:rPr>[\s\S]*?<\/w:rPr>|<w:rPr\/>/g, '')
  if (/<w:(?!(?:r|t|delText|sym|fldChar|ins|del|proofErr|lastRenderedPageBreak)[\s/>])/.test(bare)) return false
  const text = [...bare.matchAll(/<w:(?:t|delText)(?:\s[^>]*)?>([^<]*)<|<w:sym\b[^>]*?w:char="([0-9A-Fa-f]{4})"[^>]*>/g)]
    .map(([, words, char]) => char ? String.fromCharCode(parseInt(char, 16)) : plain(words)).join('')
  if (shown.text) return text === shown.text
  return text.length === 1 && [shown.char, 0xF000 + shown.char].includes(text.charCodeAt(0))
}
