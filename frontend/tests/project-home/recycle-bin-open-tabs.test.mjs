// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2024（巡检 20261204-2130）：文件或它所在的文件夹移入回收站后，已打开的标签照常
// 可编辑、自动保存继续写进回收站里那份，没有任何提示。
// 修法（前端；后端拒收保存见 awd backend 的 FILE_IN_RECYCLE_BIN 409，dev-board#2021）：
// 1) 删除前把被删项连同文件夹子孙里已打开、未落盘的编辑器先存掉（存不下就不删）；
// 2) 删除后连子孙一起关标签（原来只按被删行自己的 id 关，文件夹里的标签留着）；
// 3) 保存被 409 FILE_IN_RECYCLE_BIN 拒收（AI/另一台设备删的、竞态）：专门的状态，改动留在
//    编辑器里，提示条给「还原」（从最上层仍在回收站的祖先还原，再补存改动）与「关闭」。
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { errorText } from '../_lib/error-text.mjs'
import { collectSubtreeIds } from '../../src/utils/fileTreeRecycle.js'
import { flushEditorsForFiles } from '../../src/utils/deletedFileTabs.js'

globalThis.errorText = errorText

// ---------- 1. 子孙集合 ----------
test('删除文件夹：集合含文件夹本身与全部层级的子孙，不含兄弟', () => {
  const all = [
    { id: 1, parentId: null, isFolder: true }, // 案卷
    { id: 2, parentId: 1, isFolder: true }, //   合同
    { id: 3, parentId: 2 }, //     草稿.docx
    { id: 4, parentId: 1 }, //   备忘.md
    { id: 5, parentId: null }, // 兄弟.xlsx
  ]
  assert.deepEqual(collectSubtreeIds([1], all).sort(), [1, 2, 3, 4])
  assert.deepEqual(collectSubtreeIds([3], all), [3])
  assert.deepEqual(collectSubtreeIds([2, 5], all).sort(), [2, 3, 5])
})

test('子孙集合：字符串/数字 id 混用、环、空输入都不出错', () => {
  const all = [{ id: '1', parentId: null }, { id: 2, parentId: '1' }, { id: 3, parentId: 2 }, { id: 2, parentId: 3 }]
  assert.deepEqual(collectSubtreeIds([1], all).map(String).sort(), ['1', '2', '3'])
  assert.deepEqual(collectSubtreeIds(null, all), [])
  assert.deepEqual(collectSubtreeIds([7], null), [7])
})

// ---------- 2. 删除前落盘 ----------
function inst(id, extra = {}) {
  const calls = []
  return {
    calls, file: { id, name: 'f' + id + '.docx' }, ready: true, docLoadFailed: false, dirty: true, saving: false,
    async flushSave(opts) { calls.push(opts); this.dirty = false; return true },
    ...extra,
  }
}

test('只落盘将被删除的、确有未保存改动的编辑器；返回没存下的文件名', async () => {
  const target = inst(3), clean = inst(4, { dirty: false }), other = inst(9)
  const failing = inst(2, { async flushSave() { return false } })
  const failed = await flushEditorsForFiles([1, 2, 3, 4], [target, clean, other, failing])
  assert.equal(target.calls.length, 1, '被删文件夹里的脏文档要先落盘')
  assert.equal(clean.calls.length, 0, '没改动的不存')
  assert.equal(other.calls.length, 0, '与删除无关的文档不碰')
  assert.deepEqual(failed, ['f2.docx'])
})

test('加载失败的 Office 实例（空白原型）不许存：会覆盖真文件', async () => {
  const broken = inst(3, { docLoadFailed: true })
  assert.deepEqual(await flushEditorsForFiles([3], [broken]), [])
  assert.equal(broken.calls.length, 0)
})

// ---------- 3. FileTree 接线 ----------
const tree = readFileSync(new URL('../../src/components/FileTree.vue', import.meta.url), 'utf8')

test('单个移入回收站：先算子孙、先落盘，再调删除接口；广播的 ids 含子孙', () => {
  const at = tree.indexOf('async executeSoftDelete(item)')
  const fn = tree.slice(at, tree.indexOf('async flushBeforeSoftDelete', at))
  const subtree = fn.indexOf('collectSubtreeIds([item.id], this.allFiles)')
  const flush = fn.indexOf('await this.flushBeforeSoftDelete(ids)')
  const api = fn.indexOf('await deleteFile(projectId, item.id)')
  assert.ok(subtree > 0 && flush > subtree && api > flush, '顺序必须是 子孙 → 落盘 → 删除')
  assert.match(fn, /\$emit\('file-deleted', \{ ids \}\)/)
})

test('批量移入回收站：同样先落盘，广播子孙', () => {
  const at = tree.indexOf('// Soft Batch Delete')
  const fn = tree.slice(at, at + 900)
  const flush = fn.indexOf('await this.flushBeforeSoftDelete(subtree)')
  const api = fn.indexOf('await batchDeleteFiles(projectId, ids)')
  assert.ok(flush > 0 && api > flush)
  assert.match(fn, /\$emit\('file-deleted', \{ ids: subtree \}\)/)
})

test('落盘失败就不删，并说出是哪个文件', () => {
  const at = tree.indexOf('async flushBeforeSoftDelete(ids)')
  const fn = tree.slice(at, at + 500)
  assert.match(fn, /fileTree\.deleteBlockedUnsaved/)
  assert.match(fn, /return false/)
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.match(page, /:before-soft-delete="flushEditorsBeforeDelete"/)
})

