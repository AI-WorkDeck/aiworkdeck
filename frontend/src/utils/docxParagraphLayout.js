// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

/**
 * Three settings that decide where Word breaks the lines of a page, and that opening and saving alone changed
 * (dev-board#2775). Each is saved the way the opened file has it; the file on disk is not touched on opening.
 *   overflowPunct  Punctuation that may hang over the margin. The engine reads it the wrong way round and writes what it
 *                  read, in every part and in styles: it is given the opposite. Around that the engine also writes one of
 *                  its own into text boxes and comments that say nothing about it: taken out again (`said`).
 *   topLinePunct   The engine drops it. It does keep w:cnfStyle of a paragraph word for word, so a paragraph with
 *                  topLinePunct is opened with a w:cnfStyle that stands for both (codeBook), and it moves, is copied and
 *                  is deleted with its paragraph.
 *   pgSz           The engine moves each side of the paper to the nearest standard one (11910 to 11906). What that made
 *                  of the sections is read from the export made on opening; a section that still has it gets its own back,
 *                  one that has another size or direction was changed by the user and stays.
 * What cannot be read, or matched for certain, stays as the engine has it.
 */
import { readZipEntryText, rewriteZipPart } from './docxAppProps.js'

const DOCUMENT = 'word/document.xml', PARTS = /\/(?:header|footer|footnotes|endnotes|comments|styles)$/
const attr = (tag, name) => new RegExp(`\\s${name}\\s*=\\s*(?:"([^"]*)"|'([^']*)')`).exec(tag)?.slice(1).find(v => v !== undefined)
const editable = xml => typeof xml === 'string' && xml.includes('<w:') && !xml.includes('<!--') && !xml.includes('<![CDATA[')
const asBytes = bytes => bytes instanceof Uint8Array && bytes.constructor === Uint8Array ? bytes
  : ArrayBuffer.isView(bytes) ? new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength) : new Uint8Array(bytes)
const element = name => `<w:${name}(?:\\s[^>]*)?(?:/>|>\\s*</w:${name}>)`
const OVERFLOW = new RegExp(element('overflowPunct'), 'g'), TOP = new RegExp(element('topLinePunct')), CNF = new RegExp(element('cnfStyle'))
const isOff = tag => /^(?:0|false|off)$/.test(attr(tag, 'w:val') || '')

/** The parts with paragraphs, as name -> kind. */
async function partsOf(bytes) {
  const parts = new Map([[DOCUMENT, 'document']]), rels = await readZipEntryText(bytes, 'word/_rels/document.xml.rels')
  for (const [rel] of (typeof rels === 'string' ? rels : '').matchAll(/<Relationship\s[^>]*>/g)) {
    const target = attr(rel, 'Target'), kind = PARTS.exec(attr(rel, 'Type') || '')
    if (target && kind) parts.set(target.startsWith('/') ? target.slice(1) : 'word/' + target, kind[0].slice(1))
  }
  return parts
}

// ---- overflowPunct

/** The places where the engine adds its own: the text boxes of a part, and all comments. */
const inZones = (xml, kind, change) => kind === 'comments' ? change(xml) : xml.replace(/<w:txbxContent>[^]*?<\/w:txbxContent>/g, change)
const zoneOf = kind => kind === 'comments' ? kind : 'boxes'
const turned = xml => xml.replace(OVERFLOW, tag => isOff(tag) ? '<w:overflowPunct/>' : '<w:overflowPunct w:val="0"/>')

// ---- topLinePunct

// A paragraph's own properties: not those it had before a tracked change, which match by themselves.
const ownProperties = (xml, change) => xml.replace(/<w:pPr>([^]*?)(?=<w:pPrChange[\s>]|<\/w:pPr>)/g, (all, own) => '<w:pPr>' + change(own))
// What follows topLinePunct in the schema (ECMA-376, CT_PPrBase).
const LATER = /<w:(?:autoSpaceDE|autoSpaceDN|bidi|adjustRightInd|snapToGrid|spacing|ind|contextualSpacing|mirrorIndents|suppressOverlap|jc|textDirection|textAlignment|textboxTightWrap|outlineLvl|divId|cnfStyle|rPr|sectPr)[\s/>]/
// The engine writes w:sectPr first.
const SECTION = /^<w:sectPr[\s>][^]*?<\/w:sectPr>/

