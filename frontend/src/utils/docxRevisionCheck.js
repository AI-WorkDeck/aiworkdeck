// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Which tracked changes of a docx did the editor not recognise when it opened the file? (dev-board#3136)
// When the engine misses one, inserted words look like settled text and deleted words come back as if they were
// still in the contract. This compares the words marked in the file with the words marked in the open document.
//
// It compares characters per kind (inserted / deleted), never the number of revisions: the engine joins neighbouring
// revisions of one author, splits one across cells, and turns a matching delete + insert into a move. None of that
// changes which characters are marked. Authors, dates and format-only revisions are not looked at.

import { readZipEntryText } from './docxAppProps.js'

const WORD_NS = ['http://schemas.openxmlformats.org/wordprocessingml/2006/main', 'http://purl.oclc.org/ooxml/wordprocessingml/main']
const HAS_REVISION = /<(?:[\w.-]+:)?(?:ins|del|moveFrom|moveTo)[\s>/]/
const TOKEN = /<(?:!--[\s\S]*?--|\?[\s\S]*?\?|!\[CDATA\[[\s\S]*?\]\]|(?:[^<>"']|"[^"]*"|'[^']*')*)>|[^<]+/g
const SLICE_MS = 8
// Containers whose last paragraph mark the engine never marks: there is nothing after it to join with.
const STORIES = new Set(['body', 'tc', 'txbxContent', 'hdr', 'ftr', 'footnote', 'endnote', 'comment'])
const REVISION_KIND = { ins: 'ins', moveTo: 'ins', del: 'del', moveFrom: 'del' }

const attr = (tag, name) => { const m = new RegExp('[\\s](?:[\\w.-]+:)?' + name + '\\s*=\\s*(?:"([^"]*)"|\'([^\']*)\')').exec(tag); return m ? (m[1] ?? m[2]) : '' }
const isOff = (v) => v === '0' || v === 'false' || v === 'off'
const ENTITIES = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" }
const unescapeXml = (s) => s.includes('&') ? s.replace(/&(?:#x([\da-f]+)|#(\d+)|(\w+));/gi, (all, hex, dec, name) =>
  hex ? String.fromCodePoint(parseInt(hex, 16)) : dec ? String.fromCodePoint(Number(dec)) : ENTITIES[name] ?? all) : s

const empty = () => ({ ins: '', del: '', insMarks: 0, delMarks: 0, rows: 0 })

/** Adds the revisions of one XML part to `out`. Yields to the page every few milliseconds. */
export async function collectPartRevisions(xml, out, pause = () => new Promise((r) => setTimeout(r, 0))) {
  const ns = [...xml.slice(0, 20000).matchAll(/\sxmlns:([\w.-]+)\s*=\s*["']([^"']*)["']/g)].find((m) => WORD_NS.includes(m[2]))
  const prefix = ns ? ns[1] + ':' : null
  if (!prefix) return
  const stack = []       // local names of the open elements ('' = not WordprocessingML)
  const marks = []       // run-level revisions around the current position
  const fields = []      // open complex fields: { instr, result }
  const paras = []       // revision kind of the paragraph mark, one entry per open paragraph
  let pending = null     // a revised mark waiting to see whether another paragraph follows
  let rowSeen = false    // this table row is already counted
  let skip = 0           // depth inside mc:Fallback
  let started = Date.now()
  let n = 0
  TOKEN.lastIndex = 0
  const re = new RegExp(TOKEN.source, 'g')
  for (let m = re.exec(xml); m; m = re.exec(xml)) {
    if ((++n & 511) === 0 && Date.now() - started > SLICE_MS) { await pause(); started = Date.now() }
    const tok = m[0]
    if (tok[0] !== '<') {
      if (skip) continue
      const leaf = stack[stack.length - 1]
      if (leaf === 'instrText' && fields.length) { fields[fields.length - 1].instr += tok; continue }
      if ((leaf !== 't' && leaf !== 'delText') || !marks.length) continue
      if (fields.some((f) => f.result && !/^\s*(?:HYPERLINK|TOC)\b/i.test(f.instr))) continue
      out[marks.includes('del') ? 'del' : 'ins'] += unescapeXml(tok)
      continue
    }
    if (tok[1] === '!' || tok[1] === '?') continue
    const closing = tok[1] === '/'
    const selfClosing = !closing && tok[tok.length - 2] === '/'
    const full = /^<\/?([^\s/>]+)/.exec(tok)[1]
    const name = full.startsWith(prefix) ? full.slice(prefix.length) : ''
    if (/(?:^|:)Fallback$/.test(full)) { if (closing) skip--; else if (!selfClosing) skip++; continue }
    if (skip) continue
    if (closing) {
      stack.pop()
      if (name === 'fldSimple') fields.pop()
      if (name in REVISION_KIND && marks.length && !propertyParent(stack)) marks.pop()
      else if (name === 'p') { const kind = paras.pop(); pending = kind || null }
      else if (STORIES.has(name)) pending = null
      continue
    }
    const parent = stack[stack.length - 1]
    if (name in REVISION_KIND) {
      const kind = REVISION_KIND[name]
      if (parent === 'trPr') { if (!rowSeen) out.rows++; rowSeen = true }
      else if (parent === 'rPr') { if (stack[stack.length - 2] === 'pPr') paras[paras.length - 1] = kind }
      else if (!selfClosing) marks.push(kind)
    } else if (name === 'p') {
      if (pending) out[pending + 'Marks']++
      pending = null
      if (!selfClosing) paras.push('')
    } else if (name === 'tbl') pending = null
    else if (name === 'trPr') rowSeen = false
    else if (name === 'fldChar') {
      const type = attr(tok, 'fldCharType')
      if (type === 'begin') fields.push({ instr: '', result: false })
      else if (type === 'separate' && fields.length) fields[fields.length - 1].result = true
      else if (type === 'end') fields.pop()
    } else if (name === 'fldSimple') {
      if (!selfClosing) fields.push({ instr: attr(tok, 'instr'), result: true })
    } else if ((name === 'br' && ['', 'textWrapping'].includes(attr(tok, 'type')) || name === 'cr') && marks.length) {
      out[(marks.includes('del') ? 'del' : 'ins') + 'Marks']++
    }
    if (!selfClosing) stack.push(name)
  }
}
const propertyParent = (stack) => { const p = stack[stack.length - 1]; return p === 'trPr' || p === 'rPr' }

/** The revisions written in the file, or null when it has none (or cannot be read). */
export async function readDocxRevisions(bytes, readPart = readZipEntryText) {
  const out = empty()
  const body = await readPart(bytes, 'word/document.xml')
  if (typeof body !== 'string') return null
  if (HAS_REVISION.test(body)) await collectPartRevisions(body, out)
  const rels = await readPart(bytes, 'word/_rels/document.xml.rels')
  const targets = new Map()
  if (typeof rels === 'string') for (const [tag] of rels.matchAll(/<Relationship\b[^>]*>/g)) {
    const target = attr(tag, 'Target')
    targets.set(attr(tag, 'Id'), target.startsWith('/') ? target.slice(1) : 'word/' + target)
  }
  const parts = await shownParts(bytes, body, targets, readPart)
  for (const name of parts) {
    const xml = await readPart(bytes, name)
    if (typeof xml === 'string' && HAS_REVISION.test(xml)) await collectPartRevisions(xml, out)
  }
  return out.ins || out.del || out.insMarks || out.delMarks || out.rows ? out : null
}

// Headers and footers that are written in the file but switched off (no title page, no odd/even pages) never show.
async function shownParts(bytes, body, targets, readPart) {
  const names = new Set()
  const refs = [...body.matchAll(/<\w+:sectPr\b[\s\S]*?<\/\w+:sectPr>/g)].flatMap(([sect]) => {
    const title = /<\w+:titlePg\b[^>]*>/.exec(sect)
    const first = !!title && !isOff(attr(title[0], 'val'))
    return [...sect.matchAll(/<\w+:(?:header|footer)Reference\b[^>]*>/g)].map(([tag]) => ({ type: attr(tag, 'type'), id: attr(tag, 'id'), first }))
  })
  let even = null
  for (const ref of refs) {
    if (ref.type === 'first' && !ref.first) continue
    if (ref.type === 'even') {
      if (even === null) {
        const settings = await readPart(bytes, 'word/settings.xml')
        const tag = typeof settings === 'string' && /<\w+:evenAndOddHeaders\b[^>]*>/.exec(settings)
        even = !!tag && !isOff(attr(tag[0], 'val'))
      }
      if (!even) continue
    }
    if (targets.has(ref.id)) names.add(targets.get(ref.id))
  }
  if (/<\w+:footnoteReference\b/.test(body)) names.add('word/footnotes.xml')
  if (/<\w+:endnoteReference\b/.test(body)) names.add('word/endnotes.xml')
  return names
}

const ignorable = /[\s\u00ad\u200b-\u200f\u2060\ufeff\u0000-\u001f\ufff9-\ufffc]/
function charsOf(text) { const m = new Map(); for (const c of text) if (!ignorable.test(c)) m.set(c, (m.get(c) || 0) + 1); return m }
function missingChars(want, have) { let n = 0; const h = charsOf(have); for (const [c, k] of charsOf(want)) n += Math.max(0, k - (h.get(c) || 0)); return n }

/** What the file marks and the open document does not. `shown` has the same shape as readDocxRevisions(). */
export function revisionsNotShown(file, shown) {
  const lost = {
    ins: missingChars(file.ins, shown.ins), del: missingChars(file.del, shown.del),
    insMarks: Math.max(0, file.insMarks - shown.insMarks), delMarks: Math.max(0, file.delMarks - shown.delMarks),
    rows: Math.max(0, file.rows - shown.rows),
  }
  return Object.values(lost).some(Boolean) ? lost : null
}

const wait = (ms) => new Promise((r) => setTimeout(r, ms))

/**
 * Compares the opened file with the open document; resolves to what is missing, or null when nothing is, or when it
 * cannot be told (unreadable part, engine error, another document by now). Never throws.
 *
 * `execute(action, params)` talks to the engine, `isCurrent()` says whether this document is still the one shown and
 * `isEdited()` whether the user changed it. Accepting, rejecting or typing takes revisions away, so once the document
 * was changed before the first complete answer, nothing is compared any more and nothing is said.
 */
export async function findRevisionsNotShown({ bytes, execute, isCurrent = () => true, isEdited = () => false, retryMs = 1500, retries = 4 }) {
  try {
    const file = await readDocxRevisions(bytes)
    if (!file || !isCurrent()) return null
    for (let i = 0; i <= retries; i++) {
      if (i) await wait(retryMs)
      if (!isCurrent() || isEdited()) return null
      const shown = await execute('get_opened_revisions', { rows: file.rows > 0 })
      if (!isCurrent() || isEdited()) return null
      // a long document keeps the engine busy with layout after it opens: the read can time out before its turn
      if (shown?.code === 'REVIEW_READ_SUPERSEDED' || shown?.code === 'EDITOR_RESULT_TIMEOUT') continue
      if (!shown?.success || shown.unreadable) return null
      return revisionsNotShown(file, shown)
    }
  } catch (e) { /* a missing notice is better than an error about it */ }
  return null
}
