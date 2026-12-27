// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// #2657 block 2: after an export the engine says what the place typed into last holds (export_document `verify`: the
// texts of the shapes on that slide, or a cell's value, text, formula or emptiness). This reads it back from the
// exported bytes, exactly. Answers:
//   true   the saved bytes hold it
//   false  they positively do not (or a part they must have is missing)
//   null   it cannot be compared (the expectation is incomplete, the bytes are not a zip): never taken as saved
import { readZipEntryText, MISSING_PART } from './docxAppProps.js'

class Unreadable extends Error {}
// a part the bytes must have: its text; missing → the answer is false; unreadable bytes → null (not comparable)
async function part(bytes, name) {
  const t = await readZipEntryText(bytes, name)
  if (t === null) throw new Unreadable(name)
  return t === MISSING_PART ? null : t
}

function decodeXml(s) {
  return s.replace(/&(lt|gt|amp|quot|apos|#\d+|#x[0-9a-f]+);/gi, (m, e) => {
    const k = e.toLowerCase()
    if (k === 'lt') return '<'
    if (k === 'gt') return '>'
    if (k === 'amp') return '&'
    if (k === 'quot') return '"'
    if (k === 'apos') return "'"
    const n = k[1] === 'x' ? parseInt(k.slice(2), 16) : parseInt(k.slice(1), 10)
    return Number.isFinite(n) ? String.fromCodePoint(n) : m
  })
}
// Excel escapes characters in strings as _xHHHH_; _x005F_ is a literal underscore (so _x005F_x0041_ reads "_x0041_").
const decodeExcel = (s) => decodeXml(s).replace(/_x([0-9A-Fa-f]{4})_/g, (m, h) => String.fromCharCode(parseInt(h, 16)))
const lines = (s) => String(s).replace(/\r\n?/g, '\n')

function allText(xml, tag) {
  let out = ''
  const re = new RegExp('<' + tag + '(?:\\s[^>]*)?>([\\s\\S]*?)</' + tag + '>|<' + tag + '(?:\\s[^>]*)?/>', 'g')
  let m
  while ((m = re.exec(xml))) out += m[1] || ''
  return out
}

// The direct <p:sp> children of the slide's shape tree (a group's shapes are not counted: the model reads a group as
// one shape without text). Each: { text, field }.
function topLevelShapes(xml) {
  const tree = /<p:spTree(?:\s[^>]*)?>([\s\S]*)<\/p:spTree>/.exec(xml)
  if (!tree) return null
  const body = tree[1]
  const shapes = []
  const re = /<(\/?)p:(sp|grpSp)(?:\s[^>]*)?(\/?)>/g
  let depth = 0, start = -1, m
  while ((m = re.exec(body))) {
    const close = m[1] === '/', selfClose = m[3] === '/'
    if (selfClose) continue
    if (!close) {
      if (depth === 0 && m[2] === 'sp') start = re.lastIndex
      depth++
    } else {
      depth--
      if (depth === 0 && m[2] === 'sp' && start >= 0) { shapes.push(body.slice(start, m.index)); start = -1 }
    }
  }
  return shapes.map((sp) => {
    const txBody = /<p:txBody(?:\s[^>]*)?>([\s\S]*?)<\/p:txBody>/.exec(sp)
    if (!txBody) return { text: '', field: false }
    const paras = []
    const pre = /<a:p(?:\s[^>]*)?>([\s\S]*?)<\/a:p>|<a:p(?:\s[^>]*)?\/>/g
    let p
    while ((p = pre.exec(txBody[1]))) {
      const inner = p[1] || ''
      let t = ''
      const tre = /<a:br(?:\s[^>]*)?\/>|<a:br(?:\s[^>]*)?>[\s\S]*?<\/a:br>|<a:t(?:\s[^>]*)?>([\s\S]*?)<\/a:t>|<a:t(?:\s[^>]*)?\/>/g
      let r
      while ((r = tre.exec(inner))) t += r[0].startsWith('<a:br') ? '\n' : decodeXml(r[1] || '')
      paras.push(t)
    }
    return { text: lines(paras.join('\n')), field: /<a:fld[\s>]/.test(txBody[1]) }
  })
}

function impressMatches(xml, texts) {
  const shapes = topLevelShapes(xml)
  if (!shapes) return false
  const want = texts.map(lines)
  const fields = shapes.filter((s) => s.field && s.text !== '').length
  const have = shapes.filter((s) => !s.field && s.text !== '').map((s) => s.text)
  // every text shape in the file is one the model has, exactly; the model may have up to one more shape per field shape
  // (a slide number reads differently in the model and the file)
  const left = want.slice()
  for (const t of have) {
    const i = left.indexOf(t)
    if (i < 0) return false
    left.splice(i, 1)
  }
  return left.length <= fields
}

// Calc formulas from the model (UNO API grammar: =SUM(A1;B1), $Sheet2.A1) against the file (SUM(A1,B1), Sheet2!A1).
function normFormula(f) {
  let s = String(f).trim().replace(/^=/, '').replace(/_xlfn\.|_xlws\./g, '')
  let out = '', q = false
  for (let i = 0; i < s.length; i++) {
    const c = s[i]
    if (c === '"') { q = !q; out += c; continue }
    if (q) { out += c; continue }
    if (c === ';') out += ','
    else if (!/\s/.test(c)) out += c.toUpperCase()
  }
  return out.replace(/\$?('(?:[^']|'')+'|[A-Z_][\w]*)\.(?=\$?[A-Z]{1,3}\$?\d)/g, '$1!').replace(/\$/g, '')
}
const sameNumber = (a, b) => Number.isFinite(a) && Number.isFinite(b) && (a === b || a.toPrecision(15) === b.toPrecision(15))

