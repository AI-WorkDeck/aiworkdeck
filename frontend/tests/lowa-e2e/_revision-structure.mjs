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
// Dates: see compareDates().
import JSZip from 'jszip'
import { JSDOM } from 'jsdom'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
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

/** @param {string} xml word/document.xml @returns {{records: object[], accepted: string, rejected: string}} */
export function documentRevisions(xml) {
  const doc = parser.parseFromString(xml, 'application/xml')
  const body = doc.getElementsByTagNameNS(W, 'body')[0]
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
          text: where === 'run' ? textOf(child) : '', para: pi, plain: plainSeq })
        walk(child)
        continue
      }
      if (PROPS.has(local)) {
        const owner = local === 'rPrChange' ? ancestor(child, 'r', body) : para
        // Only formatting changes over text a reader can see count.
        const text = owner ? textOf(owner) : ''
        if (text) raw.push({ kind: local, where: 'run', nested: false, author: child.getAttributeNS(W, 'author') ?? '',
          date: child.getAttributeNS(W, 'date') ?? '', text, para: pi, plain: plainSeq })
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
      && prev.date === r.date && prev.para === r.para && prev.plain === r.plain && r.where === 'run') {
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

export async function docxRevisionStructure(bytes) {
  const zip = await JSZip.loadAsync(bytes)
  const read = async (name) => (zip.file(name) ? zip.file(name).async('string') : null)
  return { ...documentRevisions(await read('word/document.xml')), comments: commentList(await read('word/comments.xml')) }
}

/**
 * Dates. The engine stamps redlines with local wall-clock time and writes it
 * with a "Z" suffix (_kb awd.md, 2026-11-15). On import it reads the stored
 * value the same naive way, so an untouched revision should come back with the
 * same string. Accepted outcomes, reported separately:
 *  - 'same'        identical string;
 *  - 'local-shift' differs by exactly `tzOffsetMinutes` (the engine applied the
 *                  Z-vs-local quirk on one side); counted as a quirk, not a loss;
 *  - 'seconds'     same minute (Word stores seconds, some writers drop them).
 * Anything else (missing date, other shifts) is a loss.
 */
export function compareDates(before, after, tzOffsetMinutes = 0) {
  if (before === after) return 'same'
  const t0 = Date.parse(before), t1 = Date.parse(after)
  if (!before || !after || Number.isNaN(t0) || Number.isNaN(t1)) return 'lost'
  const diffMin = (t1 - t0) / 60000
  if (Math.abs(diffMin) < 1 && before.slice(0, 16) === after.slice(0, 16)) return 'seconds'
  if (tzOffsetMinutes && Math.abs(Math.abs(diffMin) - Math.abs(tzOffsetMinutes)) < 1) return 'local-shift'
  return 'lost'
}

const label = (r) => `${r.kind}${r.where !== 'run' ? '/' + r.where : ''}${r.nested ? '(nested)' : ''} by ${r.author} "${r.text}"`

/**
 * Compare two structures. Returns a list of human-readable losses (empty =
 * faithful round trip) and the date outcomes seen.
 */
export function diffRevisionStructures(before, after, { tzOffsetMinutes = 0 } = {}) {
  const losses = []
  const dates = { same: 0, 'local-shift': 0, seconds: 0, lost: 0 }
  const key = (r) => [r.kind, r.where, r.nested, r.author, r.text].join('\u0000')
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
      const d = compareDates(a[i].date, b[j].date, tzOffsetMinutes)
      dates[d]++
      if (d === 'lost') losses.push(`date of ${label(a[i])}: ${a[i].date} -> ${b[j].date || '(none)'}`)
      i++; j++
    } else if (j < m && (i === n || L[i][j + 1] >= L[i + 1][j])) {
      losses.push(`added ${label(b[j])}`); j++
    } else {
      losses.push(`lost ${label(a[i])}`); i++
    }
  }
  if (before.accepted !== after.accepted) losses.push('accept-all text differs')
  if (before.rejected !== after.rejected) losses.push('reject-all text differs')
  const ck = (c) => c.author + '\u0000' + c.text
  const ca = before.comments.map(ck), cb = after.comments.map(ck)
  if (ca.join('\u0001') !== cb.join('\u0001')) {
    losses.push(`comments ${JSON.stringify(before.comments)} -> ${JSON.stringify(after.comments)}`)
  }
  return { losses, dates }
}
