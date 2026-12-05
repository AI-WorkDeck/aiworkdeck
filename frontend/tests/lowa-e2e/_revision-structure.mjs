// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Structural view of the tracked changes in a .docx, for round-trip guards
// (dev-board#1939): what a lawyer would see in Word's review pane, not bytes.
//
// Records, in document order: w:ins / w:del / w:moveFrom / w:moveTo (run-level,
// paragraph-mark or table-row), w:rPrChange and w:pPrChange, each with author,
// date and the text it covers. Plus the comments (author, text), the
// whole-document "accept all" / "reject all" text and the field names (PAGE,
// ...) per story.
//
// Stories: the body first, then every header and footer (named by the
// reference that uses it, e.g. "footer:first", so a writer may renumber the
// part files), then the footnotes and endnotes (separator notes skipped).
// Their records carry the story name; their accept/reject text and fields are
// in `stories`.
//
// Normalisation (each one is a writer choice that changes no revision):
// - adjacent records of the same kind, author and date in one paragraph, with
//   no untracked text between them, are one revision (Writer splits a revision
//   at every run-property boundary and writes one element per run);
// - text is compared with paragraph breaks only; empty trailing paragraphs and
//   empty rPrChange/pPrChange records are ignored;
// - a run-level w:ins/w:del with no content at all (only empty w:r/w:rPr) is
//   ignored: it shows nothing in Word, and Writer drops it on import (seen in
//   fixtures/comment-batch-revisions.docx, written by an older AI WorkDeck).
// Dates are compared exactly. w:date is the author's LOCAL wall-clock time
// with a "Z" that means nothing: that is Word's convention (MS-DOCX 2.12.2.1
// adds w16du:dateUtc for the true UTC instant), and the engine follows it. So
// an imported w:date must come back byte-identical, and w16du:dateUtc, when
// the source has one, must come back too.
import JSZip from 'jszip'
import { JSDOM } from 'jsdom'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const W16DU = 'http://schemas.microsoft.com/office/word/2023/wordml/word16du'
const TRACKED = new Set(['ins', 'del', 'moveFrom', 'moveTo'])
const PROPS = new Set(['rPrChange', 'pPrChange'])
const parser = new (new JSDOM('').window.DOMParser)()

// Anything a reader could see or a field could compute; a revision holding none is empty.
const CONTENT = new Set(['t', 'delText', 'tab', 'br', 'cr', 'drawing', 'pict', 'object', 'fldChar', 'fldSimple', 'instrText', 'delInstrText',
  'sym', 'footnoteReference', 'endnoteReference', 'commentReference', 'noBreakHyphen', 'softHyphen', 'ptab'])
const hasContent = (el) => [...el.getElementsByTagNameNS('*', '*')].some((n) => n.namespaceURI !== W || CONTENT.has(n.localName))
const isW = (n, local) => n && n.nodeType === 1 && n.namespaceURI === W && (!local || n.localName === local)
const textOf = (el) => {
  let s = ''
  for (const n of el.getElementsByTagNameNS(W, '*')) {
    if (n.localName === 't' || n.localName === 'delText') s += n.textContent
    else if (n.localName === 'tab') s += '\t'
  }
  return s
}
const ancestor = (n, local, stop) => {
  for (let p = n.parentNode; p && p !== stop; p = p.parentNode) if (isW(p, local)) return p
  return null
}

/** @param {string} xml word/document.xml @returns {{records: object[], accepted: string, rejected: string, fields: string[]}} */
export function documentRevisions(xml) {
  const doc = parser.parseFromString(xml, 'application/xml')
  return storyRevisions(doc.getElementsByTagNameNS(W, 'body')[0], 'body')
}

// Field names in order: fldSimple and complex fields (first word of the instruction).
function fieldNames(root) {
  const names = []
  let open = null
  for (const n of root.getElementsByTagNameNS(W, '*')) {
    if (n.localName === 'fldSimple') names.push(n.getAttributeNS(W, 'instr') ?? '')
    else if (n.localName === 'fldChar') {
      const type = n.getAttributeNS(W, 'fldCharType')
      if (type === 'begin') { if (open !== null) names.push(open); open = '' } else if (open !== null) { names.push(open); open = null }
    } else if ((n.localName === 'instrText' || n.localName === 'delInstrText') && open !== null) open += n.textContent
  }
  return names.map((s) => s.trim().split(/\s+/)[0].toUpperCase()).filter(Boolean)
}