async function cellText(bytes, type, body, v) {
  if (type === 's') {
    if (v == null) return { missing: true }
    const shared = await part(bytes, 'xl/sharedStrings.xml')
    if (shared == null) return { missing: true }
    const items = []
    const re = /<si(?:\s[^>]*)?>([\s\S]*?)<\/si>|<si(?:\s[^>]*)?\/>/g
    let m
    while ((m = re.exec(shared))) items.push(m[1] || '')
    const si = items[Number(v)]
    if (si == null) return { missing: true }
    // only the text runs: phonetic guides (<rPh>, <phoneticPr>) are not part of the value
    return { text: decodeExcel(allText(si.replace(/<rPh(?:\s[^>]*)?>[\s\S]*?<\/rPh>/g, '').replace(/<phoneticPr[^>]*\/>/g, ''), 't')) }
  }
  if (type === 'inlineStr') {
    const is = /<is(?:\s[^>]*)?>([\s\S]*?)<\/is>/.exec(body)
    if (!is) return { missing: true }
    return { text: decodeExcel(allText(is[1].replace(/<rPh(?:\s[^>]*)?>[\s\S]*?<\/rPh>/g, ''), 't')) }
  }
  if (type === 'str') return v == null ? { missing: true } : { text: decodeExcel(v) }
  return { notText: true }
}

async function calcMatches(bytes, verify) {
  const xml = await part(bytes, 'xl/worksheets/sheet' + (verify.sheet + 1) + '.xml')
  if (xml == null) return false
  const ref = String(verify.cell)
  const m = new RegExp('<c\\s[^>]*\\br="' + ref + '"[^>]*?(?:/>|>([\\s\\S]*?)</c>)').exec(xml)
  const body = m ? (m[1] || '') : null
  if (verify.empty) {
    if (body == null) return true
    return !/<(v|f|is)[\s>/]/.test(body)
  }
  if (body == null) return false
  const tag = /^<c\s[^>]*?\bt="([^"]+)"/.exec(m[0])
  const type = tag ? tag[1] : 'n'
  const vm = /<v(?:\s[^>]*)?>([\s\S]*?)<\/v>/.exec(body)
  const v = vm ? vm[1] : null
  const fm = /<f(?:\s[^>]*)?>([\s\S]*?)<\/f>|<f(?:\s[^>]*)?\/>/.exec(body)
  const value = () => {
    if ('value' in verify) {
      if (v == null || !(type === 'n' || type === 'b')) return false
      return sameNumber(Number(v), Number(verify.value))
    }
    return undefined
  }
  if ('formula' in verify) {
    if (!fm) return false
    let valueOk = value()
    if (valueOk === undefined && 'text' in verify) valueOk = type === 'str' && v != null && lines(decodeExcel(v)) === lines(verify.text)
    if (valueOk === false) return false
    const f = fm[1] == null ? '' : decodeXml(fm[1])
    if (!f) return null // a shared formula's other cells carry no text
    if (normFormula(f) !== normFormula(verify.formula)) return null // same result, formula read differently: not comparable
    return valueOk === undefined ? null : true // an error result: the value is not compared
  }
  if (fm) return false // the cell is a formula in the file, a plain value in the model
  if ('value' in verify) return value()
  if ('text' in verify) {
    const got = await cellText(bytes, type, body, v)
    if (got.missing || got.notText) return false
    return lines(got.text) === lines(verify.text)
  }
  return null
}

// OLE2 compound file (the .ppt/.xls/.doc formats): D0 CF 11 E0 A1 B1 1A E1
const CFB_MAGIC = [0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1]
function isCompoundFile(bytes) {
  const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes.buffer || bytes)
  if (u8.length < 512) return false
  for (let i = 0; i < CFB_MAGIC.length; i++) if (u8[i] !== CFB_MAGIC[i]) return false
  return true
}
// The expectation names a place completely (what a zip read-back would compare).
function completeExpectation(verify) {
  if (verify.kind === 'impress') return Number.isInteger(verify.slide) && Array.isArray(verify.texts)
  if (verify.kind === 'calc') return Number.isInteger(verify.sheet) && !!verify.cell
  return false
}

export async function exportHasLatestInput(bytes, verify) {
  if (!verify || !bytes || verify.unknown || verify.pending) return null
  // A binary file has no zip parts to read back. The worker marks the expectation when it was read from the model in the
  // same synchronous command, right after the store, with every key drained (see export_document): that is the
  // evidence here. Without the mark, or for any other bytes, the zip read-back below decides (a CFB file gives null).
  if (verify.modelReadAfterStore === true && isCompoundFile(bytes)) return completeExpectation(verify) ? true : null
  try {
    if (verify.kind === 'impress') {
      if (!Number.isInteger(verify.slide) || !Array.isArray(verify.texts)) return null
      const xml = await part(bytes, 'ppt/slides/slide' + (verify.slide + 1) + '.xml')
      if (xml == null) return false
      return impressMatches(xml, verify.texts)
    }
    if (verify.kind === 'calc') {
      if (!Number.isInteger(verify.sheet) || !verify.cell) return null
      return await calcMatches(bytes, verify)
    }
  } catch (e) { return null }
  return null
}
