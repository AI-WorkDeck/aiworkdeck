// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// WordArt and text watermarks of the old kind (VML) name the geometry they are drawn with: type="#_x0000_t136" stands for
// a <v:shapetype> in the same part. The engine writes each definition once per file, so the watermark of a second header
// has none, and at times writes it only into mc:Fallback, which Word does not read. Without it Word draws nothing and says
// nothing. An export gets it back: from the opened file, or else from where the export itself has it.
// The engine also works out the height of such a shape anew from the font it has, so a watermark mostly comes back flatter.
// It also forgets that a shape is hidden, and Word then shows it on every page. One that is still as opening left it gets
// the size, place, turn and visibility the opened file gave it.

import JSZip from 'jszip'
import { rewriteZipPart } from './docxAppProps.js'

const PART = /^word\/[^/]+\.xml$/
const STORY = /^word\/(?:document|header\d*|footer\d*|footnotes|endnotes|comments)\.xml$/
const TOKEN = /<(\/?)(mc:Fallback|w:pict|w:object|v:shapetype|v:shape|v:textpath)(?=[\s/>])((?:"[^"<]*"|'[^'<]*'|[^<>"'])*)>/g
const SPACES = {
  v: 'urn:schemas-microsoft-com:vml', o: 'urn:schemas-microsoft-com:office:office', w10: 'urn:schemas-microsoft-com:office:word',
  w: 'http://schemas.openxmlformats.org/wordprocessingml/2006/main',
}
const asBytes = value => value instanceof Uint8Array ? value : new Uint8Array(value)
const attribute = (tag, name) => new RegExp(`\\s${name}=(?:"([^"]*)"|'([^']*)')`).exec(tag)?.slice(1).find(value => value !== undefined)

/** `xml` with blanks for comments and CDATA, so that every position stays. */
function plain(xml) {
  const pieces = []
  let copied = 0
  for (let at = xml.indexOf('<!'); at >= 0; at = xml.indexOf('<!', at)) {
    const close = xml.startsWith('<!--', at) ? '-->' : xml.startsWith('<![CDATA[', at) ? ']]>' : ''
    if (!close) { at += 2; continue }
    const found = xml.indexOf(close, at + 4), end = found < 0 ? xml.length : found + close.length
    pieces.push(xml.slice(copied, at), ' '.repeat(end - at))
    at = copied = end
  }
  return pieces.length ? pieces.join('') + xml.slice(copied) : xml
}

/** One way of writing a definition, whatever the spaces and the order of its attributes. */
const sameForm = xml => xml.replace(/<([\w:]+)((?:\s+[\w:]+\s*=\s*(?:"[^"<]*"|'[^'<]*'))*)\s*(\/?)>/g, (all, name, attributes, end) =>
  '<' + [name, ...[...attributes.matchAll(/([\w:]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g)].map(([, key, a, b]) => `${key}="${a ?? b}"`).sort()].join(' ') + end + '>').replace(/>\s+</g, '><')

const GEOMETRY = /^(?:position|left|top|margin-left|margin-top|width|height|rotation|flip|visibility|mso-position-(?:horizontal|vertical)(?:-relative)?|mso-(?:width|height)-(?:percent|relative))$/
const UNITS = { pt: 1, in: 72, cm: 72 / 2.54, mm: 72 / 25.4, pc: 12 }
const points = value => { const found = /^(-?[\d.]+)(pt|in|cm|mm|pc)$/.exec(value || ''); return found ? found[1] * UNITS[found[2]] : NaN }
const turn = ({ geometry }) => { const value = geometry.get('rotation') || '0'; return ((parseFloat(value) / (value.endsWith('fd') ? 65536 : 1)) % 360 + 360) % 360 }
const written = pairs => [...pairs].map(pair => pair.join(':'))
/** The style of a shape made of words: what places, sizes or hides it, and the rest. */
function artOf(tag, text) {
  const geometry = new Map(), rest = [], style = attribute(tag, 'style') || ''
  for (const piece of style.split(';').filter(piece => piece.trim())) {
    const at = piece.indexOf(':'), name = piece.slice(0, at).trim()
    if (GEOMETRY.test(name)) geometry.set(name, piece.slice(at + 1).trim())
    else rest.push(piece)
  }
  return { id: attribute(tag, 'id') || '', text, style, geometry, rest }
}
/** The same for a shape as long as nobody touches it. A centred one has margins too, which nothing reads and which follow the page. */
function looksLike({ id, text, geometry }) {
  const counts = ([name]) => !(name === 'margin-left' && geometry.has('mso-position-horizontal') || name === 'margin-top' && geometry.has('mso-position-vertical'))
  return JSON.stringify([id, text, written([...geometry].filter(counts)).sort()])
}
/** looksLike of every shape in `baseline`, what the engine writes right after opening -> that shape in the opened file, or null when that is not certain. */
function originals(opened, baseline) {
  const own = id => id.startsWith('PowerPlusWaterMarkObject'), found = new Map()
  for (const shape of baseline) {
    // The engine keeps the width and the turn, and the name unless it is one of the kind _x0000_s1031.
    const fits = opened.filter(was => was.text === shape.text && (was.id === shape.id || !own(was.id) && !own(shape.id)) && points(was.geometry.get('height')) > 0 &&
      Math.abs(points(was.geometry.get('width')) - points(shape.geometry.get('width'))) < 0.15 && Math.abs(turn(was) - turn(shape)) < 0.1)
    const key = looksLike(shape), one = new Set(fits.map(was => written(was.geometry).join(';'))).size === 1 ? fits[0] : null
    found.set(key, found.has(key) && found.get(key)?.style !== one?.style ? null : one)
  }
  return found
}

/** What a part holds: definitions and references that Word reads, the definitions in mc:Fallback, and the shapes made of words that Word reads. */
export function shapeTypesIn(source) {
  const read = [], fallback = [], references = [], art = []
  if (!source.includes('<v:shape')) return { read, fallback, references, art }
  const xml = plain(source), boxes = []
  let hidden = 0, open = null, shape = null
  for (const match of xml.matchAll(TOKEN)) {
    const [tag, close, name, attributes] = match, end = match.index + tag.length, empty = attributes.endsWith('/')
    if (name === 'mc:Fallback') hidden += close ? -1 : empty ? 0 : 1
    else if (name === 'w:pict' || name === 'w:object') { if (close) boxes.pop(); else if (!empty) boxes.push(end) }
    else if (name === 'v:shapetype') {
      if (!close) open = { id: attribute(tag, 'id'), at: match.index, list: hidden ? fallback : read }
      if (open?.id && (close || empty)) open.list.push({ id: open.id, xml: xml.slice(open.at, end) })
      if (close || empty) open = null
    } else if (name === 'v:textpath') {
      const text = attribute(tag, 'string')
      if (!close && !open && shape && text !== undefined) { art.push({ ...shape, ...artOf(shape.tag, text) }); shape = null }
    } else if (close) shape = null
    else if (!hidden) {
      shape = { tag, at: match.index }
      const id = attribute(tag, 'type')?.replace(/^#/, '')
      if (id) references.push({ id, at: boxes.at(-1) })
    }
  }
  return { read, fallback, references, art }
}

/** The references of a part that Word finds no definition for: id -> where the definition belongs, at the start of the first w:pict that needs it. */
function missingIn({ read, references }) {
  const own = new Set(read.map(({ id }) => id)), missing = new Map()
  for (const { id, at } of references) if (at !== undefined && !own.has(id) && !missing.has(id)) missing.set(id, at)
  return missing
}

async function partsOf(source, which) {
  const bytes = asBytes(source)
  if (bytes[0] !== 0x50 || bytes[1] !== 0x4b) return []
  const zip = await JSZip.loadAsync(bytes)
  if (!zip.file('word/document.xml')) return []
  return Promise.all(Object.keys(zip.files).filter(name => which.test(name)).map(async name => {
    const xml = await zip.file(name).async('string')
    return { name, xml, found: shapeTypesIn(xml) }
  }))
}

/** The definitions of an opened file, and the references that have none in it. */
const typesIn = parts => ({
  layers: [parts.flatMap(({ found }) => found.read), parts.flatMap(({ found }) => found.fallback)],
  art: parts.flatMap(({ name, found }) => STORY.test(name) ? found.art : []),
  without: new Set(parts.flatMap(({ found }) => [...missingIn(found).keys()])),
})

/** A file as the engine gets it, with the definitions that an earlier export left out, and what typesIn finds in it. */
async function opening(source) {
  try {
    const parts = await partsOf(source, PART)
    const lacking = parts.some(({ name, found }) => STORY.test(name) && missingIn(found).size)
    return { bytes: lacking ? (await addShapeTypes(source)).bytes : source, types: typesIn(parts) }
  } catch (error) {
    console.warn('[docx-shape-types] opened as is:', error)
    return { bytes: source, types: null }
  }
}

// A definition as it can stand in the part `target`, or null when that part does not know one of its prefixes.
function fitting(xml, target) {
  const own = xml.replace(/\sxmlns:(\w+)="([^"]*)"/g, (all, prefix, uri) => SPACES[prefix] === uri ? '' : all)
  const root = /<w:\w+\s[^<>]*>/.exec(target)?.[0] || ''
  const prefixes = new Set([...own.matchAll(/[<\s/](\w+):\w+(?=[\s=/>])/g)].map(match => match[1]))
  return [...prefixes].every(prefix => SPACES[prefix] && attribute(root, 'xmlns:' + prefix) === SPACES[prefix]) ? own : null
}

/**
 * `bytes` with the definitions that its parts lack, the same bytes when none does. `opened` are what typesIn found in the
 * files it was made from, or null for one that could not be read. `unsure`: a definition is nowhere, or there are two
 * different ones, and the opened file did not already lack it.
 */
export async function addShapeTypes(bytes, opened = []) {
  const parts = await partsOf(bytes, STORY), changed = new Set()
  if (!parts.some(({ found }) => missingIn(found).size)) return { bytes, changed, unsure: false }
  const known = opened.filter(Boolean)
  const layers = [...known.flatMap(({ layers }) => layers), parts.flatMap(({ found }) => found.read), parts.flatMap(({ found }) => found.fallback)]
  let out = asBytes(bytes), unsure = false
  for (const { name, xml, found } of parts) {
    const places = new Map()
    for (const [id, at] of missingIn(found)) {
      let text = ''
      for (const layer of layers) {
        const forms = new Map(layer.filter(type => type.id === id).map(type => fitting(type.xml, xml)).filter(Boolean).map(type => [sameForm(type), type]))
        if (!forms.size) continue
        if (forms.size === 1) text = [...forms.values()][0]
        else unsure = true
        break
      }
      if (text) places.set(at, (places.get(at) || '') + text)
      else if (opened.length === known.length && !known.some(({ without }) => without.has(id))) unsure = true
    }
    if (!places.size) continue
    let next = '', copied = 0
    for (const [at, text] of [...places].sort(([a], [b]) => a - b)) { next += xml.slice(copied, at) + text; copied = at }
    const made = await rewriteZipPart(out, name, () => next + xml.slice(copied))
    if (made === out) throw Error('not written: ' + name)
    out = made
    changed.add(name)
  }
  return { bytes: changed.size ? out : bytes, changed, unsure }
}

/** `bytes` where each shape that still looks as it did right after opening has the size, place, turn and visibility of the opened file. */
async function putBackSizes(bytes, sizes) {
  const changed = new Set()
  if (![...sizes.values()].some(Boolean)) return { bytes, changed }
  let out = asBytes(bytes)
  for (const { name, xml, found } of await partsOf(bytes, STORY)) {
    let next = '', copied = 0
    for (const shape of found.art) {
      const was = sizes.get(looksLike(shape))
      if (!was) continue
      // One that stood in the line has no place, only a size, and may be hidden.
      const geometry = was.geometry.get('position') === 'absolute' ? was.geometry
        : new Map([...shape.geometry, ...['width', 'height', 'visibility'].filter(key => was.geometry.has(key)).map(key => [key, was.geometry.get(key)])])
      const tag = shape.tag.replace(shape.style, () => [...written(geometry), ...shape.rest].join(';'))
      next += xml.slice(copied, shape.at) + tag
      copied = shape.at + shape.tag.length
    }
    if (!copied || next + xml.slice(copied) === xml) continue
    const made = await rewriteZipPart(out, name, () => next + xml.slice(copied))
    if (made === out) throw Error('not written: ' + name)
    out = made
    changed.add(name)
  }
  return { bytes: changed.size ? out : bytes, changed }
}
/** Both: the sizes, then the definitions. */
async function complete(bytes, types, sizes) {
  const sized = await putBackSizes(bytes, sizes), typed = await addShapeTypes(sized.bytes, types)
  return { ...typed, changed: new Set([...sized.changed, ...typed.changed]) }
}

const FILES = { load_document: ['bytes'], compare_document: ['baseBytes'],
  build_comparison_document: ['baseBytes', 'revisedBytes'], build_merge_draft: ['baseBytes', 'otherBytes', 'mainBytes'] }

/**
 * The host's executor, whose exports have every definition they need. A file that lacks one gets it before the engine
 * opens it, or the engine would read the watermark as a plain text box and shrink it; later commands wait for that.
 */
export function withShapeTypes({ executeCommand, dispose }) {
  let types = [], sizes = new Map(), waiting = null
  const finish = async (result, held, sizes) => {
    const guard = () => import('./docxSaveGuard.js')
    if (!result.success) {
      if (!result.copy) return result
      const copy = await complete(result.copy, held, sizes).catch(() => null)
      return copy?.changed.size ? { ...result, copy: copy.bytes } : result
    }
    try {
      const bytesIn = asBytes(result.bytes)
      if (bytesIn[0] !== 0x50 || bytesIn[1] !== 0x4b || !(await JSZip.loadAsync(bytesIn).catch(() => null))?.file('word/document.xml')) return result
      const { bytes, changed, unsure } = await complete(result.bytes, held, sizes)
      if (!changed.size && !unsure) return result
      const own = { ...result, bytes, ...(result.size !== undefined && { size: bytes.length }) }
      const { recheckRewritten, refusedWithCopy } = await guard()
      return changed.size && await recheckRewritten(result, bytes, changed) || (unsure ? refusedWithCopy(own, { checked: true }) : own)
    } catch (error) {
      console.warn('[docx-shape-types] not put back:', error)
      return (await guard()).refusedWithCopy(result, { checked: true })
    }
  }
  const run = async (action, params, callOpts, opened) => {
    const previous = types, held = opened || types
    types = held
    const result = await executeCommand(action, params, callOpts)
    if (opened && types === opened && result?.success === false && !result.outcomeUnknown) types = previous
    if (action === 'export_document' && (result?.bytes || result?.copy)) return finish(result, held, sizes)
    if (!opened || action === 'compare_document' || !result?.success && !result?.outcomeUnknown) return result
    // What nobody touched is known by what the engine writes right after opening. Without that, nothing is put back.
    const current = sizes = new Map()
    if (action !== 'load_document' || !result.baselineBytes) return result
    const art = held.flatMap(file => file?.art || [])
    if (art.length) for (const [key, was] of originals(art, (await partsOf(result.baselineBytes, STORY).catch(() => [])).flatMap(({ found }) => found.art))) current.set(key, was)
    const baseline = await complete(result.baselineBytes, held, current).catch(() => null)
    return baseline?.changed.size ? { ...result, baselineBytes: baseline.bytes } : result
  }
  return {
    dispose,
    executeCommand(action, params = {}, callOpts) {
      const files = (FILES[action] || []).filter(key => params?.[key]?.byteLength || params?.[key]?.length)
      // A load without bytes changes the name of the author only; the document stays.
      const blank = action === 'load_document' && !files.length && (params?.blank || params?.bytes !== undefined) ? [] : undefined
      if (!files.length && !waiting) return run(action, params, callOpts, blank)
      let result
      const turn = waiting = Promise.resolve(waiting).then(async () => {
        const read = await Promise.all(files.map(key => opening(params[key])))
        if (waiting === turn) waiting = null
        // A comparison against an older version keeps the open document.
        const opened = files.length ? [...action === 'compare_document' ? types : [], ...read.map(file => file.types)] : blank
        result = run(action, files.length ? { ...params, ...Object.fromEntries(files.map((key, i) => [key, read[i].bytes])) } : params, callOpts, opened)
      })
      return turn.then(() => result)
    },
  }
}