// ---------- 4. 编辑器：保存被拒收 ----------
const source = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
  .replace(/^import .*$/gm, '').replace(/export default \{/, 'return {')

function makeVm(extra = {}) {
  const options = new Function(...Object.keys(barriers), 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar', 'getFileWriteUrl',
    'stampApplication', 'documentStampApplication', body)(...Object.values(barriers),
    null, null, null, id => '/upload/' + id, async (bytes) => bytes, async () => null)
  const vm = {
    ready: true, projectId: 11, file: { id: 7, parentId: 20, name: '合同.docx', fileSize: 67603 }, statusKey: 'ready',
    dirty: true, saving: false, _dirtySince: Date.now(), binRestoreBusy: false,
    $t: k => k,
    executor: { executeCommand: async () => ({ success: true, bytes: [1, 2, 3] }) },
  }
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  vm.saveStateText = () => options.computed.saveStateText.call(vm)
  Object.assign(vm, { appendLog() {}, scheduleAnchorCheck() {}, scheduleProvenanceReload() {}, uploadBytes: async () => {} }, extra)
  return vm
}
const binned = () => Object.assign(new Error('HTTP 409'), { status: 409, reason: 'FILE_IN_RECYCLE_BIN' })

test('409 FILE_IN_RECYCLE_BIN 落成「在回收站」状态，不是「被移动或改名」；改动留着', async () => {
  const vm = makeVm({ uploadBytes: async () => { throw binned() } })
  assert.equal(await vm.saveDocument(), false)
  assert.equal(vm.statusKey, 'binnedSaveFailed')
  assert.equal(vm.dirty, true)
  assert.equal(vm.saveStateText(), 'editor.status.binnedSaveFailed')
  assert.match(source, /statusKey === 'binnedSaveFailed' && !saving" class="libre-save-retry"[^>]*@tap="restoreFromBin"/)
  assert.match(source, /statusKey === 'binnedSaveFailed' && !saving" class="libre-save-retry" @tap="closeBinnedTab"/)
})

test('上传拒收时 reason 从响应体带出来（否则分不出回收站与改名）', () => {
  assert.match(source, /reason: response\?\.reason \|\| undefined/)
})

test('「还原」从最上层仍在回收站的祖先文件夹开始，还原后补存改动并刷新文件树', async () => {
  const rows = { 20: { id: 20, parentId: 21, isDeleted: true }, 21: { id: 21, parentId: 22, isDeleted: true }, 22: { id: 22, parentId: null, isDeleted: false } }
  const restored = [], events = [], toasts = []
  globalThis.getFileDetail = async (pid, id) => { assert.equal(pid, 11); return { data: rows[id] } }
  globalThis.restoreFile = async (pid, id) => { restored.push([pid, id]) }
  globalThis.uni = { $emit: (n, p) => events.push([n, p]), showToast: (o) => toasts.push(o.title) }
  let retried = 0
  const vm = makeVm({ statusKey: 'binnedSaveFailed' })
  vm.retrySave = async () => { retried++; return true }
  assert.equal(await vm.restoreFromBin(), true)
  assert.deepEqual(restored, [[11, 21]], '文件夹 21 是最上层仍在回收站的祖先')
  assert.deepEqual(events, [['awd:file-restored', { projectId: 11, fileId: 21 }]])
  assert.equal(vm.statusKey, 'ready')
  assert.equal(retried, 1, '编辑器里的改动要补存进还原后的文件')
  assert.deepEqual(toasts, ['editor.restoredFromBin'])
})

test('「还原」失败：提示原因，状态不变', async () => {
  const toasts = []
  globalThis.getFileDetail = async () => ({ data: { id: 20, parentId: null, isDeleted: false } })
  globalThis.restoreFile = async () => { throw new Error('boom') }
  globalThis.uni = { $emit() {}, showToast: (o) => toasts.push(o.title) }
  const vm = makeVm({ statusKey: 'binnedSaveFailed' })
  assert.equal(await vm.restoreFromBin(), false)
  assert.equal(vm.statusKey, 'binnedSaveFailed')
  assert.equal(toasts.length, 1)
  assert.equal(vm.binRestoreBusy, false)
})

test('「关闭」交给工作台关掉两侧窗格里的这个标签', () => {
  const events = []
  globalThis.uni = { $emit: (n, p) => events.push([n, p]) }
  const vm = makeVm()
  vm.closeBinnedTab()
  assert.deepEqual(events, [['awd:close-file-tab', { projectId: 11, fileId: 7 }]])
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.match(page, /uni\.\$on\('awd:close-file-tab', this\._onCloseFileTab\)/)
  assert.match(page, /uni\.\$off\('awd:close-file-tab', this\._onCloseFileTab\)/)
  assert.match(page, /uni\.\$on\('awd:file-restored', this\._onFileRestored\)/)
})

test('20 个语种都有新文案', async () => {
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(locales.length, 20)
  for (const l of locales) {
    const ed = (await import(new URL(l + '/editor.js', dir))).default
    const ft = (await import(new URL(l + '/fileTree.js', dir))).default
    for (const v of [ed.status.binnedSaveFailed, ed.restoreFromBin, ed.closeBinnedTab, ed.restoredFromBin, ed.restoreFromBinFailed, ft.deleteBlockedUnsaved]) {
      assert.ok(typeof v === 'string' && v.length > 0, l)
    }
    assert.ok(ed.restoreFromBinFailed.includes('{reason}') && ft.deleteBlockedUnsaved.includes('{name}'), l)
  }
})
