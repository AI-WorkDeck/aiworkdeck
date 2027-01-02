// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Table rows that start after the table's left edge or end before its right edge (w:gridBefore, w:gridAfter). The engine
// writes the gap out as real empty cells, whose paragraphs make the row higher in Word and push its columns about.
// utils/docxEngineShape.js marks the first and last cell of such a row with hidden bookmarks before opening, and refuses,
// with a copy, a save in which a marked row has lost its gap. A row or table somebody deleted takes its marks along.

const GAPS = ['w:gridBefore', 'w:gridAfter']
const TAGS = /<(\/?)w:(tbl|tr|tc)(?=[\s>])[^>]*>/g

/** Every row of every table, nested ones too, as { start, inside, end, cells: [{ inside, end }] }; the inner ones first. */
function rowsOf(xml) {
  const rows = [], open = []
  for (const m of xml.matchAll(TAGS)) {
    if (m[0].endsWith('/>')) continue
    const end = m.index + m[0].length, [, close, name] = m
    if (!close) { open.push({ name, start: m.index, inside: end, cells: [] }); continue }
    const item = open.pop()
    if (item?.name !== name) return []
    item.end = end
    if (name === 'tr') rows.push(item)
    else if (name === 'tc' && open.at(-1)?.name === 'tr') open.at(-1).cells.push(item)
  }
  return rows.filter(row => row.cells.length)
}
/** The gaps a row has now; the former properties a tracked change keeps do not count. */
function gapsOf(xml, row) {
  const head = xml.slice(row.inside, row.cells[0].start).split('<w:trPrChange')[0]
  return GAPS.filter(name => new RegExp('<' + name + '\\s[^>]*w:val="0*[1-9]').test(head))
}

/** Marks the rows that have gaps. `mark(gaps)` keeps them and gives the bookmark's XML. */
export function markGaps(xml, mark) {
  if (!GAPS.some(name => xml.includes('<' + name + ' '))) return xml
  // A bookmark in the cell a document opens with loses the framed paragraph before it.
  const framed = xml.indexOf('<w:framePr '), first = framed < 0 ? -1 : xml.indexOf('<w:tc>', framed), edits = []
  for (const row of rowsOf(xml)) {
    const gaps = gapsOf(xml, row)
    if (!gaps.length) continue
    for (const cell of new Set([row.cells[0], row.cells.at(-1)])) {
      // The last thing in a cell is a paragraph.
      const [, tag, tail] = xml.slice(cell.inside, cell.end).match(/(<\/w:p>|<w:p(?: [^>]*)?\/>)(\s*<\/w:tc>)$/) || []
      if (!tag || cell.start === first) continue
      const to = cell.end - tail.length, from = to - tag.length
      edits.push(tag[1] === '/' ? [from, from, mark(gaps)] : [from, to, tag.slice(0, -2) + '>' + mark(gaps) + '</w:p>'])
    }
  }
  let out = '', at = 0
  for (const [from, to, text] of edits.sort((a, b) => a[0] - b[0])) { out += xml.slice(at, from) + text; at = to }
  return out + xml.slice(at)
}

/** Whether a marked row is still there without one of its gaps. `marks`: [position, the gaps it had]. */
export function gapLost(xml, marks) {
  const rows = marks.length ? rowsOf(xml) : []
  return marks.some(([at, gaps]) => {
    const row = rows.find(row => at > row.start && at < row.end)
    return !!row && gaps.some(name => !gapsOf(xml, row).includes(name))
  })
}