/** One story (body, header, footer, footnotes, endnotes) rooted at `body`. */
function storyRevisions(body, story) {
  const paragraphs = [...body.getElementsByTagNameNS(W, 'p')]
  const paraIndex = new Map(paragraphs.map((p, i) => [p, i]))
  const raw = []
  let plainSeq = 0 // bumps on every untracked text node: records separated by one never merge
  const walk = (node) => {
    for (const child of node.childNodes) {
      if (child.nodeType !== 1 || child.namespaceURI !== W) continue
      const local = child.localName
      const para = ancestor(child, 'p', body)
      const pi = para ? paraIndex.get(para) : -1
      if (TRACKED.has(local)) {
        const parent = child.parentNode
        const where = isW(parent, 'rPr') && isW(parent.parentNode, 'pPr') ? 'mark' : isW(parent, 'trPr') ? 'row' : 'run'
        const nested = !!ancestor(child, 'ins', body) || !!ancestor(child, 'del', body)
        if (where === 'run' && !hasContent(child)) continue
        raw.push({ story, kind: local, where, nested, author: child.getAttributeNS(W, 'author') ?? '', date: child.getAttributeNS(W, 'date') ?? '',
          dateUtc: child.getAttributeNS(W16DU, 'dateUtc') ?? '',
          text: where === 'run' ? textOf(child) : '', para: pi, plain: plainSeq })
        walk(child)
        continue
      }
      if (PROPS.has(local)) {
        const owner = local === 'rPrChange' ? ancestor(child, 'r', body) : para
        // Only formatting changes over text a reader can see count.
        const text = owner ? textOf(owner) : ''
        if (text) raw.push({ story, kind: local, where: 'run', nested: false, author: child.getAttributeNS(W, 'author') ?? '',
          date: child.getAttributeNS(W, 'date') ?? '', dateUtc: child.getAttributeNS(W16DU, 'dateUtc') ?? '', text, para: pi, plain: plainSeq })
        continue // the old properties inside are not document content
      }
      if ((local === 't' || local === 'tab') && !ancestor(child, 'ins', body) && !ancestor(child, 'del', body)
        && !ancestor(child, 'moveFrom', body) && !ancestor(child, 'moveTo', body)) {
        const run = ancestor(child, 'r', body)
        const formatted = run && [...run.getElementsByTagNameNS(W, 'rPrChange')].length
        if (!formatted) plainSeq++
      }
      walk(child)
    }
  }
  walk(body)
  const records = []
  for (const r of raw) {
    const prev = records.at(-1)
    if (prev && prev.kind === r.kind && prev.where === r.where && prev.nested === r.nested && prev.author === r.author
      && prev.date === r.date && prev.dateUtc === r.dateUtc && prev.para === r.para && prev.plain === r.plain && r.where === 'run') {
      prev.text += r.text
      continue
    }
    records.push({ ...r })
  }
  const view = (keep) => paragraphs.map((p) => {
    let s = ''
    for (const n of p.getElementsByTagNameNS(W, '*')) {
      if (!['t', 'delText', 'tab'].includes(n.localName) || ancestor(n, 'p', body) !== p) continue
      if (!keep(n)) continue
      s += n.localName === 'tab' ? '\t' : n.textContent
    }
    return s
  }).join('\n').replace(/\n+$/, '')
  const inside = (n, kinds) => kinds.some((k) => ancestor(n, k, body))
  const accepted = view((n) => !inside(n, ['del', 'moveFrom']))
  const rejected = view((n) => !inside(n, ['ins', 'moveTo']))
  return { records: records.map(({ plain, ...r }) => r), accepted, rejected, fields: fieldNames(body) }
}

const NOTE_SEPARATORS = new Set(['separator', 'continuationSeparator', 'continuationNotice'])
const RELS = 'http://schemas.openxmlformats.org/package/2006/relationships'

/** @param {string|null} xml word/comments.xml */
export function commentList(xml) {
  if (!xml) return []
  const doc = parser.parseFromString(xml, 'application/xml')
  return [...doc.getElementsByTagNameNS(W, 'comment')].map((c) => ({
    author: c.getAttributeNS(W, 'author') ?? '', text: textOf(c).trim(),
  }))
}

