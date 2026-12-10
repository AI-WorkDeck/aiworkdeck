// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1202-0230：回收站里右键弹出的是正常文件菜单（发送、加入对话、改标签……），没有还原 / 彻底删除。
// 巡检 1202-2235：右键菜单不认 Esc。
// 跑 FileTree.vue 里真实的方法体。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { collapseToTopmostSelected } from '../../src/utils/fileTreeRecycle.js'

const src = readFileSync(new URL('../../src/components/FileTree.vue', import.meta.url), 'utf8')
function method(name) {
  const head = src.match(new RegExp(`\\n    (async )?${name}\\(([^)]*)\\) \\{\\n`))
  assert.ok(head, name)
  const start = head.index + head[0].length
  const body = src.slice(start, src.indexOf('\n    },\n', start))
  const params = head[2].split(',').map((p) => p.trim()).filter(Boolean)
  const fn = new Function('collapseToTopmostSelected', `return ${head[1] || ''}function (${params.join(', ')}) {${body}\n}`)
  return fn(collapseToTopmostSelected)
}
const NAMES = ['handleContextMenu', 'closeContextMenu', 'closeRecycleMenu', 'onRecycleMenu', 'onContextMenuKeydown']

function vm(viewMode, { selected = [], bin = [] } = {}) {
  const calls = []
  const v = {
    viewMode, showTree: true, expandedFolders: new Set(), multiSelectedIds: [], recycleBin: bin,
    clearChecked: () => calls.push(['clear']),
    showDeleteConfirmDialog: async () => calls.push(['confirm', v.deleteMode, v.deleteIsBatch, v.deleteBatchIds]),
    contextMenu: { visible: false, x: 0, y: 0, targetItem: null, selectionIds: [] },
    recycleMenu: { visible: false, x: 0, y: 0, item: null },
    closeCtxSub() {}, toggleFolder() {}, currentSelectedIds: () => selected, $nextTick() {}, clampContextMenu() {},
    restoreFile: (item) => calls.push(['restore', item.id]),
    permDeleteFile: (item) => calls.push(['perm', item.id]),
  }
  for (const n of NAMES) v[n] = method(n).bind(v)
  return { v, calls }
}
const click = () => ({ clientX: 40, clientY: 60, preventDefault() {}, stopPropagation() {} })

test('right-click in the Recycle Bin opens Restore / Delete Permanently, not the live-file menu', async () => {
  const { v, calls } = vm('recycle')
  v.handleContextMenu({ id: 9, name: 'x.pptx' }, click())
  assert.equal(v.contextMenu.visible, false)
  assert.deepEqual([v.recycleMenu.visible, v.recycleMenu.x, v.recycleMenu.y, v.recycleMenu.item.id], [true, 40, 60, 9])
  await v.onRecycleMenu('restore')
  assert.equal(v.recycleMenu.visible, false)
  v.handleContextMenu({ id: 10 }, click())
  await v.onRecycleMenu('delete')
  assert.deepEqual(calls, [['restore', 9], ['perm', 10]])
})

test('#988 multi-select in the bin: the menu acts on the whole selection', async () => {
  const bin = [{ id: 1, parentId: null, isFolder: true }, { id: 2, parentId: 1 }, { id: 5, parentId: null }]
  const restore = vm('recycle', { selected: [1, 2, 5], bin })
  restore.v.handleContextMenu(bin[2], click())
  await restore.v.onRecycleMenu('restore')
  assert.deepEqual(restore.calls, [['restore', 1], ['restore', 5], ['clear']], 'only the topmost: the folder brings its child')
  const del = vm('recycle', { selected: [2, 5], bin })
  del.v.handleContextMenu(bin[1], click())
  await del.v.onRecycleMenu('delete')
  assert.deepEqual(del.calls, [['confirm', 'hard', true, [2, 5]]])
  const outside = vm('recycle', { selected: [2, 5], bin })
  outside.v.handleContextMenu(bin[0], click())
  assert.deepEqual(outside.v.recycleMenu.selectionIds, [1], 'right-click outside the selection acts on that row only')
})

test('the recycle menu markup offers exactly the two bin actions', () => {
  const block = src.slice(src.indexOf('v-if="recycleMenu.visible"'), src.indexOf('<view v-if="isTagView"'))
  assert.deepEqual([...block.matchAll(/\$t\('([^']+)'\)/g)].map((m) => m[1]), ['fileTree.restore', 'fileTree.hardDeleteTitle'])
})

test('outside the bin the normal menu still opens', () => {
  const { v } = vm('files')
  v.handleContextMenu({ id: 3 }, click())
  assert.equal(v.contextMenu.visible, true)
  assert.equal(v.recycleMenu.visible, false)
})

test('Esc closes either context menu; other keys and closed menus are ignored', () => {
  for (const mode of ['files', 'recycle']) {
    const { v } = vm(mode)
    v.handleContextMenu({ id: 3 }, click())
    let prevented = false
    v.onContextMenuKeydown({ key: 'a', preventDefault() { prevented = true }, stopPropagation() {} })
    assert.equal(prevented, false)
    v.onContextMenuKeydown({ key: 'Escape', preventDefault() { prevented = true }, stopPropagation() {} })
    assert.equal(prevented, true)
    assert.equal(v.contextMenu.visible || v.recycleMenu.visible, false, mode)
  }
  const { v } = vm('files')
  let prevented = false
  v.onContextMenuKeydown({ key: 'Escape', preventDefault() { prevented = true }, stopPropagation() {} })
  assert.equal(prevented, false, 'Esc with no menu open belongs to someone else')
})

test('an empty Recycle Bin says so instead of "No files yet"', () => {
  assert.match(src, /viewMode === 'recycle' \? 'fileTree\.recycleEmpty'/)
})
