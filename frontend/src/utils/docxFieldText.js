// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import JSZip from 'jszip'
import { isEquation, isSymbol, spelledOut, shownByCode, resultFor, untouchedResult, revisionsAt, gathered, UNSEEN } from './docxFieldShown.js'
import { REPEATED } from './docxStuckLink.js'
import { nameMarkAt, readableSequence, releaseNames, hasNameMark, entryNames, restoreEntries, isNumbering, restoreNumberings, uncountedNames } from './docxFieldNames.js'
import { holdComments, releaseComments } from './docxListComments.js'
import { isContents } from './docxContents.js'
import { isHeaderPart, restoreHeaderWraps } from './docxHeaderWraps.js'
import { REVISED, joinRevisions } from './docxFieldRevisions.js'
import { packCode, plainPart, splitParagraphs, readPictures, placePictures, hasPictures, nestedFields } from './docxFieldCode.js'
import { holdBindings, releaseBindings } from './docxCustomData.js'

// Word fields the user has not touched keep the words of the file, on screen and
// in the saved file (dev-board#3118).
//
// Writer recomputes fields while it opens, lays out and exports: a sum becomes
// another number or "** error **", STYLEREF "reference source not found", a date
// today's. It leaves a field it does not know alone, code and words, and ADDIN is
// Word's own kind for that. So before the editor opens a file the code of such a
// field gets the mark ADDIN awd in front, and saving takes the mark off. A save that
// would leave a mark behind is refused: Word could never update that field again.
//   ADDIN awd  CODE   the code itself
//   ADDIN awdx DATA   a code with fields inside: its elements, base64
//   ADDIN awdw DATA   the same with the result, for fields that show nothing, GOTOBUTTON
//                     and others Writer would drop; they are not shown meanwhile
//   ADDIN awdq DATA   an EQ or SYMBOL without a result, with one we made (docxFieldShown.js);
//                     also what would be awdw, inside an insertion or deletion
// DATA may bring pictures and paragraph ends along (docxFieldCode.js), and says when the field is
// inside an insertion or deletion of the file (docxFieldRevisions.js).
// A locked field (w:fldLock), which Word must not update, has an l after awd, as Writer
// drops the lock: awdl CODE, awdlx DATA, awdlw, awdlq. F9 does not touch those either.
// On F9 the editor works out new words for awd fields (office_thread.js, updateHeldFields).
// These stay live: page numbers follow the layout; references and captions are
// kept by the editor (office_thread.js, holdingFieldTexts), so that following a
// link and F9 still work; links, tables of contents and form fields are parts of
// the document of their own.
const LIVE = new Set(['PAGE', 'NUMPAGES', 'SECTION', 'SECTIONPAGES', 'REF', 'PAGEREF', 'NOTEREF', 'SEQ', 'HYPERLINK', 'TOC', 'TOA', 'INDEX', 'XE', 'TC', 'BIBLIOGRAPHY', 'FORMTEXT', 'FORMCHECKBOX', 'FORMDROPDOWN', 'ADDIN'])
const REFERENCES = new Set(['REF', 'PAGEREF', 'NOTEREF'])
const SILENT = new Set(['SET', 'ASK', 'GOTOBUTTON'])
// Writer drops these when they have no result, or writes another code for them.
const UNREAD = new Set(['AUTONUM', 'AUTONUMLGL', 'AUTONUMOUT', 'IF', 'MERGEREC', 'NEXT', 'NEXTIF', 'SKIPIF', 'INCLUDEPICTURE'])
const COMMENTS = 'word/comments.xml'
const PARTS = /^word\/(?:document|footnotes|endnotes|comments|header\d*|footer\d*)\.xml$/
const encode = text => btoa(Array.from(new TextEncoder().encode(text), byte => String.fromCharCode(byte)).join(''))
const decode = data => new TextDecoder('utf-8', { fatal: true }).decode(Uint8Array.from(atob(data), c => c.charCodeAt(0)))

const lastStart = (xml, before) => Math.max(xml.lastIndexOf('<w:p>', before), xml.lastIndexOf('<w:p ', before))
const LOCK = /\sw:fldLock="(?:1|true|on)"/