export async function docxRevisionStructure(bytes) {
  const zip = await JSZip.loadAsync(bytes)
  const read = async (name) => (zip.file(name) ? zip.file(name).async('string') : null)
  const xml = await read('word/document.xml')
  const main = documentRevisions(xml)
  const records = [...main.records]
  const stories = {}
  const add = (root, name) => {
    const s = storyRevisions(root, name)
    records.push(...s.records)
    stories[name] = { accepted: s.accepted, rejected: s.rejected, fields: s.fields }
  }
  // Headers and footers, named by reference type (and section number after the first section).
  const target = {}
  const relsXml = await read('word/_rels/document.xml.rels')
  if (relsXml) {
    for (const r of parser.parseFromString(relsXml, 'application/xml').getElementsByTagNameNS(RELS, 'Relationship')) {
      target[r.getAttribute('Id')] = 'word/' + r.getAttribute('Target').replace(/^\/?word\//, '').replace(/^\//, '')
    }
  }
  const doc = parser.parseFromString(xml, 'application/xml')
  let section = 0
  for (const sect of doc.getElementsByTagNameNS(W, 'sectPr')) {
    if (isW(sect.parentNode, 'pPrChange') || isW(sect.parentNode, 'sectPrChange')) continue
    section++
    for (const ref of sect.childNodes) {
      if (!isW(ref, 'headerReference') && !isW(ref, 'footerReference')) continue
      const part = await read(target[ref.getAttributeNS('http://schemas.openxmlformats.org/officeDocument/2006/relationships', 'id')])
      if (!part) continue
      const kind = ref.localName === 'headerReference' ? 'header' : 'footer'
      add(parser.parseFromString(part, 'application/xml').documentElement, `${kind}:${ref.getAttributeNS(W, 'type') || 'default'}${section > 1 ? '#' + section : ''}`)
    }
  }
  for (const kind of ['footnote', 'endnote']) {
    const part = await read(`word/${kind}s.xml`)
    if (!part) continue
    const root = parser.parseFromString(part, 'application/xml').documentElement
    for (const note of [...root.getElementsByTagNameNS(W, kind)]) if (NOTE_SEPARATORS.has(note.getAttributeNS(W, 'type'))) note.remove()
    add(root, kind + 's')
  }
  return { ...main, records, stories, comments: commentList(await read('word/comments.xml')) }
}

const label = (r) => `${r.kind}${r.where !== 'run' ? '/' + r.where : ''}${r.nested ? '(nested)' : ''} by ${r.author} "${r.text}"${r.story && r.story !== 'body' ? ' in ' + r.story : ''}`

/**
 * Compare two structures. Returns a list of human-readable losses (empty =
 * faithful round trip).
 */
export function diffRevisionStructures(before, after) {
  const losses = []
  const key = (r) => [r.story, r.kind, r.where, r.nested, r.author, r.text].join('\u0000')
  const a = before.records, b = after.records
  if (a.length !== b.length) losses.push(`revision count ${a.length} -> ${b.length}`)
  // Ordered alignment (LCS on identity) so one missing record does not cascade.
  const n = a.length, m = b.length
  const L = Array.from({ length: n + 1 }, () => new Int32Array(m + 1))
  for (let i = n - 1; i >= 0; i--) for (let j = m - 1; j >= 0; j--) {
    L[i][j] = key(a[i]) === key(b[j]) ? L[i + 1][j + 1] + 1 : Math.max(L[i + 1][j], L[i][j + 1])
  }
  let i = 0, j = 0
  while (i < n || j < m) {
    if (i < n && j < m && key(a[i]) === key(b[j])) {
      if (a[i].date !== b[j].date) losses.push(`date of ${label(a[i])}: ${a[i].date} -> ${b[j].date || '(none)'}`)
      if (a[i].dateUtc && a[i].dateUtc !== b[j].dateUtc) losses.push(`dateUtc of ${label(a[i])}: ${a[i].dateUtc} -> ${b[j].dateUtc || '(none)'}`)
      i++; j++
    } else if (j < m && (i === n || L[i][j + 1] >= L[i + 1][j])) {
      losses.push(`added ${label(b[j])}`); j++
    } else {
      losses.push(`lost ${label(a[i])}`); i++
    }
  }
  if (before.accepted !== after.accepted) losses.push('accept-all text differs')
  if (before.rejected !== after.rejected) losses.push('reject-all text differs')
  if (before.fields && after.fields && before.fields.join() !== after.fields.join()) losses.push(`fields ${before.fields.join(',')} -> ${after.fields.join(',')}`)
  // Header, footer and note stories; a story the writer omits counts as empty.
  const none = { accepted: '', rejected: '', fields: [] }
  for (const name of new Set([...Object.keys(before.stories || {}), ...Object.keys(after.stories || {})])) {
    const sa = before.stories?.[name] || none, sb = after.stories?.[name] || none
    if (sa.accepted !== sb.accepted) losses.push(`accept-all text differs in ${name}`)
    if (sa.rejected !== sb.rejected) losses.push(`reject-all text differs in ${name}`)
    if (sa.fields.join() !== sb.fields.join()) losses.push(`fields in ${name} ${sa.fields.join(',')} -> ${sb.fields.join(',')}`)
  }
  const ck = (c) => c.author + '\u0000' + c.text
  const ca = before.comments.map(ck), cb = after.comments.map(ck)
  if (ca.join('\u0001') !== cb.join('\u0001')) {
    losses.push(`comments ${JSON.stringify(before.comments)} -> ${JSON.stringify(after.comments)}`)
  }
  return { losses }
}
