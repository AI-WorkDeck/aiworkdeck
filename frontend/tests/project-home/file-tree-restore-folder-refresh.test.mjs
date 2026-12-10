// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1204-2150：从回收站还原文件夹，后端连子文件一起还原，但回收站列表仍挂着子文件、
// 资源管理器里文件夹展开是空的（回收站清单里的 id 会被 computeDisplayFiles 藏起来）。
// 跑 FileTree.vue 里真实的 restoreFile 方法体。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { findTopmostDeletedAncestor, computeDisplayFiles } from '../../src/utils/fileTreeRecycle.js'

const src = readFileSync(new URL('../../src/components/FileTree.vue', import.meta.url), 'utf8')
const start = src.indexOf('    async restoreFile(item) {')
const end = src.indexOf('\n    },\n', start)
const method = src.slice(start + '    async restoreFile(item) {'.length, end)

function tree(server) {
  const restoreFileApi = async (_pid, id) => {
    const ids = new Set([id])
    for (let grew = true; grew;) { grew = false; for (const f of server.bin) if (ids.has(f.parentId) && !ids.has(f.id)) { ids.add(f.id); grew = true } }
    server.files.push(...server.bin.filter((f) => ids.has(f.id)))
    server.bin = server.bin.filter((f) => !ids.has(f.id))
  }
  const restoreFile = new Function('findTopmostDeletedAncestor', 'restoreFileApi', 'noteLinkedFilesChanged', 'uni',
    `return async function restoreFile(item) {${method}\n}`)(findTopmostDeletedAncestor, restoreFileApi, () => false, { showToast() {}, showModal() {} })
  const vm = {
    projectId: 1, viewMode: 'recycle', recycleBin: [...server.bin], files: [],
    $t: (k) => k, displayName: (f) => f.name,
    emitted: [], $emit(name, payload) { vm.emitted.push([name, payload]) },
    async loadFiles() {
      if (vm.viewMode === 'recycle') vm.recycleBin = [...server.bin]
      else vm.files = [...server.files]
    },
  }
  vm.restoreFile = restoreFile.bind(vm)
  return vm
}

test('restoring a folder refreshes the bin, and its restored file shows in Explorer', async () => {
  const folder = { id: 35, parentId: null, name: 'conv-1', isFolder: true }
  const child = { id: 36, parentId: 35, name: 'Memo Reorg Plan.md' }
  const other = { id: 15, parentId: null, name: 'old.docx' }
  const server = { bin: [folder, child, other], files: [] }
  const vm = tree(server)
  await vm.restoreFile(folder)
  assert.deepEqual(vm.recycleBin.map((f) => f.id), [15], 'the child left the bin with its folder')
  assert.deepEqual(vm.emitted, [['file-restored', { ids: [35, 36] }]], 'open bin tabs of the folder and its child get swapped')
  vm.viewMode = 'files'
  await vm.loadFiles()
  const shown = computeDisplayFiles({ viewMode: 'files', files: vm.files, recycleBin: vm.recycleBin, hiddenFileIds: [] })
  assert.deepEqual(shown.map((f) => f.id).sort(), [35, 36])
})

test('restoring a single file still just drops its row (no extra reload)', async () => {
  const file = { id: 15, parentId: null, name: 'old.docx' }
  const server = { bin: [file], files: [] }
  const vm = tree(server)
  let loads = 0
  const load = vm.loadFiles
  vm.loadFiles = async () => { loads++; return load() }
  await vm.restoreFile(file)
  assert.deepEqual(vm.recycleBin, [])
  assert.equal(loads, 0)
})
