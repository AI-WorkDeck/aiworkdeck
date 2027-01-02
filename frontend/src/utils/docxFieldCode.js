// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// What a field code can hold besides plain runs, and how it travels in the mark ADDIN awdx / awdw (docxFieldText.js):
//   pictures    IF { PAGE } = { NUMPAGES } [picture] "": the engine drops one that is in a code. Its file goes along in
//               the mark, so that a copied or restored field has it, and is written back on saving.
//   paragraphs  A code that runs over paragraph ends. Word shows one paragraph, with the format of the last; the engine
//               takes the inner fields apart. Opened as that one paragraph, and made several again on saving.
// Whatever else is in a code is left to the engine. tornFields finds the fields it then takes apart, for the save check.

import { REVISED } from './docxFieldRevisions.js'

const attr = (tag, name) => [...tag.matchAll(/\s([^\s=]+)="([^"]*)"/g)].find(([, key]) => key === name)?.[2]
const DRAWING = /<w:drawing(?=[\s>])[\s\S]*?<\/w:drawing>/g
const PROPERTIES = String.raw`<w:pPr/>|<w:pPr>[\s\S]*?</w:pPr>`
const HEAD = new RegExp('^(?:' + PROPERTIES + ')')
const PICTURES = '<awd:pictures/>' // 15 bytes: 20 characters of base64 whatever follows
export const hasPictures = (data, encode) => data.slice(data.startsWith(encode(REVISED)) ? 20 : 0).startsWith(encode(PICTURES))
/** Longer than this a picture is not put into a code. */
const MOST = 3 * 1024 * 1024

// ---- pictures

/** Drawings as they can stand in any part, followed by their files; null when one of them cannot travel. `pictures`: relation id -> file; an id it does not know goes into `wanted`. */
function packPictures(data, root, { pictures, wanted }) {
  const files = new Map()
  let whole = true, size = 0
  const xml = data.replace(DRAWING, drawing => {
    // Text in a drawing may hold fields and pictures of its own.
    if (/<w:(?!drawing[\s>])|<mc:/.test(drawing)) whole = false
    for (const [, name, id] of drawing.matchAll(/\s(r:\w+)="([^"]*)"/g)) {
      const file = name === 'r:embed' && pictures.get(id)
      if (name === 'r:embed' && file === undefined) wanted.add(id)
      if (!file) { whole = false; continue }
      if (!files.has(id)) size += file.data.length
      files.set(id, file)
    }
    const missing = new Set()
    for (const [, prefix] of drawing.matchAll(/[<\s]([A-Za-z_][\w.-]*):[\w.-]+(?=[\s=/>])/g)) {
      if (prefix !== 'w' && prefix !== 'xmlns' && prefix !== 'xml' && !drawing.includes(` xmlns:${prefix}="`)) missing.add(prefix)
    }
    let spaces = ''
    for (const prefix of missing) {
      const uri = attr(root, 'xmlns:' + prefix)
      if (!uri) whole = false
      spaces += ` xmlns:${prefix}="${uri}"`
    }
    return drawing.replace('<w:drawing', '<w:drawing' + spaces)
  })
  if (!whole || size > MOST) return null
  return xml + [...files].map(([id, { ext, type, mime, data }]) => `<awd:picture id="${id}" ext="${ext}" type="${type}" mime="${mime}" data="${data}"/>`).join('')
}

const relationsOf = part => part.replace(/([^/]+)$/, '_rels/$1.rels')
/** The files behind the relations `ids` of a part; null for one that is not a picture in the package. */
export async function readPictures(zip, part, ids) {
  const found = new Map(), relations = await zip.file(relationsOf(part))?.async('string') || '', types = await zip.file('[Content_Types].xml')?.async('string') || ''
  for (const id of ids) {
    found.set(id, null)
    const tag = [...relations.matchAll(/<Relationship\s[^>]*>/g)].map(m => m[0]).find(one => attr(one, 'Id') === id), target = tag && attr(tag, 'Target')
    if (!target || attr(tag, 'TargetMode') === 'External' || !/\/image$/.test(attr(tag, 'Type'))) continue
    const path = target.startsWith('/') ? target.slice(1) : part.replace(/[^/]+$/, '') + target, ext = path.match(/\.(\w+)$/)?.[1], file = zip.file(path)
    const mime = [...types.matchAll(/<Override\s[^>]*>/g)].map(m => m[0]).find(one => attr(one, 'PartName') === '/' + path) || [...types.matchAll(/<Default\s[^>]*>/g)].map(m => m[0]).find(one => attr(one, 'Extension')?.toLowerCase() === ext?.toLowerCase())
    if (file && ext && mime) found.set(id, { ext, type: attr(tag, 'Type'), mime: attr(mime, 'ContentType'), data: await file.async('base64') })
  }
  return found
}

