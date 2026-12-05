// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Structural view of the tracked changes in a .docx, for round-trip guards
// (dev-board#1939): what a lawyer would see in Word's review pane, not bytes.
//
// Records, in document order: w:ins / w:del / w:moveFrom / w:moveTo (run-level,
// paragraph-mark or table-row), w:rPrChange and w:pPrChange, each with author,
// date and the text it covers. Plus the comments (author, text) and the
// whole-document "accept all" / "reject all" text.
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
// - headers/footers are keyed by ROLE (default/first/even, resolved through
//   sectPr + word/_rels/document.xml.rels), not by part file name: the engine
//   renumbers the parts on export and materialises an empty even pair, while
//   each role keeps its own content and revisions. A part that appears or
//   vanishes carrying no revisions and no text is therefore not a loss.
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

/**
 * @param {string} xml a WordprocessingML part (word/document.xml, or a
 * footnotes/endnotes/header/footer part, whose paragraphs hang off the root
 * element instead of w:body)
 * @returns {{records: object[], accepted: string, rejected: string}}
 */
export function documentRevisions(xml) {
  const doc = parser.parseFromString(xml, 'application/xml')
  const body = doc.getElementsByTagNameNS(W, 'body')[0] || doc.documentElement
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
        raw.push({ kind: local, where, nested, author: child.getAttributeNS(W, 'author') ?? '', date: child.getAttributeNS(W, 'date') ?? '',
          dateUtc: child.getAttributeNS(W16DU, 'dateUtc') ?? '',
          text: where === 'run' ? textOf(child) : '', para: pi, plain: plainSeq })
        walk(child)
        continue
      }
      if (PROPS.has(local)) {
        const owner = local === 'rPrChange' ? ancestor(child, 'r', body) : para
        // Only formatting changes over text a reader can see count.
        const text = owner ? textOf(owner) : ''
        if (text) raw.push({ kind: local, where: 'run', nested: false, author: child.getAttributeNS(W, 'author') ?? '',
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
  return { records: records.map(({ plain, ...r }) => r), accepted, rejected }
}

/** @param {string|null} xml word/comments.xml */
export function commentList(xml) {
  if (!xml) return []
  const doc = parser.parseFromString(xml, 'application/xml')
  return [...doc.getElementsByTagNameNS(W, 'comment')].map((c) => ({
    author: c.getAttributeNS(W, 'author') ?? '', text: textOf(c).trim(),
  }))
}

// Parts besides document.xml that can carry tracked changes a reviewer sees:
// footnotes/endnotes bodies and every header/footer. The engine dropping one
// of these parts (or the revisions inside it) is invisible if only
// document.xml is compared, so each part gets its own structure.
const EXTRA_PART = /^word\/(?:footnotes|endnotes|header\d+|footer\d+)\.xml$/

const R = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'

function partRoleKeys(documentXml, relsXml) {
  const map = new Map()
  if (!documentXml || !relsXml) return map
  const targetById = new Map()
  for (const rel of parser.parseFromString(relsXml, 'application/xml').getElementsByTagName('Relationship')) {
    const target = (rel.getAttribute('Target') || '').replace(/^\//, '')
    targetById.set(rel.getAttribute('Id'), target.startsWith('word/') ? target : 'word/' + target)
  }
  const doc = parser.parseFromString(documentXml, 'application/xml')
  for (const ref of [...doc.getElementsByTagNameNS(W, 'headerReference'), ...doc.getElementsByTagNameNS(W, 'footerReference')]) {
    const part = targetById.get(ref.getAttributeNS(R, 'id'))
    if (part && !map.has(part)) map.set(part, `${ref.localName === 'headerReference' ? 'header' : 'footer'}(${ref.getAttributeNS(W, 'type') || 'default'})`)
  }
  return map
}

export async function docxRevisionStructure(bytes) {
  const zip = await JSZip.loadAsync(bytes)
  const read = async (name) => (zip.file(name) ? zip.file(name).async('string') : null)
  const documentXml = await read('word/document.xml')
  const roles = partRoleKeys(documentXml, await read('word/_rels/document.xml.rels'))
  const parts = {}
  for (const name of Object.keys(zip.files).filter((n) => EXTRA_PART.test(n)).sort()) {
    parts[roles.get(name) || name] = documentRevisions(await read(name))
  }
  return { ...documentRevisions(documentXml), comments: commentList(await read('word/comments.xml')), parts }
}

const label = (r) => `${r.kind}${r.where !== 'run' ? '/' + r.where : ''}${r.nested ? '(nested)' : ''} by ${r.author} "${r.text}"`

function diffRecords(a, b, losses, prefix) {
  const key = (r) => [r.kind, r.where, r.nested, r.author, r.text].join('\u0000')
  if (a.length !== b.length) losses.push(`${prefix}revision count ${a.length} -> ${b.length}`)
  // Ordered alignment (LCS on identity) so one missing record does not cascade.
  const n = a.length, m = b.length
  const L = Array.from({ length: n + 1 }, () => new Int32Array(m + 1))
  for (let i = n - 1; i >= 0; i--) for (let j = m - 1; j >= 0; j--) {
    L[i][j] = key(a[i]) === key(b[j]) ? L[i + 1][j + 1] + 1 : Math.max(L[i + 1][j], L[i][j + 1])
  }
  let i = 0, j = 0
  while (i < n || j < m) {
    if (i < n && j < m && key(a[i]) === key(b[j])) {
      if (a[i].date !== b[j].date) losses.push(`${prefix}date of ${label(a[i])}: ${a[i].date} -> ${b[j].date || '(none)'}`)
      if (a[i].dateUtc && a[i].dateUtc !== b[j].dateUtc) losses.push(`${prefix}dateUtc of ${label(a[i])}: ${a[i].dateUtc} -> ${b[j].dateUtc || '(none)'}`)
      i++; j++
    } else if (j < m && (i === n || L[i][j + 1] >= L[i + 1][j])) {
      losses.push(`${prefix}added ${label(b[j])}`); j++
    } else {
      losses.push(`${prefix}lost ${label(a[i])}`); i++
    }
  }
}

/**
 * Compare two structures. Returns a list of human-readable losses (empty =
 * faithful round trip). Parts beyond document.xml (footnotes, headers, ...)
 * are compared too; their loss lines are prefixed with the part name.
 */
export function diffRevisionStructures(before, after) {
  const losses = []
  diffRecords(before.records, after.records, losses, '')
  if (before.accepted !== after.accepted) losses.push('accept-all text differs')
  if (before.rejected !== after.rejected) losses.push('reject-all text differs')
  const ck = (c) => c.author + '\u0000' + c.text
  const ca = before.comments.map(ck), cb = after.comments.map(ck)
  if (ca.join('\u0001') !== cb.join('\u0001')) {
    losses.push(`comments ${JSON.stringify(before.comments)} -> ${JSON.stringify(after.comments)}`)
  }
  const partNames = [...new Set([...Object.keys(before.parts || {}), ...Object.keys(after.parts || {})])].sort()
  for (const name of partNames) {
    const pb = (before.parts || {})[name], pa = (after.parts || {})[name]
    if (!pb || !pa) {
      const only = pb || pa
      const contentFree = only.records.length === 0 && !only.accepted && !only.rejected
      if (!contentFree) losses.push(`part ${name} ${pb ? 'lost' : 'added'} in round trip`)
      continue
    }
    const prefix = name + ': '
    diffRecords(pb.records, pa.records, losses, prefix)
    if (pb.accepted !== pa.accepted) losses.push(prefix + 'accept-all text differs')
    if (pb.rejected !== pa.rejected) losses.push(prefix + 'reject-all text differs')
  }
  return { losses }
}
