// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// RC1 Explorer 巡检：从回收站点开的文件，还原后那个标签一直空白（标签里还是回收站那份记录）。
// 还原成功 → FileTree 发 file-restored（文件夹带上回收站里的子孙）→ 工作台关掉这些标签，
// 当时正在看的那个按还原后的新记录重开。跑真实的方法体。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { errorText } from '../_lib/error-text.mjs'

const tree = readFileSync(new URL('../../src/components/FileTree.vue', import.meta.url), 'utf8')
function treeMethod(name, deps) {
  const head = tree.match(new RegExp(`\\n    (async )?${name}\\(([^)]*)\\) \\{\\n`))
  assert.ok(head, name)
  const start = head.index + head[0].length
  const body = tree.slice(start, tree.indexOf('\n    },\n', start))
  return new Function(...Object.keys(deps), `return ${head[1] || ''}function (${head[2]}) {${body}\n}`)(...Object.values(deps))
}

function binTree(bin) {
  const emitted = []
  const deps = {
    restoreFileApi: async () => ({}),
    findTopmostDeletedAncestor: () => null, noteLinkedFilesChanged: () => {}, errorText,
    uni: { showToast() {}, showModal() {} },
  }
  const v = {
    projectId: '42', viewMode: 'recycle', recycleBin: bin.slice(),
    $t: (k) => k, $emit: (name, payload) => emitted.push([name, payload]),
    loadFiles: async () => {}, displayName: (f) => f.name,
  }
  v.restoreFile = treeMethod('restoreFile', deps).bind(v)
  return { v, emitted }
}

test('restoring a file from the bin announces its id', async () => {
  const { v, emitted } = binTree([{ id: 7, parentId: 3, name: 'a.docx' }])
  await v.restoreFile(v.recycleBin[0])
  assert.deepEqual(emitted, [['file-restored', { ids: [7] }]])
})

test('restoring a folder announces the binned descendants that come back with it', async () => {
  const bin = [
    { id: 1, parentId: null, isFolder: true, name: 'F' },
    { id: 2, parentId: 1, isFolder: true, name: 'G' },
    { id: 3, parentId: 2, name: 'deep.pdf' },
    { id: 4, parentId: 1, name: 'b.txt' },
    { id: 9, parentId: null, name: 'other.png' },
  ]
  const { v, emitted } = binTree(bin)
  await v.restoreFile(bin[0])
  assert.deepEqual(emitted.map(([n]) => n), ['file-restored'])
  assert.deepEqual(emitted[0][1].ids.map(String).sort(), ['1', '2', '3', '4'])
})

test('a failed restore announces nothing', async () => {
  const { v, emitted } = binTree([{ id: 7, name: 'a.docx' }])
  const failing = treeMethod('restoreFile', {
    restoreFileApi: async () => { throw new Error('boom') },
    findTopmostDeletedAncestor: () => null, noteLinkedFilesChanged: () => {}, uni: { showToast() {}, showModal() {} }, errorText,
  }).bind(v)
  const quiet = console.error; console.error = () => {}
  try { await failing(v.recycleBin[0]) } finally { console.error = quiet }
  assert.deepEqual(emitted, [])
})

const tabsSrc = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
const body = tabsSrc.replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
  .replace('export const fileOpenTabsMethods = {', 'return {')

function workspace(detail) {
  const fetched = []
  const getFileDetail = async (projectId, id) => { fetched.push([projectId, id]); return detail(id) }
  const methods = new Function('activityTracker', 'uni', 'getFileDetail', body)({ trackActivePage() {} }, { showModal() {}, showToast() {} }, getFileDetail)
  const vm = {
    projectId: '42', project: { id: 42 }, leftPaneKey: 'files', sidebarCollapsed: false,
    leftFiles: [], rightFiles: [], splitMode: false, focusedPane: 'left',
    lastActiveIdsByMode: { left: {}, right: {} }, $refs: {},
    isFileTypeSupported: () => true, isBrowserTab: () => false,
    useLibreEditor: () => false, isPlainTextFile: () => false,
    focusPane(pane) { this.focusedPane = pane }, saveActiveIdsByMode() {},
    triggerWorkbenchResize() {}, $nextTick(fn) { fn && fn() }, $t: (k) => k,
  }
  for (const [name, method] of Object.entries(methods)) vm[name] = method.bind(vm)
  vm.isFileTypeSupported = () => true
  return { vm, fetched }
}

test('the open bin tab of a restored file is replaced by the restored record', async () => {
  const { vm, fetched } = workspace((id) => ({ id, name: 'a.docx', path: '/live/a.docx' }))
  const binTab = { id: 7, name: 'a.docx', path: '/trash/a.docx' }
  vm.leftFiles.push({ id: 5, name: 'keep.docx' }, binTab)
  vm.activeFileIdLeft = 7
  await vm.handleFileRestored({ ids: [7] })
  assert.deepEqual(fetched, [[42, 7]])
  const reopened = vm.leftFiles.find((t) => String(t.id) === '7')
  assert.ok(reopened, 'restored file is open again')
  assert.notEqual(reopened, binTab)
  assert.equal(reopened.path, '/live/a.docx')
  assert.equal(String(vm.activeFileIdLeft), '7')
  assert.ok(vm.leftFiles.some((t) => t.id === 5), 'other tabs untouched')
})

test('a background bin tab of a restored file is closed, not reopened', async () => {
  const { vm, fetched } = workspace((id) => ({ id, name: 'x' }))
  vm.leftFiles.push({ id: 5, name: 'keep.docx' }, { id: 8, name: 'bg.pdf' })
  vm.activeFileIdLeft = 5
  await vm.handleFileRestored({ ids: ['8'] })
  assert.deepEqual(vm.leftFiles.map((t) => t.id), [5])
  assert.deepEqual(fetched, [])
})

test('a tab whose close is blocked stays as it was', async () => {
  const { vm, fetched } = workspace((id) => ({ id, name: 'x' }))
  const tab = { id: 7, name: 'a.docx' }
  vm.leftFiles.push(tab)
  vm.activeFileIdLeft = 7
  vm.closeFile = async () => {}
  await vm.handleFileRestored({ ids: [7] })
  assert.deepEqual(vm.leftFiles, [tab])
  assert.deepEqual(fetched, [])
})
