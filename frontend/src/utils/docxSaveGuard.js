// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import JSZip from 'jszip'
import { SaxesParser } from 'saxes'
import { rewriteEntry } from './docxAppProps.js'

export const INVALID_DOCX = 'DOCX_INVALID_XML'
const CONTENT_TYPES = 'http://schemas.openxmlformats.org/package/2006/content-types'
const xmlType = type => /(?:\+xml|\/xml)$/i.test(type || '')

// At a new hyperlink LO defers EndField_Impl to the following run. It writes
// that run's text BEFORE the deferred field instruction/result, and skips a
// redline close while m_bWritingField is true. Merely closing the wrapper loses
// the following text when revisions are rejected (it becomes field code).
// Recover ONLY a PAGE field at the link start, followed by deleted text with
// identical revision metadata: finish the field before that text, and close
// its first wrapper. All existing tokens, styles and metadata remain intact.
// Other field kinds, notes, mixed revisions or structures are not inferred.
export function repairDeletedFieldStart(xml) {
  if (xml.length > 1024 * 1024) return null // bound recovery, not validation of good large files
  if ((xml.match(/xmlns:w=/g) || []).length !== 1 || !xml.includes('xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"')) return null
  const run = String.raw`<w:r>(?:<w:rPr>(?:(?!</?w:r\b)[\s\S])*?</w:rPr>)?`
  const text = run + String.raw`<w:delText(?:\s[^>]*)?>[^<]*</w:delText></w:r>`
  const character = kind => run + `<w:fldChar w:fldCharType="${kind}"(?:/>|></w:fldChar>)</w:r>`
  const instruction = run + String.raw`<w:delInstrText(?:\s[^>]*)?>\s*PAGE\s*</w:delInstrText></w:r>`
  const complete = new RegExp('(<w:hyperlink\\s[^>]*>)(<w:del\\s[^>]*>)(' + character('begin') + ')(<w:del\\s[^>]*>)((?:' + text + ')*)(' + instruction + character('separate') + text + character('end') + ')</w:del>', 'g')
  let next = xml.replace(complete, (all, hyperlink, first, start, second, following, field) => {
    const metadata = tag => tag.replace(/\s+w:id="\d+"/, '')
    if (metadata(first) !== metadata(second) || !/\sw:id="\d+"/.test(first) || !/\sw:id="\d+"/.test(second)) return all
    return hyperlink + first + start + '</w:del>' + second + field + following + '</w:del>'
  })
  // If the entire link is just the deleted PAGE field, its own deleted
  // instruction/result also prove the end of the missing wrapper.
  const whole = new RegExp('(<w:hyperlink\\s[^>]*><w:del\\s[^>]*>' + character('begin') + instruction + character('separate') + text + character('end') + ')(?=</w:hyperlink>(?!</w:del>))', 'g')
  next = next.replace(whole, '$1</w:del>')
  return next === xml ? null : next
}

// The other Writer defect emits adjacent hyperlink/deletion closes in reverse
// order. Only swap those two tokens when the open-element stack proves it:
// both ranges end at exactly the same position, with no content moved at all.
// Leave other mismatches to the save guard, rather than inventing a structure.
export function repairCrossedDeletionEnd(xml) {
  if (xml.length > 1024 * 1024 || (xml.match(/xmlns:w=/g) || []).length !== 1 || !xml.includes('xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"')) return null
  const tokens = /<!--[\s\S]*?-->|<!\[CDATA\[[\s\S]*?\]\]>|<\?[\s\S]*?\?>|<\/?[^<>"']*(?:(?:"[^"]*"|'[^']*')[^<>"']*)*>/g
  const stack = [], changes = []
  let token
  while ((token = tokens.exec(xml))) {
    const tag = token[0]
    if (/^<[!?]/.test(tag)) continue
    const name = tag.match(/^<\/?([^\s/>]+)/)?.[1]
    if (!name) return null
    if (tag.startsWith('</')) {
      if (stack.at(-1) !== name) {
        const next = '</w:del>'
        if (tag !== '</w:hyperlink>' || stack.at(-1) !== 'w:del' || stack.at(-2) !== 'w:hyperlink' || !xml.startsWith(next, tokens.lastIndex)) return null
        changes.push([token.index, tokens.lastIndex + next.length, next + tag])
        tokens.lastIndex += next.length
        stack.pop(); stack.pop()
      } else stack.pop()
    } else if (!tag.endsWith('/>')) stack.push(name)
  }
  if (stack.length || !changes.length) return null
  for (const [start, end, replacement] of changes.reverse()) xml = xml.slice(0, start) + replacement + xml.slice(end)
  return xml
}