/** The part with the relations its returned pictures need; their files, relations and types go into the package. */
export async function placePictures(zip, part, xml) {
  if (!xml.includes('<awd:picture ')) return xml
  const name = relationsOf(part), ids = new Map()
  let relations = await zip.file(name)?.async('string') || '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"></Relationships>'
  let types = await zip.file('[Content_Types].xml').async('string'), n = 0
  // A field's drawings stand right before the files it brought.
  const next = xml.replace(/((?:<awd:picture\s[^>]*\/>)+)/g, all => {
    const own = {}
    for (const [tag] of all.matchAll(/<awd:picture\s[^>]*\/>/g)) {
      const data = attr(tag, 'data'), ext = attr(tag, 'ext'), mime = attr(tag, 'mime')
      if (!ids.has(data)) {
        let id, path
        do { n++; id = 'rIdField' + n; path = `word/media/field${n}.${ext}` } while (zip.file(path) || relations.includes(`"${id}"`))
        zip.file(path, data, { base64: true })
        relations = relations.replace(/<Relationships([^>]*)\/>\s*$/, '<Relationships$1></Relationships>').replace('</Relationships>', `<Relationship Id="${id}" Type="${attr(tag, 'type')}" Target="media/field${n}.${ext}"/></Relationships>`)
        const known = [...types.matchAll(/<Default\s[^>]*>/g)].map(m => m[0]).find(one => attr(one, 'Extension')?.toLowerCase() === ext.toLowerCase())
        if (!known) types = types.replace(/(<Types[^>]*>)/, `$1<Default Extension="${ext}" ContentType="${mime}"/>`)
        else if (attr(known, 'ContentType') !== mime) types = types.replace('</Types>', `<Override PartName="/${path}" ContentType="${mime}"/></Types>`)
        ids.set(data, id)
      }
      own[attr(tag, 'id')] = ids.get(data)
    }
    return `<awd:ids ${JSON.stringify(own).replaceAll('"', "'")}/>`
  })
  zip.file(name, relations)
  zip.file('[Content_Types].xml', types)
  let out = '', at = 0
  for (const m of next.matchAll(/<awd:ids ([^>]*)\/>/g)) {
    const own = JSON.parse(m[1].replaceAll("'", '"')), field = next.slice(at, m.index), from = field.lastIndexOf(PICTURES)
    out += field.slice(0, from) + field.slice(from + PICTURES.length).replace(/(\sr:embed=")([^"]*)"/g, (all, before, id) => `${before}${own[id] || id}"`)
    at = m.index + m[0].length
  }
  return out + next.slice(at)
}

// ---- paragraphs

const lastParagraph = (xml, before) => Math.max(xml.lastIndexOf('<w:p>', before), xml.lastIndexOf('<w:p ', before))
const propertiesAt = xml => xml.match(HEAD)?.[0] || ''
/** Whether only runs, bookmarks and the like stand in `xml`, with the last run open. */
function inOneRun(xml) {
  let runs = 0
  for (const [, close, name, empty] of xml.replace(/<w:rPr>[\s\S]*?<\/w:rPr>/g, '').matchAll(/<(\/?)([^\s/>]+)[^>]*?(\/?)>/g)) {
    if (name === 'w:r' && !empty) runs += close ? -1 : 1
    else if (!runs && !/^w:(?:proofErr|bookmark(?:Start|End)|commentRange(?:Start|End))$/.test(name)) return false
  }
  return runs === 1
}
const shows = xml => /<w:(?:t|tab|br|cr|sym|drawing|pict|object|noBreakHyphen|footnoteReference|endnoteReference)[\s/>]/.test(xml)
const PLAIN_END = properties => !/<w:(?:sectPr|pPrChange|ins|del|moveFrom|moveTo)[\s/>]/.test(properties)

/** { data, edit } for a code from `at` that runs over paragraph ends: `edit` gives the first paragraph the format of the last. null when it cannot be one paragraph. */
function packParagraphs(xml, at, data) {
  const start = lastParagraph(xml, at), inside = xml.indexOf('>', start) + 1
  if (start < 0 || xml.lastIndexOf('</w:p>', at) > start) return null
  const first = propertiesAt(xml.slice(inside, at)), before = xml.slice(inside + first.length, at)
  if (!inOneRun(before) || before.lastIndexOf('w:fldCharType="begin"') < 0) return null
  const formats = [first]
  let packed = data.replace(new RegExp(String.raw`(<\/w:p>)((?:\s|<w:(?:bookmark(?:Start|End)|proofErr)\s[^>]*/>)*)<w:p(?:\s[^>]*)?>(${PROPERTIES})?`, 'g'), (all, end, between, properties = '') => {
    formats.push(properties)
    return `${end}${between}<w:p>${properties}`
  })
  const last = formats.at(-1), cut = lastParagraph(packed, packed.length) + '<w:p>'.length
  if (!formats.every(PLAIN_END) || (packed.match(/<w:p[\s>]/g) || []).length !== formats.length - 1) return null
  if (first !== last && shows(before)) return null
  packed = `<awd:first>${first}</awd:first>` + packed.slice(0, cut) + '<awd:last/>' + packed.slice(cut + last.length)
  return { data: packed, edit: [inside, inside + first.length, last], start }
}

/** Makes the paragraphs again that packParagraphs joined. Where the field no longer stands plainly in a paragraph it stays in one. */
export function splitParagraphs(xml) {
  for (let at; (at = xml.indexOf('<awd:first>')) >= 0;) {
    const stop = xml.indexOf('</awd:first>', at), first = xml.slice(at + '<awd:first>'.length, stop), body = stop + '</awd:first>'.length
    const last = xml.indexOf('<awd:last/>', body), start = lastParagraph(xml, at), inside = xml.indexOf('>', start) + 1
    const own = propertiesAt(xml.slice(inside, at)), before = xml.slice(inside + own.length, at)
    const code = xml.slice(body, last), rest = xml.slice(last + '<awd:last/>'.length)
    if (start < 0 || xml.lastIndexOf('</w:p>', at) > start || !inOneRun(before)) {
      xml = xml.slice(0, at) + code.replace(new RegExp(String.raw`</w:p>|<w:p>(?:${PROPERTIES})?`, 'g'), '') + rest
      continue
    }
    // Words written before the field since then keep the format they are shown in. A section ends with the last paragraph.
    const head = shows(before) ? own.replace(/<w:sectPr[\s>][\s\S]*<\/w:sectPr>/, '') : first
    xml = xml.slice(0, inside) + head + before + code + own + rest
  }
  return xml
}

// ---- both

/** A code from `at` to `to` as it can travel, or null; { data, edit, start } (see packParagraphs). */
export function packCode(xml, at, to, carried) {
  let data = xml.slice(at, to)
  if (data.includes('<w:drawing')) {
    data = packPictures(data, xml.match(/<w:\w+\s[^>]*>/)?.[0] || '', carried)
    if (data === null) return null
  }
  const packed = data.includes('</w:p>') ? packParagraphs(xml, at, data) : { data }
  if (packed && data.includes('<awd:picture ')) packed.data = PICTURES + packed.data
  return packed
}
/** What of it the check for plain runs still has to look at. */
export const plainPart = data => data.replace(/<awd:first>[\s\S]*?<\/awd:first>|<awd:[^>]*\/>/g, '').replace(DRAWING, '')
  .replace(/<w:ffData>[\s\S]*?<\/w:ffData>/g, '').replace(new RegExp(String.raw`</w:p>|<w:p>(?:${PROPERTIES})?`, 'g'), '')

// ---- fields taken apart

const TOKENS = /<w:fldChar\b[^>]*?w:fldCharType="(begin|separate|end)"|<w:(?:instrText|delInstrText)\b[^>]*>([^<]*)<|<w:fldSimple\b[^>]*?\sw:instr="([^"]*)"[^>]*?(\/?)>|<\/w:fldSimple>/g
const typeOf = code => (code.trim().match(/^(?:=|[^\s\\"=&]+)/)?.[0] || '').toUpperCase()
/** Counts fields by name, one with others in its code as IF(PAGE,NUMPAGES), into `counts`. */
export function countFields(xml, counts = {}) {
  const open = []
  const close = () => {
    const field = open.pop()
    if (!field) return
    const outer = open.find(one => one.reading), type = typeOf(field.code)
    if (outer) outer.inner.push(type, ...field.inner)
    else { const name = field.inner.length ? `${type}(${field.inner})` : type; counts[name] = (counts[name] || 0) + 1 }
  }
  for (const [token, kind, code, simple, empty] of xml.matchAll(TOKENS)) {
    if (kind === 'begin' || simple !== undefined) {
      open.push({ code: simple || '', inner: [], reading: simple === undefined })
      if (empty) close()
    } else if (kind === 'separate') { if (open.length) open.at(-1).reading = false }
    else if (kind === 'end' || token === '</w:fldSimple>') close()
    else if (open.at(-1)?.reading) open.at(-1).code += code
  }
  return counts
}
const NESTED = 'nested\0'
export const isNestedName = name => name.startsWith(NESTED)
/** One name for the baseline: which kinds of fields `left` has with others in the code, and how many of every kind are in the file. */
export function nestedFields(left, parts) {
  const watched = {}, counts = {}
  for (const xml of left) countFields(xml, watched)
  for (const xml of parts) countFields(xml, counts)
  return [NESTED + JSON.stringify({ watched: Object.keys(watched).filter(name => name.includes('(')), counts })]
}
const typesOf = name => name.split(/[(),]/).filter(Boolean)
/** Whether one of them is gone from `parts` while a piece of it stands there by itself. */
export function tornField(name, parts) {
  const { watched, counts: was } = JSON.parse(name.slice(NESTED.length)), now = {}
  for (const xml of parts) countFields(xml, now)
  const more = Object.keys(now).filter(one => now[one] > (was[one] || 0)).map(typesOf)
  return watched.some(whole => {
    const own = typesOf(whole)
    return (now[whole] || 0) < was[whole] && more.some(piece => piece.length < own.length && piece.every(type => own.includes(type)))
  })
}
