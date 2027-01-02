// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import JSZip from 'jszip'
import { SaxesParser } from 'saxes'
import { findStuckLink } from './docxStuckLink.js'
import { rewriteEntry, showRevisionsInWord } from './docxAppProps.js'
import { connectData, connectDataIn, dataNames, isDataName, releaseBindings } from './docxCustomData.js'
import { allParts, carriedWords, fieldCodeCheck, releaseFields, repairFieldStart, unheldFields, withoutFieldMarks } from './docxFieldText.js'
import { isNestedName, placePictures, tornField } from './docxFieldCode.js'
import { isHeaderPart, headerWraps, withoutWrapMarks } from './docxHeaderWraps.js'
import { numberingNames } from './docxFieldNames.js'
import { controlKinds, ordinaryControls } from './docxControlKinds.js'
import { dateNames, standardDates } from './docxDateControls.js'
import { withoutDirections } from './docxBoxLook.js'
import { CELL_PARTS, cellNames, cellRestorer, cellWatch, isCellName } from './docxCellMargins.js'
import { isPageName, pageNames, pageRestorer, pageWatch } from './docxPageFormats.js'
import { contentsNames, isContentsName, restoreContents } from './docxContents.js'
import { commentLines, isLinesName } from './docxListComments.js'
import { withoutNumbers } from './docxFormulas.js'
import { shareUnwritten, watchUnwritten, withoutUnwritten } from './docxUnwrittenHeaders.js'

export const INVALID_DOCX = 'DOCX_INVALID_XML'
const CONTENT_TYPES = 'http://schemas.openxmlformats.org/package/2006/content-types'
const xmlType = type => /(?:\+xml|\/xml)$/i.test(type || '')
// Writer generates these core streams (DocxExport + DocxAttributeOutput).
// customXml, VML, themes, properties and other carried data are diagnostic only.
const coreName = '(?:document|footnotes|endnotes|comments|styles|numbering|settings|fontTable|header\\d+|footer\\d+)\\.xml'
const corePart = new RegExp('^(?:\\[Content_Types\\]\\.xml|_rels/\\.rels|word/' + coreName + '|word/_rels/' + coreName + '\\.rels)$')

// At a new hyperlink LO defers EndField_Impl to the following run. It writes
// that run's text BEFORE the deferred field instruction/result, and skips a
// redline close while m_bWritingField is true. Merely closing the wrapper loses
// the following text when revisions are rejected (it becomes field code).
// Recover ONLY a PAGE field at the link start, followed by deleted text with
// identical revision metadata: finish the field before that text, and close
// its first wrapper. All existing tokens, styles and metadata remain intact.
// Other field kinds, notes, mixed revisions or structures are not inferred.
export function repairDeletedFieldStart(xml, deadline = Date.now() + 1500) {
  if (Date.now() >= deadline || xml.indexOf('xmlns:w=') !== xml.lastIndexOf('xmlns:w=') || !xml.includes('xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"')) return null
  const run = String.raw`<w:r>(?:<w:rPr>(?:(?!</?w:r\b)[\s\S])*?</w:rPr>)?`
  const text = run + String.raw`<w:delText(?:\s[^>]*)?>[^<]*</w:delText></w:r>`
  const character = kind => run + `<w:fldChar w:fldCharType="${kind}"(?:/>|></w:fldChar>)</w:r>`
  const instruction = run + String.raw`<w:delInstrText(?:\s[^>]*)?>\s*PAGE\s*</w:delInstrText></w:r>`
  const complete = new RegExp('^(<w:hyperlink\\s[^>]*>)(<w:del\\s[^>]*>)(' + character('begin') + ')(<w:del\\s[^>]*>)((?:' + text + ')*)(' + instruction + character('separate') + text + character('end') + ')</w:del>')
  // If the entire link is just the deleted PAGE field, its own deleted
  // instruction/result also prove the end of the missing wrapper.
  const whole = new RegExp('^(<w:hyperlink\\s[^>]*><w:del\\s[^>]*>' + character('begin') + instruction + character('separate') + text + character('end') + ')(?=</w:hyperlink>(?!</w:del>))')
  const pieces = []
  let start = xml.indexOf('<w:hyperlink'), copied = 0
  while (start >= 0) {
    if (Date.now() >= deadline) return null
    const next = xml.indexOf('<w:hyperlink', start + 1)
    const end = next < 0 ? xml.length : next
    const original = xml.slice(start, end)
    // Anchor once per disjoint link segment. An unterminated attribute must
    // never make a global expression rescan the remaining document per link.
    let repaired = original.replace(complete, (all, hyperlink, first, begin, second, following, field) => {
      const metadata = tag => tag.replace(/\s+w:id="\d+"/, '')
      if (metadata(first) !== metadata(second) || !/\sw:id="\d+"/.test(first) || !/\sw:id="\d+"/.test(second)) return all
      return hyperlink + first + begin + '</w:del>' + second + field + following + '</w:del>'
    })
    if (repaired === original) repaired = original.replace(whole, '$1</w:del>')
    if (repaired !== original) {
      pieces.push(xml.slice(copied, start), repaired)
      copied = end
    }
    start = next
  }
  if (!pieces.length || Date.now() >= deadline) return null
  pieces.push(xml.slice(copied))
  const repaired = pieces.join('')
  return Date.now() >= deadline ? null : repaired
}

