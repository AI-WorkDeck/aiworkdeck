// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { renderMarkdown } from '../../src/utils/markdownRenderer.js'
import { parseTabularCellInner } from '../../src/utils/tabularCellLink.js'

test('renders valid [[cell:tableId:fileId:colId|Label]] as clickable tabular cell citation pill', () => {
  const html = renderMarkdown('重点合同：[[cell:tbl_01:1042:q1|CJ-CG-2019-006.docx · 控制权变更]]。', { vaultLinks: true })
  assert.match(html, /class="tabular-cell-link"/)
  assert.match(html, /data-table-id="tbl_01"/)
  assert.match(html, /data-file-id="1042"/)
  assert.match(html, /data-col-id="q1"/)
  assert.ok(html.includes('CJ-CG-2019-006.docx · 控制权变更'))
  assert.ok(!html.includes('vault-link'), 'Must not be misparsed as a vault wikilink')
})

test('escapes HTML in citation label and rejects non-numeric fileId or XSS attempts', () => {
  const escaped = renderMarkdown('[[cell:t1:42:q1|<img src=x onerror=alert(1)>]]')
  assert.ok(!escaped.includes('<img'), 'Must HTML-escape citation labels')
  assert.ok(escaped.includes('&lt;img'))

  assert.equal(parseTabularCellInner('cell:t1:notanumber:q1|bad'), null)
  assert.equal(parseTabularCellInner('cell:../etc:12:q1|bad'), null)
})

test('externalLink handler excludes .tabular-cell-link and MarkdownPreview dispatches tabular-cell-link', () => {
  const extSrc = readFileSync(new URL('../../src/utils/externalLink.js', import.meta.url), 'utf8')
  assert.ok(extSrc.includes("classList.contains('tabular-cell-link')"), 'externalLink.js must exclude .tabular-cell-link')
  const mdPreviewSrc = readFileSync(new URL('../../src/components/MarkdownPreview.vue', import.meta.url), 'utf8')
  assert.ok(mdPreviewSrc.includes("closest('a.tabular-cell-link')"), 'MarkdownPreview must dispatch tabular-cell-link')
})
