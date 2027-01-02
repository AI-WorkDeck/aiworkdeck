// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// zetaOfficeEngineMenu.js — what became of a click made while the engine's own right-button menu was open.
//
// The engine draws that menu into the canvas. The click that closes it is reported nowhere, and nothing says whether it
// was on an item or next to the menu. The picture does: what the menu covers changes when it opens and changes again
// when it closes. Three small pictures are compared, and only when the right button was used before the click.

const WIDTH = 800          // the pictures are this wide
const CELL = 5             // and compared in squares of this size: a table row next to the menu is only three of them away
const GAP = 4              // squares of one menu are at most this far apart: its empty parts do not change on a white page
const MENU_CELLS = 96      // fewer squares than this are a caret or a selection, not a menu

/** The canvas as it is now, small; null when it cannot be read. */
export function canvasPicture(canvas) {
  try {
    const width = WIDTH, height = Math.round(WIDTH * canvas.height / canvas.width)
    const copy = (canvas.ownerDocument || document).createElement('canvas')
    copy.width = width; copy.height = height
    const g = copy.getContext('2d', { willReadFrequently: true })
    g.drawImage(canvas, 0, 0, width, height)
    return { width, height, data: g.getImageData(0, 0, width, height).data }
  } catch (_) { return null }
}

/** The squares that differ, as a set of numbers (row * columns + column). */
function changed(a, b) {
  const columns = Math.ceil(a.width / CELL), found = new Set()
  for (let y = 0; y < a.height; y++) for (let x = 0; x < a.width; x++) {
    const i = (y * a.width + x) * 4
    if (Math.abs(a.data[i] - b.data[i]) + Math.abs(a.data[i + 1] - b.data[i + 1]) + Math.abs(a.data[i + 2] - b.data[i + 2]) > 24) {
      found.add(Math.floor(y / CELL) * columns + Math.floor(x / CELL))
    }
  }
  return found
}

/** The largest group of squares that lie together, as [column, row] pairs. */
function largest(cells, columns) {
  const left = new Set(cells)
  let best = []
  for (const start of cells) {
    if (!left.delete(start)) continue
    const group = [start]
    for (const c of group) {
      const x = c % columns, y = Math.floor(c / columns)
      for (let dy = -GAP; dy <= GAP; dy++) for (let dx = -GAP; dx <= GAP; dx++) {
        if (x + dx < 0 || x + dx >= columns) continue
        const next = (y + dy) * columns + x + dx
        if (left.delete(next)) group.push(next)
      }
    }
    if (group.length > best.length) best = group
  }
  return best.map(c => [c % columns, Math.floor(c / columns)])
}

/**
 * before: when the right button went down; open: when the click was made; after: now. at: the click, in canvas widths.
 * 'outside': a menu was open, is closed now, and the click was next to it. 'item': the click was on it, and it closes
 * only when an item is chosen. '': no menu, still open, or it cannot be told.
 */
export function clickAndMenu({ before, open, after, at }) {
  if (!before || !open || !after || before.height !== open.height || open.height !== after.height) return ''
  const closed = changed(open, after), columns = Math.ceil(open.width / CELL)
  const menu = largest([...changed(before, open)].filter(c => closed.has(c)), columns)
  if (menu.length < MENU_CELLS) return ''
  const x = Math.floor(at.x * open.width / CELL), y = Math.floor(at.y * open.width / CELL)
  // the caret may stand right next to the menu: a line with only a few squares is not its edge
  const edges = n => { const count = new Map(); for (const c of menu) count.set(c[n], (count.get(c[n]) || 0) + 1); return [...count.keys()].filter(k => count.get(k) > 8) }
  const xs = edges(0), ys = edges(1)
  const deep = Math.min(x - Math.min(...xs), Math.max(...xs) - x, y - Math.min(...ys), Math.max(...ys) - y)
  return deep < -1 ? 'outside' : deep >= 0 ? 'item' : ''
}
