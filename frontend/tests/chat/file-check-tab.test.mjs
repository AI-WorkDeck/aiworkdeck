// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 核查表的整宽标签（dev-board#2460，owner 定）：面板里照旧挂在回答下，另可在中间区开一个整宽分栏表。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { parseFileCheck, fileCheckTabId, joinNames } from '../../src/utils/fileCheck.js'
import { fileCheckTabMethods } from '../../src/pages/project-overview/fileCheckTab.js'
import { serializeTab, restore, resolveLocalizedTabName, TAB_SNAPSHOT_VERSION } from '../../src/pages/project-overview/tabSnapshot.js'
import { NON_FILE_TAB_TYPES } from '../../src/pages/project-overview/fileKind.js'

const src = (p) => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')

const OUTPUT = `已读 3 / 4 份，1 份没能读（见下方未读）；以下结论不含未读的文件。
有相关内容的 2 份：
1. 合同/A.docx (fileId=11)｜结论：可解除｜第3条｜「控制权变更时乙方可解除。」｜要做：取得书面同意
2. 合同/B.docx (fileId=12)｜结论：须同意｜第7条｜「须经对方书面同意。」

未读 1 份：
- 加密.docx (fileId=15)：文件已加密

未发现相关内容的 1 份：合同/C.docx
`
const table = parseFileCheck(OUTPUT)
const vm = () => ({ leftFiles: [{ id: 1, name: 'x.docx' }], rightFiles: [], activeFileIdLeft: 1, activeFileIdRight: null, focusedPane: 'right', splitMode: false,
  $t: (k) => k, $nextTick: (f) => f(), triggerWorkbenchResize() {} })

test('opening the table puts one full-width tab in the main pane and focuses it', () => {
  const state = vm()
  fileCheckTabMethods.openFileCheckTab.call(state, table)
  assert.equal(state.splitMode, false, 'no forced split: the tab is full width')
  assert.equal(state.focusedPane, 'left')
  assert.equal(state.leftFiles.length, 2)
  const tab = state.leftFiles[1]
  assert.equal(tab.tabType, 'file-check')
  assert.equal(tab.name, 'chat.fileCheckTabName')
  assert.equal(state.activeFileIdLeft, tab.id)
  assert.deepEqual(tab.fileCheck, table)
  assert.notEqual(tab.fileCheck, table, 'the tab keeps its own copy')
})

test('the same table again goes back to its tab; a different table gets its own', () => {
  const state = vm()
  fileCheckTabMethods.openFileCheckTab.call(state, table)
  state.activeFileIdLeft = 1
  fileCheckTabMethods.openFileCheckTab.call(state, JSON.parse(JSON.stringify(table)))
  assert.equal(state.leftFiles.length, 2)
  assert.equal(state.activeFileIdLeft, fileCheckTabId(table))
  const other = { ...table, hits: table.hits.slice(0, 1) }
  fileCheckTabMethods.openFileCheckTab.call(state, other)
  assert.equal(state.leftFiles.length, 3)
  assert.notEqual(fileCheckTabId(other), fileCheckTabId(table))
  fileCheckTabMethods.openFileCheckTab.call(state, null)
  fileCheckTabMethods.openFileCheckTab.call(state, { coverage: 'x' })
  assert.equal(state.leftFiles.length, 3)
})

test('the tab survives a restart inside the project, not without one, and follows the UI language', () => {
  const state = vm()
  fileCheckTabMethods.openFileCheckTab.call(state, table)
  const saved = serializeTab(state.leftFiles[1])
  assert.deepEqual(saved.fileCheck, table)
  const snap = { v: TAB_SNAPSHOT_VERSION, left: [saved], right: [], activeLeft: saved.id, splitMode: false }
  assert.equal(restore(snap, { hasProject: true }).leftFiles[0].tabType, 'file-check')
  assert.equal(restore(snap, { hasProject: false }).leftFiles.length, 0)
  assert.equal(serializeTab({ id: 'file-check-x', tabType: 'file-check', name: 'n', fileCheck: { coverage: 'x' } }), null)
  assert.equal(resolveLocalizedTabName({ tabType: 'file-check' }, (k) => k), 'chat.fileCheckTabName')
  assert.ok(NON_FILE_TAB_TYPES.includes('file-check'))
})

test('the grid is a real five-column table with the unread rows and the no-match list', () => {
  const grid = src('components/chat/FileCheckGrid.vue')
  const heads = [...grid.matchAll(/<th scope="col">\{\{ \$t\('(chat\.fileCheckCol\w+)'\) \}\}<\/th>/g)].map((m) => m[1])
  assert.deepEqual(heads, ['chat.fileCheckColFile', 'chat.fileCheckColResult', 'chat.fileCheckColClause', 'chat.fileCheckColQuote', 'chat.fileCheckColTodo'])
  assert.match(grid, /<tr v-for="row in unread"[^>]*class="is-unread"/)
  assert.match(grid, /<td colspan="3">\{\{ row\.reason \}\}<\/td>/)
  assert.match(grid, /chat\.fileCheckNoneToggle/)
  assert.match(grid, /position: sticky; top: 0/)
  // uni-app H5 turns a bare <button> into a boxed uni-button: the grid uses real native buttons, as the panel table does
  assert.doesNotMatch(grid, /<button\b/)
  // a one-word finding (Compensation due) wraps at the space, not inside the word
  assert.match(grid, /\.grid td\.grid-result \{ overflow-wrap: break-word; \}/)
})

test('the no-match names use the separator of the interface language', () => {
  assert.equal(joinNames(['a.docx', 'b.docx'], 'zh-CN'), 'a.docx、b.docx')
  assert.equal(joinNames(['a.docx', 'b.docx'], 'ja-JP'), 'a.docx、b.docx')
  assert.equal(joinNames(['a.docx', 'b.docx'], 'en-US'), 'a.docx, b.docx')
  assert.equal(joinNames(undefined, 'en-US'), '')
  for (const f of ['components/chat/FileCheckGrid.vue', 'components/chat/FileCheckTable.vue']) {
    assert.doesNotMatch(src(f), /join\('、'\)/, f)
  }
})

test('the panel table offers the tab only when the host can open it, and the host renders it in both panes', () => {
  const panel = src('components/chat/FileCheckTable.vue')
  assert.match(panel, /v-if="canOpenTab"[^>]*@click="\$emit\('open-tab'\)"/)
  const chat = src('components/ChatInterface.vue')
  assert.match(chat, /openFileCheckTab: \{ default: null \}/)
  assert.match(chat, /:can-open-tab="!!openFileCheckTab"\n\s+@open-tab="openFileCheckTab\(fileCheckFor\(turn, msg\)\)"/)
  const page = src('pages/project-overview/project-overview.vue')
  assert.match(page, /openFileCheckTab: \(table, matter = null\) => this\.openFileCheckTab\(table, matter\)/)
  for (const side of ['Left', 'Right']) {
    assert.match(page, new RegExp(`<FileCheckGrid\\n\\s+v-else-if="activeFile${side}\\.tabType === 'file-check'"`))
  }
  assert.match(src('pages/project-overview/fileOpenTabs.js'), /tabType === 'file-check'\) return GLYPHS\.listChecks/)
})

test('every locale names the tab and the link', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  for (const loc of readdirSync(dir, { withFileTypes: true }).filter((e) => e.isDirectory()).map((e) => e.name)) {
    const chat = (await import(new URL(`${loc}/chat.js`, dir))).default
    assert.ok(chat.fileCheckOpenTab, `${loc} fileCheckOpenTab`)
    assert.ok(chat.fileCheckTabName, `${loc} fileCheckTabName`)
  }
})