function repairText(entry, deadline) {
  return new Promise(resolve => {
    const stream = entry.internalStream('string')
    let text = '', finished = false
    const end = value => { if (!finished) { finished = true; clearTimeout(timer); stream.pause(); resolve(value) } }
    const timer = setTimeout(() => end(null), Math.max(0, deadline - Date.now()))
    stream.on('data', chunk => {
      if (finished) return
      if (text.length + chunk.length > 1024 * 1024 || Date.now() >= deadline) end(null)
      else text += chunk
    }).on('end', () => end(text)).on('error', () => end(null)).resume()
  })
}

// SAX, not a DOM: a long document costs only the current inflate chunk and element stack.
// No DTD/entity resolution or external reads. Unsupported checks fail open, with a log.
function checkPart(entry, deadline, onTag) {
  return new Promise((resolve, reject) => {
    const parser = new SaxesParser({ xmlns: true, position: false })
    const stream = entry.internalStream('uint8array')
    let finished = false, decoder, invalid = false
    const end = (error, valid) => {
      if (finished) return
      finished = true; clearTimeout(timer); stream.pause()
      if (error) reject(error); else resolve(valid)
    }
    const timer = setTimeout(() => end(Error('XML check timed out')), Math.max(0, deadline - Date.now()))
    parser.on('error', () => { invalid = true })
    parser.on('doctype', () => { throw Error('DTD is outside the save check') })
    if (onTag) parser.on('opentag', onTag)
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

/** The result stays byte-identical unless an explicitly verified repair succeeds. */
export async function guardDocxExport(result, { budgetMs = 1500, log = console.warn } = {}) {
  if (!result?.success || !result.bytes) return result
  const deadline = Date.now() + budgetMs
  let knownInvalid = false
  const blocked = () => ({ success: false, code: INVALID_DOCX, message: INVALID_DOCX, retryable: false })
  try {
    const zip = await JSZip.loadAsync(result.bytes)
    if (!zip.file('word/document.xml')) return result // xlsx, pptx and other exports
    const types = zip.file('[Content_Types].xml')
    if (!types) throw Error('No content types for the XML check')
    const defaults = new Set(['xml', 'rels', 'vml']), overrides = new Set()
    const readType = tag => {
      if (tag.uri !== CONTENT_TYPES || !xmlType(tag.attributes.ContentType?.value)) return
      if (tag.local === 'Default') defaults.add((tag.attributes.Extension?.value || '').toLowerCase())
      if (tag.local === 'Override') overrides.add((tag.attributes.PartName?.value || '').replace(/^\//, ''))
    }
    if (!await checkPart(types, deadline, readType)) return blocked()
    let bytes = result.bytes
    for (const entry of Object.values(zip.files)) {
      if (entry.dir || entry.name === '[Content_Types].xml') continue
      if (!overrides.has(entry.name) && !defaults.has(entry.name.split('.').pop().toLowerCase())) continue
      if (!await checkPart(entry, deadline)) {
        knownInvalid = true
        if (entry.name !== 'word/document.xml') return blocked()
        const text = await repairText(entry, deadline)
        const field = text && repairDeletedFieldStart(text)
        const repaired = text && (repairCrossedDeletionEnd(field || text) || field)
        if (!repaired) return blocked()
        const candidate = new JSZip().file(entry.name, repaired).file(entry.name)
        if (!await checkPart(candidate, deadline)) return blocked()
        const patchInput = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes)
        const patched = await rewriteEntry(patchInput, entry.name, () => repaired)
        if (patched === patchInput || Date.now() >= deadline) return blocked()
        bytes = patched
      }
    }
    return bytes === result.bytes ? result : { ...result, bytes, size: bytes.length }
  } catch (error) {
    // A checker failure cannot turn an already proven bad export into a save.
    if (knownInvalid) return blocked()
    log('[docx-save-check] Not checked; keeping the original export: ' + String(error?.message || error))
    return result
  }
}