/**
 * Codes for a pair of w:cnfStyle and w:topLinePunct. Of the twelve digits of w:cnfStyle the fifth to eighth say odd and
 * even column and odd and even row: no paragraph is in all four, so these codes are free. A file that has one all the
 * same gets it back like any other. They are good for the life of the editor: files are compared and merged with them.
 */
function codeBook() {
  const pairs = new Map(), codes = new Map()
  return {
    mark: xml => !/<w:(?:topLinePunct|cnfStyle)[\s/>]/.test(xml) ? xml : ownProperties(xml, own => {
      const top = own.match(TOP)?.[0] || '', cnf = own.match(CNF)?.[0] || ''
      if (!top && !/^[01]{4}1111/.test(attr(cnf, 'w:val') || '')) return own
      const key = cnf + top
      let code = codes.get(key)
      if (!code) {
        if (pairs.size === 256) return own
        const digits = pairs.size.toString(2).padStart(8, '0')
        code = digits.slice(0, 4) + '1111' + digits.slice(4)
        codes.set(key, code)
        pairs.set(code, { cnf, top })
      }
      const tag = `<w:cnfStyle w:val="${code}"/>`, at = cnf ? 0 : own.search(/<w:(?:rPr|sectPr)[\s/>]/)
      return cnf ? own.replace(cnf, tag) : at < 0 ? own + tag : own.slice(0, at) + tag + own.slice(at)
    }),
    unmark: xml => !pairs.size || !xml.includes('<w:cnfStyle') ? xml : ownProperties(xml, own => {
      const tag = own.match(CNF)?.[0], pair = tag && pairs.get(attr(tag, 'w:val'))
      if (!pair) return own
      const next = own.replace(tag, pair.cnf), from = SECTION.exec(next)?.[0].length || 0, later = next.slice(from).search(LATER), at = later < 0 ? next.length : from + later
      return next.slice(0, at) + pair.top + next.slice(at)
    }),
  }
}

// ---- pgSz

/** The w:pgSz of each section as { at, tag }; tag '' without one. What a section was before a tracked change does not count. */
function sizesIn(xml) {
  const sizes = []
  for (const m of xml.matchAll(/<w:sectPrChange[\s>][^]*?<\/w:sectPrChange>|<w:sectPr(?:\s[^>]*)?>|<w:pgSz\s[^>]*\/>/g)) {
    if (m[0].startsWith('<w:sectPr ') || m[0] === '<w:sectPr>') sizes.push({ at: m.index, tag: '' })
    else if (sizes.length && m[0].startsWith('<w:pgSz')) Object.assign(sizes.at(-1), { at: m.index, tag: m[0] })
  }
  return sizes
}
const sides = tag => [attr(tag, 'w:w'), attr(tag, 'w:h')].map(Number)
const paper = tag => [...sides(tag), attr(tag, 'w:orient') || 'portrait'].join(' ')
/** What the engine made of each section's paper, as [theirs, as written]; '' where it is as it was, or not by rounding. */
function learnSizes(opened, xml) {
  const made = sizesIn(xml).map(one => one.tag)
  if (made.length !== opened.length) return null
  const pairs = made.map((tag, i) => {
    const was = sides(opened[i] || ''), is = sides(tag), near = is.every((side, n) => Math.abs(side - was[n]) <= 30)
    return [paper(tag), near && is.some((side, n) => side !== was[n]) ? opened[i] : '']
  })
  return pairs.some(([, tag]) => tag) ? pairs : null
}
function putSizes(xml, pairs) {
  const now = sizesIn(xml)
  // With sections added or taken out since, only a paper that every section with it had from the same one.
  const only = theirs => { const tags = new Set(pairs.filter(pair => pair[0] === theirs).map(pair => pair[1])); return tags.size === 1 ? [...tags][0] : '' }
  let out = '', from = 0
  now.forEach(({ at, tag }, i) => {
    const theirs = paper(tag), own = now.length !== pairs.length ? only(theirs) : pairs[i][0] === theirs ? pairs[i][1] : ''
    if (!own) return
    out += xml.slice(from, at) + own
    from = at + tag.length
  })
  return out + xml.slice(from)
}

// ---- the two directions