/** The format of the run that has `at` in it. */
const formatAt = (xml, at) => (xml.slice(Math.max(xml.lastIndexOf('<w:r>', at), xml.lastIndexOf('<w:r ', at)), at).match(/<w:rPr>[\s\S]*<\/w:rPr>/)?.[0] || '').replace(/<w:rPrChange\b[\s\S]*<\/w:rPrChange>/, '')

// Elements between two marks can travel inside a code when they are plain runs
// and closing and opening them again leaves the paragraph as it was.
function portable(xml) {
  let depth = 0, least = 0, starts = 0
  for (const [tag, close, name, empty] of xml.replace(/<w:rPr>[\s\S]*?<\/w:rPr>/g, '').matchAll(/<(\/?)([^\s/>]+)[^>]*?(\/?)>/g)) {
    if (!/^w:(?:r|rPr|t|delText|instrText|delInstrText|fldChar|fldSimple|tab|br|cr|sym|noBreakHyphen|softHyphen|proofErr|lastRenderedPageBreak|bookmarkStart|bookmarkEnd)$/.test(name) || /\sr:/.test(tag)) return false
    if (name === 'w:bookmarkStart') starts++
    if (name === 'w:bookmarkEnd') starts--
    if (!empty) least = Math.min(least, depth += close ? -1 : 1)
  }
  return depth === 0 && least >= -1 && starts === 0
}