// The other Writer defect emits adjacent hyperlink/deletion closes in reverse
// order. Only swap those two tokens when the open-element stack proves it:
// both ranges end at exactly the same position, with no content moved at all.
// Leave other mismatches to the save guard, rather than inventing a structure.
export function repairCrossedDeletionEnd(xml, deadline = Date.now() + 1500) {
  if (Date.now() >= deadline || xml.indexOf('xmlns:w=') !== xml.lastIndexOf('xmlns:w=') || !xml.includes('xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"')) return null
  const stack = [], pieces = []
  let cursor = 0, copied = 0
  while (true) {
    if (Date.now() >= deadline) return null
    const start = xml.indexOf('<', cursor)
    if (start < 0) break
    // A single forward scan, including unterminated comments/quotes: searching
    // again at every '<' in a malformed part would take quadratic time.
    const delimiter = xml.startsWith('<!--', start) ? '-->' : xml.startsWith('<![CDATA[', start) ? ']]>' : xml.startsWith('<?', start) ? '?>' : null
    if (delimiter) {
      const end = xml.indexOf(delimiter, start + 2)
      if (end < 0) return null
      cursor = end + delimiter.length
      continue
    }
    let end = start + 1, quote = null
    for (; end < xml.length; end++) {
      if ((end & 16383) === 0 && Date.now() >= deadline) return null
      const c = xml[end]
      if (quote) { if (c === quote) quote = null }
      else if (c === '"' || c === "'") quote = c
      else if (c === '>') break
      else if (c === '<') return null
    }
    if (end === xml.length) return null
    cursor = end + 1
    const tag = xml.slice(start, cursor)
    const name = tag.match(/^<\/?([^\s/>]+)/)?.[1]
    if (!name || tag.startsWith('<!')) return null
    if (tag.startsWith('</')) {
      if (stack.at(-1) !== name) {
        const next = '</w:del>'
        if (tag !== '</w:hyperlink>' || stack.at(-1) !== 'w:del' || stack.at(-2) !== 'w:hyperlink' || !xml.startsWith(next, cursor)) return null
        pieces.push(xml.slice(copied, start), next, tag)
        cursor += next.length
        copied = cursor
        stack.pop(); stack.pop()
      } else stack.pop()
    } else if (!tag.endsWith('/>')) stack.push(name)
  }
  if (stack.length || !pieces.length || Date.now() >= deadline) return null
  pieces.push(xml.slice(copied))
  const repaired = pieces.join('')
  return Date.now() >= deadline ? null : repaired
}

