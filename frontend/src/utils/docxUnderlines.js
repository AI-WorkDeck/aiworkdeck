// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Underlines whose color is written as automatic, <w:u w:color="auto"/>, as WPS does for the blanks of a contract. The
// engine reads that as white, shows a white line and saves FFFFFF. It has no way to read an explicit "automatic", so each
// one is opened with a stand-in: the color of its own text, or black, one shade off and found nowhere in the file. An
// export gets "auto" back wherever a stand-in is left, so nothing has to be matched up: an underline that was white, or
// got another color in the editor, has none.

import JSZip from 'jszip'
import { readZipEntryText, rewriteZipPart, zipPartNames } from './docxAppProps.js'

const PART = /^word\/[^/]+\.xml$/
const AUTO = /<w:u\s(?:[^<>]*\s)?w:color="auto"/
const UNDERLINE = /<w:u\s[^<>]*>/g
const asBytes = value => value instanceof Uint8Array ? value : new Uint8Array(value)

/** The text with every automatic underline color replaced by `standIn(color of its own text)`. */
export function markAutoUnderlines(xml, standIn) {
  let text = ''
  return xml.replace(/<w:rPr>|<w:color\s[^<>]*>|<w:u\s[^<>]*>/g, tag => {
    if (tag === '<w:rPr>') text = ''
    else if (tag.startsWith('<w:color')) text = /\sw:val="([\dA-Fa-f]{6})"/.exec(tag)?.[1].toUpperCase() || ''
    else return tag.replace(/(\sw:color=")auto"/, (all, head) => head + standIn(text || '000000') + '"')
    return tag
  })
}

/** The text with "auto" wherever an underline has one of `standIns`. */
export const restoreAutoUnderlines = (xml, standIns) => xml.replace(UNDERLINE, tag =>
  tag.replace(/(\sw:color=")([\dA-Fa-f]{6})"/, (all, head, color) => standIns.has(color.toUpperCase()) ? head + 'auto"' : all))

/** The nearest color to `color` that is not in `used`. */
function besides(color, used) {
  const rest = color.slice(0, 4), blue = parseInt(color.slice(4), 16)
  for (let step = 1; step < 256; step++) {
    for (const next of [blue + step, blue - step]) {
      const near = rest + next.toString(16).toUpperCase().padStart(2, '0')
      if (next >= 0 && next < 256 && !used.has(near)) return near
    }
  }
  throw Error('No color left near ' + color)
}

async function partsOf(source) {
  const bytes = source && asBytes(source)
  if (bytes?.[0] !== 0x50 || bytes[1] !== 0x4b) return null
  const names = zipPartNames(bytes)
  if (names && !names.includes('word/document.xml')) return null
  const parts = (names || []).filter(name => PART.test(name)), read = await Promise.all(parts.map(name => readZipEntryText(bytes, name)))
  if (names && read.every(xml => typeof xml === 'string')) return { source, bytes, texts: new Map(parts.map((name, i) => [name, read[i]])) }
  // A package put together in an unusual way.
  const zip = await JSZip.loadAsync(bytes), texts = new Map()
  if (!zip.file('word/document.xml')) return null
  for (const entry of Object.values(zip.files)) if (PART.test(entry.name)) texts.set(entry.name, await entry.async('string'))
  return { source, bytes, texts }
}
/** The file with `change` applied to its parts; `source` itself when that changes nothing. */
async function rewritten({ source, bytes, texts }, change) {
  const changed = [...texts].map(([name, xml]) => [name, xml, change(xml)]).filter(([, xml, next]) => next !== xml)
  let out = bytes
  for (const [name, , next] of changed) {
    const made = await rewriteZipPart(out, name, () => next)
    if (made === out) {
      const zip = await JSZip.loadAsync(bytes)
      for (const [part, , text] of changed) zip.file(part, text)
      return zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
    }
    out = made
  }
  return out === bytes ? source : out
}

/** Before opening: `files` with stand-ins, which are added to `colors` (color of the text -> stand-in). */
export async function holdUnderlines(files, colors) {
  const all = await Promise.all(files.map(file => partsOf(file).catch(() => null)))
  if (!all.some(file => file && [...file.texts.values()].some(xml => AUTO.test(xml)))) return files
  const used = new Set(colors.values())
  for (const file of all) for (const xml of file?.texts.values() || []) for (const [, color] of xml.matchAll(/="([\dA-Fa-f]{6})"/g)) used.add(color.toUpperCase())
  const standIn = color => {
    if (!colors.has(color)) { colors.set(color, besides(color, used)); used.add(colors.get(color)) }
    return colors.get(color)
  }
  return Promise.all(all.map((file, i) => file ? rewritten(file, xml => markAutoUnderlines(xml, standIn)) : files[i]))
}

/** An export, or the copy kept of a refused one, with "auto" again. */
export async function releaseUnderlines(bytes, colors) {
  const file = colors.size ? await partsOf(bytes) : null, standIns = new Set(colors.values())
  return file ? rewritten(file, xml => restoreAutoUnderlines(xml, standIns)) : bytes
}

const FILES = { load_document: ['bytes'], compare_document: ['baseBytes'],
  build_comparison_document: ['baseBytes', 'revisedBytes'], build_merge_draft: ['baseBytes', 'otherBytes', 'mainBytes'] }

/** The host's executor with both directions applied. Commands sent while a file is being prepared go after it, in order. */
export function withAutoUnderlines({ executeCommand, dispose }) {
  let colors = new Map(), waiting = null
  const run = async (action, params, callOpts, opened) => {
    const previous = colors, held = opened || colors
    colors = held
    const result = await executeCommand(action, params, callOpts)
    if (opened && result?.success === false && !result.outcomeUnknown && colors === opened) colors = previous
    if (!held.size || action !== 'export_document' && action !== 'load_document') return result
    const own = { ...result }
    for (const key of ['bytes', 'baselineBytes', 'copy']) {
      if (!own[key]) continue
      try {
        const bytes = await releaseUnderlines(own[key], held)
        if (key === 'bytes' && bytes !== own.bytes) own.size = bytes.length
        own[key] = bytes
      } catch (error) {
        console.warn('[docx-underlines] not put back:', error)
        if (key === 'bytes') return (await import('./docxSaveGuard.js')).refusedWithCopy(result, { checked: true })
        if (key === 'baselineBytes') { delete own.baselineBytes; own.baselineError = 'baseline restore failed' }
      }
    }
    return own
  }
  return {
    dispose,
    executeCommand(action, params = {}, callOpts) {
      const files = (FILES[action] || []).filter(key => params?.[key]?.byteLength || params?.[key]?.length)
      const blank = action === 'load_document' && !files.length && (params?.blank || params?.bytes !== undefined) ? new Map() : undefined
      if (!files.length && !waiting) return run(action, params, callOpts, blank)
      let result
      // A comparison against an older version keeps the open document, and so its stand-ins.
      const turn = waiting = Promise.resolve(waiting).then(async () => {
        const opened = files.length ? new Map(action === 'compare_document' ? colors : []) : blank
        const held = files.length ? await holdUnderlines(files.map(key => params[key]), opened).catch(error => {
          console.warn('[docx-underlines] opened as is:', error)
          return files.map(key => params[key])
        }) : []
        if (waiting === turn) waiting = null
        result = run(action, files.length ? { ...params, ...Object.fromEntries(files.map((key, i) => [key, held[i]])) } : params, callOpts, opened)
      })
      return turn.then(() => result)
    },
  }
}
