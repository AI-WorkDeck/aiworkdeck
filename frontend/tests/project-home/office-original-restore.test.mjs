// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { protectProjectVersionEditors } from '../../src/utils/projectVersionEditors.js'
import { beginDocumentSave, checkpointSaveBarrier, endCheckpointSaveBarrier } from '../../src/utils/checkpointSaveBarrier.js'

const source = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
  .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
  .replace('export const fileOpenTabsMethods = {', 'return {')
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r }); return { promise, resolve } }
let nextProject = 289100
function setup({ flush = async () => true, restore = async () => ({ code: 0 }), state } = {}) {
  const projectId = ++nextProject, fileId = 7, calls = [], toasts = []
  const editor = { file: { id: fileId }, projectId, ready: true,
    flushSave: async options => { assert.equal(options.final, true); calls.push('draft'); return flush(editor) },
    prepareCheckpointRestore: async () => { calls.push('pause'); return true },
    reloadFromBackend: async () => { calls.push('reload'); return true },
    failCheckpointRestore: () => calls.push('invalidate') }
  const methods = new Function('protectProjectVersionEditors', 'getRetainedOfficeOriginal', 'restoreRetainedOfficeOriginal',
    'getCurrentUser', 'getSessionId', 'getApiBaseUrl', 'setGlobalOverlay', 'uni', source)(
    protectProjectVersionEditors, state || (async () => { calls.push('read'); return { data: { currentSha256: 'current', original: { sha256: 'original' } } } }),
    async (...args) => { calls.push('restore'); assert.notEqual(checkpointSaveBarrier(projectId, fileId), null); return restore(...args) },
    () => ({ id: 3 }), () => 'session', () => 'https://synthetic.example', () => {}, { showToast: value => toasts.push(value), showLoading() {}, hideLoading() {}, $emit() {} })
  const vm = { _libreRefs: { one: editor }, $t: key => key }
  return { projectId, fileId, editor, vm, calls, toasts, restore: () => methods.restoreOfficeOriginal.call(vm, { projectId, fileId }) }
}

test('one click protects open editors, restores the original and reloads before reopening saves', async () => {
  const fixture = setup()
  assert.equal(await fixture.restore(), true)
  assert.deepEqual(fixture.calls, ['draft', 'pause', 'read', 'restore', 'reload'])
  assert.equal(checkpointSaveBarrier(fixture.projectId, fixture.fileId), null)
})

test('a waiting loss decision may restore only after all current input is in a durable draft', async () => {
  const fixture = setup({ flush: async editor => { editor.officeLossWaiting = true; editor._officeDraftCurrent = false; return false } })
  assert.equal(await fixture.restore(), false)
  assert.deepEqual(fixture.calls, ['draft'])
  fixture.editor._officeDraftCurrent = true
  fixture.editor.flushSave = async () => false
  assert.equal(await fixture.restore(), true)
})

test('an in-flight save is drained before the restore can replace bytes', async () => {
  const fixture = setup()
  const inFlight = beginDocumentSave(fixture.projectId, fixture.fileId)
  const restoring = fixture.restore()
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(fixture.calls.includes('restore'), false)
  inFlight.finish(true)
  assert.equal(await restoring, true)
})

test('an uncertain restore keeps the old editor blocked instead of resuming autosave', async () => {
  const fixture = setup({ restore: async () => { throw new Error('connection lost') } })
  assert.equal(await fixture.restore(), false)
  const barrier = checkpointSaveBarrier(fixture.projectId, fixture.fileId)
  assert.notEqual(barrier, null)
  assert.equal(beginDocumentSave(fixture.projectId, fixture.fileId), null)
  assert.equal(fixture.calls.includes('invalidate'), true)
  endCheckpointSaveBarrier(fixture.projectId, fixture.fileId, barrier.restoreId)
})
