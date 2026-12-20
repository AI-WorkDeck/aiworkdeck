// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 表格审阅格级引用 [[cell:tableId:fileId:colId|显示名]] 的 markdown-it 插件（dev-board#2557）。
// 仅匹配合法的 tableId / 数字 fileId / colId，渲染为可点击内联引用胶囊，点击后由工作台跳回对应行+列并打开出处栏。

const CELL_INNER = /^cell:([A-Za-z0-9._-]{1,64}):(\d{1,20}):([A-Za-z0-9._-]{1,64})(?:\\?\|([^\]\r\n]{1,240}))?$/

export function parseTabularCellInner(inner) {
  const m = CELL_INNER.exec(String(inner || '').trim())
  if (!m) return null
  const tableId = m[1]
  const fileId = m[2]
  const colId = m[3]
  const label = (m[4] || `${fileId} · ${colId}`).trim()
  return { tableId, fileId, colId, label }
}

/**
 * markdown-it 行内插件：须在 wikiLinkPlugin 之前注册，确保 [[cell:...]] 不会被当作知识库笔记链接。
 */
export function tabularCellLinkPlugin(md) {
  md.inline.ruler.before('link', 'tabular_cell_link', (state, silent) => {
    const src = state.src
    const pos = state.pos
    if (src.charCodeAt(pos) !== 0x5b || src.charCodeAt(pos + 1) !== 0x5b) return false
    if (src.slice(pos + 2, pos + 7) !== 'cell:') return false
    const close = src.indexOf(']]', pos + 7)
    if (close < 0) return false
    const inner = src.slice(pos + 2, close)
    const parsed = parseTabularCellInner(inner)
    if (!parsed) return false
    if (!silent) {
      const token = state.push('tabular_cell_link', '', 0)
      token.meta = parsed
    }
    state.pos = close + 2
    return true
  })

  md.renderer.rules.tabular_cell_link = (tokens, idx) => {
    const { tableId, fileId, colId, label } = tokens[idx].meta
    const esc = md.utils.escapeHtml
    return `<a class="tabular-cell-link" href="#" data-table-id="${esc(tableId)}" data-file-id="${esc(fileId)}" data-col-id="${esc(colId)}">${esc(label)}</a>`
  }
}