// In a table of contents or of figures whose link text has theme fonts, LO writes a theme font twice in one w:rFonts, and
// an attribute may stand there only once. The second one goes when it says exactly the same; two that differ stay refused.
export function repairRepeatedFont(xml) {
  return xml.replace(/<w:rFonts\s[^<>]*>/g, tag => {
    const seen = new Set()
    return tag.replace(/\s+([\w:]+="[^"]*")/g, (all, attribute) => seen.has(attribute) ? '' : (seen.add(attribute), all))
  })
}

function repairText(entry, deadline) {
  return new Promise(resolve => {
    const stream = entry.internalStream('string')
    let text = '', finished = false
    const end = value => { if (!finished) { finished = true; clearTimeout(timer); stream.pause(); resolve(value) } }
    const timer = setTimeout(() => end(null), Math.max(0, deadline - Date.now()))
    stream.on('data', chunk => {
      if (finished) return
      if (Date.now() >= deadline) end(null)
      else text += chunk
    }).on('end', () => end(text)).on('error', () => end(null)).resume()
  })
}

// SAX, not a DOM: a long document costs only the current inflate chunk and element stack.
// No DTD/entity resolution or external reads. Unsupported checks fail open, with a log.
function checkPart(entry, deadline, onTag, onText, onClose, onCdata) {
  return new Promise((resolve, reject) => {
    const parser = new SaxesParser({ xmlns: true, position: false })
    const stream = entry.internalStream('uint8array')
    let finished = false, decoder, invalid = false
    const end = (error, valid) => {
      if (finished) return
      finished = true; clearTimeout(timer); stream.pause()
      if (error) reject(error); else resolve(valid)
    }
    const timer = deadline < Infinity && setTimeout(() => end(Error('XML check timed out')), Math.max(0, deadline - Date.now()))
    parser.on('error', () => { invalid = true })
    parser.on('doctype', () => { throw Error('DTD is outside the save check') })
    if (onTag) parser.on('opentag', onTag)
    if (onText) parser.on('text', onText)
    if (onClose) parser.on('closetag', onClose)
    if (onCdata) parser.on('cdata', onCdata)
    stream.on('data', chunk => {
      if (finished) return
      try {
        if (Date.now() >= deadline) throw Error('XML check timed out')
        if (!decoder) {
          if ((chunk[0] === 0 && chunk[1] === 0) || (chunk[2] === 0 && chunk[3] === 0)) throw Error('Unsupported XML encoding')
          const little = (chunk[0] === 0xff && chunk[1] === 0xfe) || (chunk[0] === 0x3c && chunk[1] === 0)
          const big = (chunk[0] === 0xfe && chunk[1] === 0xff) || (chunk[0] === 0 && chunk[1] === 0x3c)
          const declaration = !little && !big && new TextDecoder('ascii').decode(chunk.subarray(0, 256)).match(/^\s*<\?xml\s[^?]*encoding=["']([^"']+)["']/)
          decoder = new TextDecoder(little ? 'utf-16le' : big ? 'utf-16be' : declaration ? declaration[1] : 'utf-8', { fatal: true })
        }
        let text
        try { text = decoder.decode(chunk, { stream: true }) }
        catch (error) { if (error instanceof TypeError) { end(null, false); return } throw error }
        parser.write(text)
        if (invalid) end(null, false)
      } catch (error) { end(error) }
    }).on('error', error => end(error)).on('end', () => {
      if (finished) return
      try {
        let tail = ''
        try { tail = decoder ? decoder.decode() : '' }
        catch (error) { if (error instanceof TypeError) { end(null, false); return } throw error }
        parser.write(tail).close()
        if (Date.now() >= deadline) throw Error('XML check timed out')
        end(null, !invalid)
      } catch (error) { end(error) }
    }).resume()
  })
}

// Capture only names, never retain the opened document's bytes: the parts whose XML
// was already broken, the field codes that already had words in them, and the codes
// of its index entries, numberings, page numbers, tables of contents, tables without cell margins, date controls, the kinds of all controls, and the fields within fields that the engine gets as they are. null means the
// baseline could not be checked: a later save must not guess that damage is new.
// Page number formats, those tables and the data of bound controls are read all the same, however long that takes, for without them a save
// would change the numbers, lines and what is shown without a word: such a set is marked `unread`, and counts as null for the rest.
export async function readDocxBaseline(bytes, { budgetMs = 1500, log = console.warn } = {}) {
  const inherited = new Set(), deadline = Date.now() + budgetMs
  let zip = null
  try {
    const header = bytes instanceof ArrayBuffer ? new Uint8Array(bytes) : bytes
    if (header?.[0] !== 0x50 || header?.[1] !== 0x4b) return inherited // legacy/non-ZIP input
    zip = await JSZip.loadAsync(bytes)
    if (!zip.file('word/document.xml')) return inherited
    const paged = [], nested = [], cells = cellWatch()
    let sections = []
    for (const entry of Object.values(zip.files)) {
      if (entry.dir || !corePart.test(entry.name)) continue
      const fields = fieldCodeCheck(), pages = pageWatch(), both = watchers(entry.name, pages, cells)
      let listed = false, dated = false, controls = false // may a CDATA section hold the code of a table of contents
      if (!await checkPart(entry, deadline, tag => { fields.onTag(tag); both.onTag(tag); dated ||= tag.name === 'w:date'; controls ||= tag.name === 'w:sdtPr' }, text => { fields.onText(text); both.onText(text) }, both.onClose, text => { listed ||= /TOC|TOA|INDEX/i.test(text) })) inherited.add(entry.name)
      for (const place of [...fields.found(), ...fields.entries(entry.name)]) inherited.add(place)
      if (dated) for (const control of dateNames(await entry.async('string'))) inherited.add(control)
      if (controls) for (const kind of controlKinds(await entry.async('string'))) inherited.add(kind)
      if (isHeaderPart(entry.name)) for (const wrap of headerWraps(await entry.async('string'))) inherited.add(wrap)
      if (fields.numbered()) for (const place of numberingNames(entry.name, await entry.async('string'))) inherited.add(place)
      if (pages.paged()) paged.push(entry.name)
      if (fields.nested()) nested.push(entry.name)
      if (entry.name === 'word/document.xml') sections = pages.sections
      if ((fields.contents() || listed) && entry.name === 'word/document.xml') {
        const xml = await entry.async('string'), comments = await zip.file('word/comments.xml')?.async('string')
        for (const place of [...contentsNames(xml), ...(comments ? commentLines(comments, xml) : [])]) inherited.add(place)
      }
    }
    for (const place of [...await pageNames(zip, sections, paged), ...await unheldFields(zip, nested), ...cellNames(cells), ...await dataNames(zip)]) inherited.add(place)
    await watchUnwritten(inherited, zip, sections)
    if (await hasEmptyPicture(zip)) inherited.add(EMPTY_PICTURE)
    return inherited
  } catch (error) {
    log('[docx-save-check] Opened-file baseline unavailable: ' + String(error?.message || error))
    const own = zip && await ownOnly(zip).catch(() => null)
    const data = zip ? await dataNames(zip).catch(() => []) : []
    const empty = zip && await hasEmptyPicture(zip).catch(() => false)
    const merged = own || (data.length || empty ? new Set() : null)
    if (merged) {
      for (const place of data) merged.add(place)
      if (empty) merged.add(EMPTY_PICTURE)
    }
    return merged && Object.assign(merged, { unread: true })
  }
}
const watchers = (name, pages, cells) => !CELL_PARTS.has(name) ? pages : {
  onTag(tag) { pages.onTag(tag); cells.onTag(tag) }, onText(text) { pages.onText(text); cells.onText(text) }, onClose(tag) { pages.onClose(tag); cells.onClose(tag) },
}
// A frame for a picture, a chart or another object with nothing in it. The engine writes one in place of a picture that
// has no file in the document (dev-board#3237); it is sound XML, but Word does not open a file that has one.
const EMPTY_PICTURE = 'empty picture', emptyFrame = /<((?:[\w.-]+:)?graphicData)(?=[\s/>])[^>]*(?:\/>|>\s*<\/\1\s*>)/
const mayHavePictures = /^word\/(?!(?:styles|settings|webSettings|fontTable)\.xml$)[^/]+\.xml$/
async function hasEmptyPicture(zip) {
  for (const entry of Object.values(zip.files)) {
    if (mayHavePictures.test(entry.name) && emptyFrame.test(await entry.async('string'))) return true
  }
  return false
}
async function ownOnly(zip) {
  const paged = [], nested = [], cells = cellWatch()
  let sections = []
  for (const entry of Object.values(zip.files)) {
    if (entry.dir || !corePart.test(entry.name)) continue
    const pages = pageWatch(), fields = fieldCodeCheck(), both = watchers(entry.name, pages, cells)
    await checkPart(entry, Infinity, tag => { fields.onTag(tag); both.onTag(tag) }, text => { fields.onText(text); both.onText(text) }, both.onClose)
    if (pages.paged()) paged.push(entry.name)
    if (fields.nested()) nested.push(entry.name)
    if (entry.name === 'word/document.xml') sections = pages.sections
  }
  const own = new Set([...await pageNames(zip, sections, paged), ...await unheldFields(zip, nested), ...cellNames(cells)])
  return await watchUnwritten(own, zip, sections) || own.size ? own : null
}

/** One baseline for a comparison or merge of several files. Page number formats, headers, tables, bound data, fields within fields and lists such as a table of contents belong to one file: they count only if all had the same. */
const ofOneFile = name => isPageName(name) || isNestedName(name) || isCellName(name) || isContentsName(name) || isLinesName(name) || isDataName(name)
export function mergeBaselines(baselines) {
  if (baselines.includes(null)) return null
  const all = new Set(baselines.flatMap(names => [...names].filter(name => !ofOneFile(name) || baselines.every(other => other.has(name)))))
  shareUnwritten(all, baselines)
  return baselines.some(names => names.unread) ? Object.assign(all, { unread: true }) : all
}

const refused = (link, copy, reason) => ({ success: false, code: INVALID_DOCX, message: INVALID_DOCX, retryable: false, ...(link && { link }), ...(copy && { copy }), ...(reason && { reason }) })

/**
 * The refusal of a save that broke while our own marks were being taken out. The engine wrote it whole, so it goes along
 * as `copy`, for the user to keep: every word is in it, and what we changed for the engine stays changed, without its
 * marks. No copy when a core part of it is broken or has words in a field code, unless `baseline` says that the opened
 * file had that, or `checked` that `result` came through guardDocxExport, which has let it pass. `reason` names the cause
 * for the editor, which says for some that Word may not open the copy (WORD_MAY_NOT_OPEN in LibreOfficeEditor.vue).
 */
export async function refusedWithCopy({ bytes, revisionsHiddenInSettings }, { link, baseline, checked = false, reason } = {}) {
  let copy = null
  try {
    const zip = await JSZip.loadAsync(bytes), ends = []
    for (const entry of Object.values(zip.files)) {
      if (!corePart.test(entry.name)) continue
      if (/^word\/[^/]+\.xml$/.test(entry.name)) {
        const xml = await entry.async('string'), plain = withoutDirections(withoutNumbers(releaseBindings(await placePictures(zip, entry.name, withoutFieldMarks(isHeaderPart(entry.name) ? withoutWrapMarks(xml, baseline) : xml)))))
          .replace(/[\u2062-\u2064]/g, '')
          .replace(/<w:bookmarkStart\s[^>]*w:name="_awd[a-z]+_[^>]*\/>/g, tag => (ends.push(/w:id="(\d+)"/.exec(tag)?.[1]), ''))
        const ids = new Set(ends.splice(0))
        if (plain !== xml) zip.file(entry.name, plain.replace(/<w:bookmarkEnd\s[^>]*w:id="(\d+)"[^>]*\/>/g, (tag, id) => ids.has(id) ? '' : tag))
      }
      const fields = fieldCodeCheck()
      const valid = await checkPart(zip.file(entry.name), Infinity, fields.onTag, fields.onText)
      if (!checked && (valid ? fields.found().some(place => !baseline?.has(place)) : !baseline?.has(entry.name))) return refused(link, null, reason)
    }
    await connectData(zip, baseline, { copy: true }).catch(() => {})
    copy = await zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
    if (revisionsHiddenInSettings) copy = await showRevisionsInWord(copy)
  } catch (error) { console.warn('[docx-save-check] No copy:', error) }
  return refused(link, copy, reason)
}

/**
 * After utils/docxEngineShape.js has rewritten the parts `names` of a checked save: null, or the refusal. They are read
 * to the end, without a time limit. A fault that `result`, as checked, has too came through the check above, and is not its doing.
 */
export async function recheckRewritten(result, after, names) {
  const read = async (zip, name) => {
    const fields = fieldCodeCheck()
    return { valid: await checkPart(zip.file(name), Infinity, fields.onTag, fields.onText), lost: fields.found().length }
  }
  const zip = await JSZip.loadAsync(after)
  for (const name of names) {
    const now = await read(zip, name)
    if (now.valid && !now.lost) continue
    const then = await read(await JSZip.loadAsync(result.bytes), name)
    if (then.valid > now.valid || now.lost > then.lost) return refusedWithCopy(result, { checked: true })
  }
  return null
}

/** The result stays byte-identical unless an explicitly verified repair succeeds or it has headers the opened file has not. */
export async function guardDocxExport(result, { budgetMs = 1500, log = console.warn, baseline = new Set() } = {}) {
  if (!result?.success || !result.bytes) return result
  const deadline = Date.now() + budgetMs, opened = baseline
  if (baseline?.unread) baseline = null
  let knownInvalid = false, unchecked = false, bytes = result.bytes, repairedDocument = null
  // The parts releaseFields rewrote, and those that get their page number formats or cell margins back, are checked to the end; the
  // rest shares the time limit.
  const rewritten = new Set()
  // Set when the save has an empty picture that the opened file had not. Looked for whatever the time limit.
  let reason
  const blocked = async () => refusedWithCopy(result, { link: await findStuckLink(bytes), baseline, reason })
  // Without a baseline: was this part, which we rewrote, whole when the engine wrote it?
  const cameWhole = async name => rewritten.has(name) && baseline === null && checkPart((await JSZip.loadAsync(result.bytes)).file(name), Infinity)
  // Without a baseline: how many codes of a part we rewrote may have words in them. Those that travelled with a code were
  // in the opened file's. Past the time limit nobody can tell whether it had those too that the engine wrote there.
  const explained = async name => {
    const xml = await (await JSZip.loadAsync(result.bytes)).file(name).async('string'), before = fieldCodeCheck()
    if (Date.now() >= deadline) await checkPart(new JSZip().file(name, xml).file(name), Infinity, before.onTag, before.onText)
    return before.found().length + carriedWords(xml)
  }
  const output = async () => {
    const checked = (bytes = await withoutUnwritten(bytes, opened)) === result.bytes ? result : { ...result, bytes, size: bytes.length }
    return reason ? refusedWithCopy(checked, { checked: true, reason }) : checked
  }
  // What we wrote ourselves into a part that is only carried (bound data, document properties) has to be sound, too.
  const mustReject = name => corePart.test(name) ? baseline !== null && !baseline.has(name) : rewritten.has(name)
  // A copy of a field brings the words of its code along again: those count once.
  const losesWords = async (fields, name) => {
    const lost = fields.found().filter(place => !baseline?.has(place))
    if (!lost.length || !baseline || !rewritten.has(name) || !lost.every(place => baseline.has(place.replace(/#\d+$/, '#1')))) return lost.length > 0
    return !carriedWords(await (await JSZip.loadAsync(result.bytes)).file(name).async('string'))
  }
  const preserved = name => log('[docx-save-check] Keeping carried or previously unverified XML part: ' + name)
  let restore = null
  const ready = new Map() // the texts it has changed already, by part
  // Puts back what the opened file had in a part, if the part is then as sound as every part has to be.
  const restored = async (name, own) => {
    const check = fieldCodeCheck()
    if (!await checkPart(new JSZip().file(name, own).file(name), Infinity, check.onTag, check.onText) || await losesWords(check, name)) return false
    bytes = await rewriteEntry(bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes), name, () => own)
    if (name === 'word/document.xml') repairedDocument = own
    return true
  }
  // One part: the refusal, or null when it may go out, repaired or as it is.
  const refusal = async entry => {
    const fields = fieldCodeCheck(), core = corePart.test(entry.name)
    const own = rewritten.has(entry.name), limit = own ? Infinity : deadline
    if (ready.has(entry.name) && await restored(entry.name, ready.get(entry.name))) return null
    const valid = await checkPart(entry, limit, core && fields.onTag, core && fields.onText)
    const lost = await losesWords(fields, entry.name) && !(own && valid && baseline === null && fields.found().length <= await explained(entry.name))
    if (!valid || lost) {
      if (!lost && !mustReject(entry.name) && !await cameWhole(entry.name)) { preserved(entry.name); return null }
      knownInvalid = true
      const until = own ? Date.now() + Math.max(budgetMs, 1500) : deadline
      const written = await repairText(entry, until)
      if (!written) return blocked()
      const text = valid ? written : repairRepeatedFont(written)
      const main = entry.name === 'word/document.xml'
      const deleted = main && repairDeletedFieldStart(text, until)
      const moved = repairFieldStart(deleted || text, until) || deleted
      const repaired = (main && !valid && repairCrossedDeletionEnd(moved || text, until)) || moved || (text !== written && text)
      if (!repaired) return blocked()
      const candidate = new JSZip().file(entry.name, repaired).file(entry.name), recheck = fieldCodeCheck()
      if (!await checkPart(candidate, limit, recheck.onTag, recheck.onText) || await losesWords(recheck, entry.name)) return blocked()
      const patchInput = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes)
      const patched = await rewriteEntry(patchInput, entry.name, () => repaired)
      if (patched === patchInput || Date.now() >= until) return blocked()
      bytes = patched
      if (main) repairedDocument = repaired
      knownInvalid = false
      // Only now, for the repairs know a page field by the code Writer gives it.
      const back = restore ? restore(entry.name, repaired) : repaired
      if (back !== repaired) await restored(entry.name, back)
    }
    return null
  }
  try {
    let zip = await JSZip.loadAsync(bytes)
    if (!zip.file('word/document.xml')) return result
    // First of all, so that a copy kept by a refused save opens in Word too.
    const names = Object.keys(zip.files), dated = await standardDates(await ordinaryControls(bytes, names, opened), names, opened)
    if (dated !== bytes) {
      result = { ...result, bytes: dated, size: dated.length }
      zip = await JSZip.loadAsync(bytes = dated)
    }
    if (!opened?.has(EMPTY_PICTURE) && await hasEmptyPicture(zip)) reason = 'emptyPicture'
    knownInvalid = true
    bytes = await releaseFields(zip, bytes, baseline, rewritten)
    bytes = await connectDataIn(zip, bytes, opened, rewritten)
    knownInvalid = false
    // Ours first, whatever becomes of the rest: none of them goes out unchecked.
    unchecked = rewritten.size > 0 || [...opened || []].some(name => isPageName(name) || isNestedName(name))
    const pages = await pageRestorer(zip, opened), cells = await cellRestorer(zip, opened).catch(() => null)
    if (pages || cells) restore = (name, text) => {
      const own = pages ? pages(name, text) : text
      try { return cells ? cells(name, own) : own } catch { return own } // unlike page numbers, margins stop no save
    }
    if (restore) for (const entry of Object.values(zip.files)) {
      if (!corePart.test(entry.name) || !pages && entry.name !== 'word/document.xml') continue
      const text = await entry.async('string'), own = restore(entry.name, text)
      if (own === text) continue
      rewritten.add(entry.name)
      ready.set(entry.name, own)
    }
    for (const name of rewritten) {
      const refused = await refusal(zip.file(name))
      if (refused) return refused
    }
    const nested = [...opened || []].filter(isNestedName)
    if (nested.length === 1 && tornField(nested[0], await allParts(zip))) return blocked()
    unchecked = false
    const types = zip.file('[Content_Types].xml')
    if (!types) throw Error('No content types for the XML check')
    const defaults = new Set(['xml', 'rels', 'vml']), overrides = new Set()
    const readType = tag => {
      if (tag.uri !== CONTENT_TYPES || !xmlType(tag.attributes.ContentType?.value)) return
      if (tag.local === 'Default') defaults.add((tag.attributes.Extension?.value || '').toLowerCase())
      if (tag.local === 'Override') overrides.add((tag.attributes.PartName?.value || '').replace(/^\//, ''))
    }
    if (!await checkPart(types, deadline, readType)) {
      if (mustReject(types.name)) return blocked()
      preserved(types.name)
    }
    // Check owned streams first: carried data must not consume the budget that
    // could detect a new broken document stream.
    const entries = Object.values(zip.files).sort((a, b) => Number(corePart.test(b.name)) - Number(corePart.test(a.name)))
    for (const entry of entries) {
      if (entry.dir || entry.name === '[Content_Types].xml' || rewritten.has(entry.name)) continue
      if (!overrides.has(entry.name) && !defaults.has(entry.name.split('.').pop().toLowerCase())) continue
      const refused = await refusal(entry)
      if (refused) return refused
    }
    // Lists the user updated in this session are the user's: nothing of the old ones comes back.
    if (!result.listsUpdated) bytes = await restoreContents(bytes, baseline, () => repairedDocument ?? zip.file('word/document.xml').async('string'), async xml => {
      const fields = fieldCodeCheck()
      return await checkPart(new JSZip().file('word/document.xml', xml).file('word/document.xml'), deadline, fields.onTag, fields.onText) && !(await losesWords(fields, 'word/document.xml'))
    }, result.listsUpdated === false)
    return output()
  } catch (error) {
    if (knownInvalid || unchecked) return blocked()
    log('[docx-save-check] Not checked; keeping the export: ' + String(error?.message || error))
    return output()
  }
}