const readable = bytes => bytes?.[0] === 0x50 && bytes[1] === 0x4b
/** A file as the engine has to get it, and what is known of it: { bytes, said, sizes }. */
async function forEngine(source, codes) {
  const known = { bytes: source, said: null, sizes: [] }
  try {
    const given = asBytes(source)
    let bytes = given
    if (!readable(bytes)) return known
    const said = { boxes: new Set(), comments: new Set() }
    for (const [name, kind] of await partsOf(given)) {
      const xml = await readZipEntryText(given, name)
      if (!editable(xml)) { if (name === DOCUMENT) return known; continue }
      if (name === DOCUMENT) known.sizes = sizesIn(xml).map(one => one.tag)
      inZones(xml, kind, zone => { for (const [tag] of zone.matchAll(OVERFLOW)) said[zoneOf(kind)].add(isOff(tag)); return zone })
      const next = codes.mark(turned(xml))
      if (next !== xml) bytes = await rewriteZipPart(bytes, name, () => next)
    }
    return { ...known, said, bytes: bytes === given ? source : bytes }
  } catch (error) {
    console.warn('[docx-paragraph-layout] opened as is:', error)
    return { ...known, bytes: source }
  }
}
/** An export with the settings of the opened file. `learn`: it is the one made on opening. */
async function fromEngine(saved, doc, codes, learn) {
  let bytes = asBytes(saved)
  if (!doc.said || !readable(bytes)) return saved
  const given = bytes
  for (const [name, kind] of await partsOf(given)) {
    bytes = await rewriteZipPart(bytes, name, xml => {
      if (!editable(xml)) return null
      if (learn && name === DOCUMENT) doc.paper = learnSizes(doc.sizes, xml)
      const said = doc.said[zoneOf(kind)]
      let next = said.size === 2 ? xml : inZones(xml, kind, zone => zone.replace(OVERFLOW, tag => said.has(isOff(tag)) ? tag : ''))
      next = codes.unmark(next)
      if (doc.paper && name === DOCUMENT) next = putSizes(next, doc.paper)
      return next === xml ? null : next
    })
  }
  return bytes === given ? saved : bytes
}

// The commands that are given files, with the names of those. A comparison against an older version keeps the open document.
const FILES = { load_document: ['bytes'], compare_document: ['baseBytes'],
  build_comparison_document: ['baseBytes', 'revisedBytes'], build_merge_draft: ['baseBytes', 'otherBytes', 'mainBytes'] }

/** An editor executor with both directions applied. Commands sent while a file is being prepared go after it, in order. */
export function withParagraphLayout({ executeCommand, dispose }) {
  const codes = codeBook()
  let open = { said: null }, waiting = null, closed = false
  const settled = doc => { while (doc.failed) doc = doc.previous; return doc }
  const run = async (action, params, callOpts, opened) => {
    if (opened) { opened.previous = open; open = opened }
    const doc = open
    let result = await executeCommand(action, params, callOpts)
    if (opened) {
      if (result?.success === false && !result.outcomeUnknown) { opened.failed = true; if (open === opened) open = opened.previous } else opened.previous = null
    }
    const key = action === 'load_document' ? result?.success && result.baselineBytes && 'baselineBytes'
      : action === 'export_document' && (result?.bytes ? 'bytes' : result?.copy && 'copy')
    if (!key) return result
    try {
      const bytes = await fromEngine(result[key], settled(doc), codes, key === 'baselineBytes')
      if (bytes !== result[key]) result = { ...result, [key]: bytes, ...(key === 'bytes' && result.size != null && { size: bytes.length }) }
    } catch (error) { console.warn('[docx-paragraph-layout] saved as is:', error) }
    return closed ? executeCommand(action) : result
  }
  return {
    dispose(...args) { closed = true; return dispose(...args) },
    executeCommand(action, params = {}, callOpts) {
      const files = (FILES[action] || []).filter(key => params?.[key]?.byteLength || params?.[key]?.length)
      const blank = action === 'load_document' && !files.length && (params?.blank || params?.bytes !== undefined) ? { said: null } : undefined
      if (!files.length && !waiting) return run(action, params, callOpts, blank)
      let result
      const turn = waiting = Promise.all([waiting, ...files.map(key => forEngine(params[key], codes))]).then(([, ...made]) => {
        if (waiting === turn) waiting = null
        const next = { ...params }
        files.forEach((key, i) => { next[key] = made[i].bytes })
        const known = made.every(one => one.said), all = zone => new Set(made.flatMap(one => [...one.said[zone]]))
        result = run(action, files.length ? next : params, callOpts, action === 'load_document' ? (files.length ? { said: made[0].said, sizes: made[0].sizes } : blank)
          : files.length && action !== 'compare_document' ? { said: known ? { boxes: all('boxes'), comments: all('comments') } : null } : undefined)
      })
      return turn.then(() => result)
    },
  }
}