const typeOf = code => (code.trim().match(/^(?:=|[^\s\\"=]+)/)?.[0] || '').toUpperCase()
const lostWithoutResult = code => isEquation(code) || isSymbol(code) || UNREAD.has(typeOf(code))

/**
 * `sequences`, when given, receives the code of every numbering (SEQ). `carried.pictures` are the files that can travel in
 * a code, `carried.wanted` gets the relations of others it needs, `carried.left` the fields with others in their code
 * that are not held whole.
 */
export function holdFieldText(xml, name, sequences, carried = {}) {
  const { pictures = new Map(), wanted = new Set(), left = [] } = carried
  if (!/<w:(?:fldChar|fldSimple)\b/.test(xml)) return xml
  const comment = name === COMMENTS, open = [], edits = [], original = xml
  if (!comment) xml = joinRevisions(spelledOut(xml, code => lostWithoutResult(code) || SILENT.has(typeOf(code))), field => field.inner || !field.shown)
  let joined = -1 // the last paragraph that is part of the one before it
  // Text between `from` and `to` is a field's result; `where` is just inside its first code element with more than spaces.
  let whole = false // is the field just decided carried
  const decide = ({ code, where, start, inner, separate, pieces, locked, tags }, end) => {
    whole = false
    if (where < 0) return
    const type = typeOf(code)
    if (type === 'SEQ') sequences?.push(code)
    // The chapter number of an entry in a table of contents: Writer would drop it. Its words alone stay, and a save
    // puts the field back (docxContents.js).
    if (type === 'SEQ' && separate >= 0 && !inner && open.some(outer => outer.separate >= 0 && isContents(outer.code)) && tags.every(([from, to]) => /^<w:(?:fldChar\b[^>]*\/>|instrText\b[^>]*>[^<]*<\/w:instrText>)$/.test(xml.slice(from, to)))) return edits.push(...tags.map(([from, to]) => [from, to, '']))
    const deleted = xml.startsWith('<w:delInstrText', start.at)
    const lock = locked ? 'l' : ''
    const depthAt = () => revisionsAt(xml, start.at).length
    const carry = (to, kind, result = '') => {
      const packed = packCode(xml, start.at, to, { pictures, wanted })
      // One paragraph can be put together from others only once.
      if (!packed || !portable(plainPart(packed.data)) || (packed.edit && packed.start <= joined)) return
      if (packed.edit) { edits.push(packed.edit); joined = lastStart(xml, to) }
      edits.push([start.at, to, `<w:${deleted ? 'delI' : 'i'}nstrText xml:space="preserve"> ADDIN awd${lock}${kind} ${encode((!comment && kind !== 'w' && depthAt() > (inner ? 0 : 1) ? REVISED : '') + packed.data)} </w:${deleted ? 'delI' : 'i'}nstrText>${result}`])
      whole = true
    }
    // Alone Writer would let such a field out of its insertion or deletion.
    const unseen = () => comment || start.at === undefined || !depthAt() || (depthAt() > 1 && !inner) ? carry(end, 'w') : carry(end, 'q', resultFor({ text: UNSEEN }, '', deleted))
    if (SILENT.has(type)) return unseen()
    // Writer keeps no field in a comment, only words: ours would stay there.
    if (!comment && start.at !== undefined) {
      const empty = separate < 0 || !/<w:(?!(?:r|rPr|fldChar|bookmarkStart|bookmarkEnd|proofErr)[\s/>])/.test(xml.slice(separate, end).replace(/<w:rPr>[\s\S]*?<\/w:rPr>/g, ''))
      // Writer has no field in both, and would write our words as never deleted. One with others inside is put back by its mark.
      if (empty && !inner && lostWithoutResult(code) && depthAt() > 1) return
      if (empty && !inner && isContents(code)) return unseen() // Writer has no empty list
      const shown = empty && !inner && shownByCode(code)
      if (shown) return carry(end, 'q', resultFor(shown, formatAt(xml, start.at), deleted))
      // Writer finishes one with others in its code in its own way: what is inside it comes out as text.
      if (separate < 0 ? lostWithoutResult(code) || (inner && !LIVE.has(type)) : empty && (isSymbol(code) || (inner && !LIVE.has(type) && depthAt()))) return unseen()
    }
    if (!type || separate < 0) return
    const result = xml.slice(separate, end)
    const named = comment ? -1 : nameMarkAt(type, pieces)
    if (named >= 0) edits.push([named, named, '_awd'])
    if (type === 'SEQ' && !comment && !inner) edits.push(...readableSequence(pieces))
    if (LIVE.has(type) && !(comment && type !== 'HYPERLINK' && type !== 'ADDIN') && !(REFERENCES.has(type) && (locked || /<\/w:p>/.test(result)))) return
    if (/<w:(?:object|drawing|pict)\b/.test(result)) return
    if (inner) carry(separate, 'x')
    else edits.push([where, where, xml[where] === ' ' ? ' ADDIN awd' + lock : `ADDIN awd${lock} `])
  }
  const tokens = /<!--[\s\S]*?-->|<!\[CDATA\[[\s\S]*?\]\]>|<w:fldChar\b[^>]*?w:fldCharType="(begin|separate|end)"[^>]*>|<w:(?:instrText|delInstrText)\b[^>]*?(?:\/>|>([^<]*)(?=<))|<w:fldSimple\b([^>]*?\sw:instr=")([^"]*)"[^>]*?(\/?)>|<\/w:fldSimple>/g
  for (let m; (m = tokens.exec(xml));) {
    const field = open.at(-1), [token, kind, code, attributes, instruction, empty] = m
    if (kind === 'begin' || attributes !== undefined) {
      if (field && field.separate < 0) field.inner = true
      if (empty) continue
      const simple = attributes !== undefined
      // A field inside another one's code belongs to that code.
      open.push({ from: m.index, code: simple ? instruction.replaceAll('&quot;', '"') : '', where: simple ? m.index + '<w:fldSimple'.length + attributes.length : -1, start: {}, tags: [[m.index, tokens.lastIndex]], pieces: simple ? [{ at: m.index + '<w:fldSimple'.length + attributes.length, text: instruction }] : [], inner: false, locked: LOCK.test(token), separate: simple ? tokens.lastIndex : -1, within: field ? field.within || field.separate < 0 : false })
    } else if (code !== undefined) {
      if (!field || field.separate >= 0) continue
      field.tags.push([m.index, xml.indexOf('>', tokens.lastIndex) + 1])
      field.start.at ??= m.index
      if (field.where < 0 && code.trim()) field.where = m.index + token.indexOf('>') + 1
      field.code += code.replaceAll('&quot;', '"')
      field.pieces.push({ at: m.index + token.indexOf('>') + 1, text: code })
    } else if (kind === 'separate') { if (field) { field.separate = m.index; field.tags.push([m.index, tokens.lastIndex]) } }
    else if (kind === 'end' || token === '</w:fldSimple>') {
      if (field) { open.pop(); field.tags.push([m.index, tokens.lastIndex]); if (!field.within) { decide(field, m.index); if (field.inner && !whole) left.push(xml.slice(field.from, tokens.lastIndex)) } }
    }
  }
  if (!edits.length) return original
  edits.sort((a, b) => a[0] - b[0])
  let out = '', at = 0
  for (const [from, to, value] of edits) {
    if (from < at) continue // inside a field that is carried whole
    out += xml.slice(at, from) + value
    at = to
  }
  return out + xml.slice(at)
}

/** How many codes in an export of the engine bring words or pictures along that stood in the code of the opened file. */
export const carriedWords = xml => [...xml.matchAll(/ADDIN\s+awdl?([wxq])\s+([^<\s]*)/g)].filter(([, kind, data]) => kind === 'w' || hasPictures(data, encode)).length

const OURS = /^\s*ADDIN awd[xwq] /
const CODES = /(<w:(?:instrText|delInstrText)\b[^>]*>)([^<]*)|(<w:fldSimple\b[^>]*?\sw:instr=")([^"]*)/g
// The lock goes back on the begin mark of the field the code belongs to: the innermost open
// one, or the first of several with no code between them, as Writer writes the field that
// opens a link (see below).
function restoreLocks(xml) {
  if (!xml.includes('ADDIN awdl')) return xml
  const open = [], edits = []
  for (const m of xml.matchAll(/<w:fldChar\b[^>]*?w:fldCharType="(begin|end)"|<w:(?:instrText|delInstrText)\b[^>]*>(\s*ADDIN awdl)?|<w:fldSimple\b[^>]*?\sw:instr="\s*(ADDIN awdl)/g)) {
    const end = m.index + m[0].length
    if (m[3]) edits.push([m.index + '<w:fldSimple'.length, end - 1])
    else if (m[1] === 'begin') open.push({ at: m.index + '<w:fldChar'.length, code: false })
    else if (m[1]) open.pop()
    else if (open.length) {
      let i = open.length - 1
      if (m[2]) {
        while (i && !open[i].code && !open[i - 1].code) i--
        edits.push([open[i].at, end - 1])
      }
      open[i].code = true
    }
  }
  let out = '', at = 0
  for (const [begin, letter] of edits) {
    const kept = LOCK.test(xml.slice(begin, xml.indexOf('>', begin)))
    out += xml.slice(at, begin) + (kept ? '' : ' w:fldLock="true"') + xml.slice(begin, letter)
    at = letter + 1
  }
  return out + xml.slice(at)
}

/** A carried code as elements again, `element` being the kind of code text it was found in. */
function ownElements(data, element) {
  const deleted = element === 'delInstrText'
  return decode(data.trim()).replace(REVISED, '')
    .replace(/(<\/?w:)(?:t|delText)(?=[\s/>])/g, deleted ? '$1delText' : '$1t')
    .replace(/(<\/?w:)(?:instrText|delInstrText)(?=[\s/>])/g, deleted ? '$1delInstrText' : '$1instrText')
    // Writer has numbered its bookmarks anew: keep clear of those.
    .replace(/(<w:bookmark(?:Start|End)\b[^>]*?\sw:id=")(\d+)"/g, (match, before, id) => `${before}${1e7 + Number(id) % 1e7}"`)
}

// Takes out the results we made. One the user changed stays, as the user's words.
const releaseShown = (xml, unreadable) => !xml.includes('ADDIN awdq') ? xml : xml.replace(/<w:(instrText|delInstrText)\b([^>]*)>(\s*)ADDIN awdq ([^<]*)<\/w:\1>((?:(?!<w:fldChar\b[^>]*?w:fldCharType="(?:begin|end)")[\s\S])*)(?=<w:fldChar\b[^>]*?w:fldCharType="(begin|end)")/g, (all, element, attributes, space, data, rest, next) => {
  let own
  try { own = ownElements(data, element) } catch (error) { return `<w:${element}${attributes}>${space}${unreadable(data, 'q', error)}</w:${element}>${rest}` }
  const code = [...own.matchAll(/<w:(?:instrText|delInstrText)\b[^>]*>([^<]*)</g)].map(m => m[1]).join('')
  if (next === 'end' && untouchedResult(rest, rest.includes(UNSEEN) ? { text: UNSEEN } : shownByCode(code), element === 'delInstrText')) return own
  return own.replace(/<w:fldChar\b[^>]*?w:fldCharType="separate"[^>]*?(?:\/>|><\/w:fldChar>)/, '') + rest.replaceAll(UNSEEN, '')
})

/** `unreadable` gets a code that cannot be read back, its kind and the error, and returns what to write; without it that throws. */
export function releaseFieldText(xml, unreadable = (code, kind, error) => { throw error }) {
  if (hasNameMark(xml)) xml = xml.replace(CODES, (all, tag = '', code = '', simple = '', instruction = '') => tag + simple + releaseNames(code + instruction))
  xml = releaseShown(joinRevisions(gathered(restoreLocks(xml)), field => OURS.test(field.code), code => / awd[xq] /.test(code) && code.includes(' ' + encode(REVISED))), unreadable)
  return splitParagraphs(xml.replace(/(<w:fldSimple\b[^>]*?\sw:instr="\s*)ADDIN awd /g, '$1').replace(/<w:(instrText|delInstrText)\b([^>]*)>(\s*)ADDIN awd([xw]?) ([^<]*)<\/w:\1>((?:(?!<w:(?:fldChar|instrText|delInstrText)\b)[\s\S])*?<w:fldChar\b[^>]*?w:fldCharType="separate"[^>]*?(?:\/>|><\/w:fldChar>))?/g, (all, element, attributes, space, kind, data, rest = '') => {
    if (!kind) return `<w:${element}${attributes}>${space}${data}</w:${element}>${rest}`
    let own
    try { own = ownElements(data, element) } catch (error) { return `<w:${element}${attributes}>${space}${unreadable(data, kind, error)}</w:${element}>${rest}` }
    // Writer gives every field a result part; one carried whole has its own.
    return own + (kind === 'w' ? rest.replace(/<w:fldChar\b[^>]*>(?:<\/w:fldChar>)?$/, '') : rest)
  }))
}

/** For a copy when releaseFields fails: a code that cannot be read back is left out, and the words the field shows stay. Throws when words were in the code. */
export function withoutFieldMarks(xml) {
  const plain = releaseFieldText(xml, (code, kind, error) => { if (kind === 'w') throw error; return 'ADDIN' })
  return plain.replace(CODES, (all, tag = '', code = '', simple = '', instruction = '') => tag + simple + (code + instruction).replace(/ADDIN\s+awdl?([xwq]?)[^<"]*/g, (all, kind) => { if (kind === 'w') throw Error('Words in a code that cannot be read'); return 'ADDIN' }))
}

async function rewriteParts(zip, bytes, rewrite, names) {
  let changed = false
  for (const entry of Object.values(zip.files)) {
    if (!PARTS.test(entry.name)) continue
    const xml = await entry.async('string'), next = await rewrite(xml, entry.name)
    if (next === xml) continue
    zip.file(entry.name, next)
    names?.add(entry.name)
    changed = true
  }
  return changed ? zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' }) : bytes
}

async function holdPart(zip, xml, name, sequences, left) {
  const wanted = new Set(), first = [], unheld = []
  let held = holdFieldText(xml, name, first, { wanted, left: unheld })
  if (wanted.size) {
    unheld.length = 0
    held = holdFieldText(xml, name, [], { pictures: await readPictures(zip, name, wanted), left: unheld })
  }
  sequences?.push(...first)
  left?.push(...unheld)
  return held
}

/** The names, for the baseline, of the fields with others in their code that go to the engine as they are; `parts` are those that have such fields at all. */
export async function unheldFields(zip, parts) {
  const left = []
  for (const name of parts) await holdPart(zip, await zip.file(name).async('string'), name, null, left)
  return left.length ? nestedFields(left, await allParts(zip)) : []
}
export const allParts = zip => Promise.all(Object.values(zip.files).filter(entry => PARTS.test(entry.name)).map(entry => entry.async('string')))

/** The bytes for the editor. The very same bytes when there is nothing to hold, or the file is not a docx. `opening.fixedNumbers` gets the names of the numberings F9 must leave alone. */
export async function holdFields(bytes, opening = {}) {
  const head = bytes instanceof ArrayBuffer ? new Uint8Array(bytes, 0, Math.min(2, bytes.byteLength)) : bytes
  if (head?.[0] !== 0x50 || head?.[1] !== 0x4b) return bytes
  try {
    const zip = await JSZip.loadAsync(bytes)
    if (!zip.file('word/document.xml')) return bytes
    const sequences = [], comments = zip.file(COMMENTS) && await zip.file('word/document.xml').async('string')
    const held = await rewriteParts(zip, bytes, (xml, name) => holdPart(zip, holdBindings(comments && name === COMMENTS ? holdComments(xml, comments) : xml), name, sequences))
    opening.fixedNumbers = uncountedNames(sequences)
    return held
  } catch (error) {
    console.warn('[docx-fields] Opening without holding field texts:', error)
    return bytes
  }
}

/** The exported bytes without our marks, `opened` being what readDocxBaseline knows of the opened file; `zip` is their opened package and is brought along, `rewritten` gets the names of the parts that changed. Throws when a code cannot be read back or a mark is left. */
export async function releaseFields(zip, bytes, opened, rewritten) {
  const main = zip.file(COMMENTS) && await zip.file('word/document.xml')?.async('string') || ''
  return rewriteParts(zip, bytes, async (raw, name) => {
    const xml = releaseBindings(raw), fields = await placePictures(zip, name, restoreNumberings(restoreEntries(releaseFieldText(isHeaderPart(name) ? restoreHeaderWraps(xml, opened) : xml), name, opened), name, opened)), own = name === COMMENTS ? releaseComments(fields, opened, main) : fields
    if (hasNameMark(own) && [...own.matchAll(CODES)].some(([code]) => hasNameMark(code))) throw Error('A name mark is left')
    if (/<w:(?:instrText|delInstrText)\b[^>]*>[^<]*ADDIN\s+awd|\sw:instr="[^"]*ADDIN\s+awd|<awd:/.test(own)) throw Error('A field mark is left')
    return own
  }, rewritten)
}

// The same Writer defect in every other form (dev-board#3118). The field that
// opens a link is finished only after the next run P has been written, so P's
// words lie inside the field code, where no reader shows them, and the rest of
// the field takes P's format and revision:
//   link [W1 BEGIN [W2 P rest-of-field …   ->   link [W1 BEGIN rest-of-field] [W2 P …
// Move only that rest back, give it BEGIN's format and W1's kind of text, and
// close W1 (an insertion/deletion Writer left open). P, W2 and all that follows
// stay as they are. P is one run of plain characters, the BEGIN of the next
// field, or floating pictures and shapes (the rest then has the format of what
// follows them). Anything else returns null or stays as it is, for the check to refuse.
// A note mark, inline picture or formula as P is refused too: Writer then writes it
// again with every following run, so moving the field alone would add copies.
const FORMAT = String.raw`<w:rPr/>|<w:rPr>(?:(?!<w:rPrChange|</w:rPr>)[\s\S])*(?:<w:rPrChange\s(?:(?!</w:rPrChange>)[\s\S])*</w:rPrChange>)?</w:rPr>`
const CHARACTERS = String.raw`<w:(?:t|delText)(?:\s[^>]*)?>[^<]*</w:(?:t|delText)>|<w:(?:t|tab|br|cr|noBreakHyphen|softHyphen|sym|ptab)(?:\s[^>]*)?/>`
const fieldRun = content => new RegExp(`<w:r>(${FORMAT})?(?:${content})</w:r>`, 'y')
const fieldChar = kind => fieldRun(`<w:fldChar w:fldCharType="${kind}"(?:/>|></w:fldChar>)`)
const FIELD = {
  link: /<w:hyperlink(?:\s[^>]*)?>/y,
  change: /<w:(ins|del)\s[^>]*>/y,
  anchor: /<w:(?:bookmarkStart|bookmarkEnd|commentRangeStart|commentRangeEnd)\s[^>]*\/>/y,
  begin: fieldChar('begin'), separate: fieldChar('separate'), end: fieldChar('end'),
  code: fieldRun(String.raw`(?:<w:(?:instrText|delInstrText)(?:\s[^>]*)?>[^<]*</w:(?:instrText|delInstrText)>|<w:tab/>)+`),
  words: fieldRun(`(?:${CHARACTERS})+`),
  result: fieldRun(`(?:${CHARACTERS})*`),
  float: fieldRun(['<w:drawing><wp:anchor', '<mc:AlternateContent(?: [^>]*)?><mc:Choice [^>]*><w:drawing><wp:anchor']
    .map((open, i) => String.raw`${open}\s(?:(?!<w:(?:r|p|fldChar)[\s/>]|<mc:AlternateContent[\s>]|</w:r>)[\s\S])*${['</w:drawing>', '</mc:AlternateContent>'][i]}`).join('|')),
}
export function repairFieldStart(xml, deadline = Date.now() + 1500) {
  if (Date.now() >= deadline || xml.indexOf('xmlns:w=') !== xml.lastIndexOf('xmlns:w=') || !xml.includes('xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"')) return null
  let at = 0, copied = 0
  const take = name => {
    const pattern = FIELD[name]
    pattern.lastIndex = at
    const match = pattern.exec(xml)
    if (match) at = pattern.lastIndex
    return match
  }
  const pieces = []
  for (let start = xml.indexOf('<w:hyperlink'); start >= 0; start = xml.indexOf('<w:hyperlink', start + 1)) {
    if (Date.now() >= deadline) return null
    at = start
    if (!take('link')) continue
    while (take('anchor'));
    const outer = take('change')
    while (take('anchor'));
    const begin = take('begin')
    if (!begin) continue
    const head = at
    while (take('anchor'));
    const inner = take('change')
    while (take('anchor'));
    const next = take('begin')
    const float = !next && !outer && !inner && take('float')
    while (float && take('float'));
    const words = next || float || take('words')
    if (!words && (!outer || inner)) continue // already whole, or not this defect
    const rest = at, parts = [take('code')]
    if (!parts[0]) continue
    for (let part; (part = take('code'));) parts.push(part)
    const separate = take('separate')
    if (separate) {
      parts.push(separate)
      for (let part; (part = take('result'));) parts.push(part)
    }
    parts.push(take('end'))
    if (!parts.at(-1)) continue
    const tail = at, format = parts[0][1] || '', field = xml.slice(rest, tail)
    if (parts.some(part => (part[1] || '') !== format)) continue
    REPEATED.lastIndex = at
    if (float && REPEATED.test(xml)) continue
    if (!float && words && format !== (words[1] || '').replace(/<w:rPrChange\s[\s\S]*<\/w:rPrChange>/, '')) continue
    // Text inside a deletion has its own element names; a mix is not this defect.
    if (inner?.[1] === 'del' ? /<w:(?:t|instrText)[\s>]/.test(field) : /<w:del(?:Text|InstrText)[\s>]/.test(field)) continue
    if (next && !take('code')) continue
    if (!words && !xml.startsWith('</w:hyperlink>', tail)) continue
    const metadata = tag => tag[0].replace(/\s+w:id="\d+"/, '')
    if (outer && outer[1] === inner?.[1] && metadata(outer) !== metadata(inner)) return null
    // Writer may also have pulled the following link inside this one: its range is unknown.
    const nested = xml.indexOf('<w:hyperlink', start + 1), close = xml.indexOf('</w:hyperlink>', start)
    if (nested >= 0 && nested < close) return null
    const moved = parts.map(part => part[0].replace(part[1] ? '<w:r>' + part[1] : '<w:r>', () => '<w:r>' + (begin[1] || ''))).join('')
      .replace(/(<\/?w:)(?:t|delText)(?=[\s>])/g, outer?.[1] === 'del' ? '$1delText' : '$1t')
      .replace(/(<\/?w:)(?:instrText|delInstrText)(?=[\s>])/g, outer?.[1] === 'del' ? '$1delInstrText' : '$1instrText')
    pieces.push(xml.slice(copied, head), moved, outer ? `</w:${outer[1]}>` : '', xml.slice(head, rest))
    copied = tail
  }
  if (!pieces.length || Date.now() >= deadline) return null
  pieces.push(xml.slice(copied))
  return pieces.join('')
}

// Document content between a field's begin and separate marks is invisible in
// every reader. Whatever wrote it there, saving it loses words without a trace.
// Only the innermost open field counts: a nested field's result is normal there.
// A code may start with a field; it is the defect above only at the start of a link.
// found() names each place by its code and the words in it, so that a save can
// tell what it lost itself from what the opened file already had.
const WORD = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const CONTENT = new Set(['t', 'delText', 'sym', 'cr', 'noBreakHyphen', 'softHyphen', 'ptab', 'drawing', 'pict', 'object', 'footnoteReference', 'endnoteReference', 'commentReference'])
export function fieldCodeCheck() {
  const entries = []
  let numbered = false, contents = false, nested = false // is there a SEQ, a table of contents, or a field in the code of another
  let open = [], reading = '', link = false // link: nothing but its tag has been read
  const lost = new Set()
  const lose = (field, what) => { if (what) field.lost += '<' + what + '>'; lost.add(field) }
  return {
    // Index and contents entries, by their codes, for restoreEntries.
    entries: part => entryNames(part, entries),
    numbered: () => numbered,
    nested: () => nested,
    contents: () => contents,
    found() {
      const seen = new Map()
      return [...lost].map(({ lost, code }) => {
        const name = 'field:' + (lost + '|' + code).replace(/\s+/g, ''), count = (seen.get(name) || 0) + 1
        seen.set(name, count)
        // A copied field that starts with a field is as good as the first; lost words count each time.
        return lost === '<field>' ? name : name + '#' + count
      })
    },
    onText(text) {
      const field = open.at(-1)
      if (!reading || !field) return
      if (reading === 'words') { if (field.state) field.lost += text; return }
      for (let i = open.length - 1; i >= 0 && open[i].state; i--) open[i].code += text
    },
    onTag(tag) {
      reading = ''
      const field = open.at(-1) // state: 'new' (no instruction yet), 'code' or '' (result)
      if (tag.uri !== WORD) {
        if (tag.local === 'oMath' && field?.state) lose(field, 'oMath')
        return
      }
      const name = tag.local
      if (name === 'hyperlink') link = true
      if (name === 'fldSimple') {
        if (field?.state) nested = true
        for (const { local, value } of Object.values(tag.attributes)) if (local === 'instr') {
          if (isNumbering(value)) numbered = true
          if (isContents(value)) contents = true
        }
      }
      if (name === 'fldChar') {
        const kind = Object.values(tag.attributes).find(a => a.local === 'fldCharType')?.value
        if (kind === 'begin') {
          if (field?.state === 'new' && field.link) lose(field, 'field')
          if (field) field.outer = true
          if (field?.state) nested = true
          open.push({ state: 'new', code: '', lost: '', link })
          link = false
        } else if (kind === 'separate' && field) field.state = ''
        else if (kind === 'end') {
          const done = open.pop()
          if (done && !done.outer) entries.push(done.code)
          if (done && isNumbering(done.code)) numbered = true
          if (done && isContents(done.code)) contents = true
        }
      } else if (name === 'footnote' || name === 'endnote' || name === 'comment') open = [] // a field never spans two notes
      else if (name === 'instrText' || name === 'delInstrText') {
        reading = 'code'
        if (field?.state) field.state = 'code'
      } else if (CONTENT.has(name) || name === 'tab' || name === 'br') {
        link = false
        if (!field?.state || (!CONTENT.has(name) && field.state !== 'new')) return
        reading = name === 't' || name === 'delText' ? 'words' : ''
        lose(field, reading ? '' : name) // the words themselves come in onText
      }
    },
  }
}
