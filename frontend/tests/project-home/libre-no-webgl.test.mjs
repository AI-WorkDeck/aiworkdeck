// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2491：客体页没有 WebGL 时报 boot-failed{code:'EDITOR_NO_WEBGL'}。宿主落终态：只读预览 +
// 一行说明（editor.status.noWebGLFailed），保存闸落下——自动保存、手动保存、Cmd+S 都不能写回文件。
// 同 libre-load-budget-retry：把 .vue 的 <script> 抠出来求值，真跑组件方法。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { EDITOR_NO_WEBGL } from '../../src/composables/zetaOfficeWebGL.js'
import * as loadFailure from '../../src/utils/editorLoadFailure.js'
import * as barriers from '../../src/utils/checkpointSaveBarrier.js'

const SRC = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
const script = SRC.slice(SRC.indexOf('<script>') + 8, SRC.indexOf('</script>'))
const names = [...script.matchAll(/^import\s+([\s\S]*?)\s+from\s+'[^']+'\s*;?\s*$/gm)].flatMap(([, clause]) => {
  const named = clause.match(/\{([\s\S]*?)\}/)?.[1].split(',').map((s) => s.trim().split(/\s+as\s+/).at(-1)).filter(Boolean) || []
  const name = clause.replace(/\{[\s\S]*?\}/, '').replace(/,/g, '').trim()
  return name ? [...named, name] : named
})
const REAL = { EDITOR_NO_WEBGL, ...loadFailure, ...barriers }
const OPTIONS = new Function(...names, script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return'))(
  ...names.map((n) => (n in REAL ? REAL[n] : () => {})))
const M = OPTIONS.methods, C = OPTIONS.computed
const tick = () => new Promise((r) => setTimeout(r, 0))

globalThis.uni = globalThis.uni || { $emit() {}, $on() {}, $off() {}, showToast() {} }

function makeVm({ fileType = 'docx', preview = true } = {}) {
  const vm = {
    statusKey: 'booting', ready: false, docLoadFailed: false, noWebGL: false, noWebGLPreviewDone: false,
    previewReady: false, chromeInitialized: false, stuck: false, bootFailReason: '', dirty: false, saving: false,
    _endpointUp: false,
    file: { id: 9, name: 'contract.' + fileType, fileType, fileSize: 2048 },
    projectId: 1, canWrite: true,
    emitted: [], commands: [], previewCalls: [],
    $emit(ev) { this.emitted.push(ev) }, $t: (k) => k, appendLog() {},
    executor: { executeCommand: async (action) => { vm.commands.push(action); return { success: true, bytes: [1] } } },
    _bytesPromise: Promise.resolve(new ArrayBuffer(16)),
    async tryDocxPreview(buf, force) { this.previewCalls.push(force); if (preview) this.previewReady = true },
  }
  for (const k of Object.keys(M)) if (!(k in vm)) vm[k] = M[k].bind(vm)
  for (const k of Object.keys(C)) Object.defineProperty(vm, k, { get: C[k].bind(vm) })
  let handler = null
  vm.subscribeHostEvents({ subscribe: (h) => { handler = h; return () => {} }, send() {} })
  vm.deliver = (msg) => handler(Object.assign({ __lo: 'lo-relay' }, msg))
  return vm
}

test('boot-failed with EDITOR_NO_WEBGL is a terminal no-WebGL state, not a retryable boot failure', async () => {
  const vm = makeVm()
  vm.deliver({ type: 'boot-failed', message: 'WebGL is unavailable', code: EDITOR_NO_WEBGL })
  await tick(); await tick()
  assert.equal(vm.noWebGL, true)
  assert.equal(vm.statusKey, 'noWebGLFailed')
  assert.equal(vm.docLoadFailed, true, 'the save gate is down')
  assert.equal(vm.bootFailReason, '', 'no raw reason is shown')
  assert.equal(vm.stuck, false, 'no retry button')
  assert.ok(vm.emitted.includes('engine-failed'))
  assert.equal(vm.loadingOverlayVisible, true, 'the blank engine area stays covered')
  assert.deepEqual(vm.previewCalls, [true], 'the read-only preview is shown')
  assert.equal(vm.previewReady, true)
  assert.equal(vm.noWebGLCardVisible, false, 'the preview carries the line, no card')
})

test('without a preview (e.g. PPT with no cached slides) the card shows the file name and the line', async () => {
  const vm = makeVm({ fileType: 'pptx', preview: false })
  vm.deliver({ type: 'boot-failed', code: EDITOR_NO_WEBGL })
  assert.equal(vm.noWebGLCardVisible, false, 'no card flash before the preview attempt settles')
  await tick(); await tick()
  assert.equal(vm.previewReady, false)
  assert.equal(vm.noWebGLCardVisible, true)
})

test('nothing can write the file back in the no-WebGL state', async () => {
  const vm = makeVm()
  vm.deliver({ type: 'boot-failed', code: EDITOR_NO_WEBGL })
  await tick()
  vm.ready = true // even if something claimed ready later
  vm.onDocModified()
  assert.equal(vm.dirty, false, 'no autosave is scheduled')
  assert.equal(await vm.saveDocument(), false, 'manual save refused')
  vm.deliver({ type: 'save-request' }) // Cmd/Ctrl+S
  await tick(); await tick()
  assert.deepEqual(vm.commands.filter((a) => a === 'export_document'), [], 'the engine is never asked for bytes to upload')
})

test('an ordinary boot failure still goes to the retryable boot-failed state', async () => {
  const vm = makeVm()
  vm.deliver({ type: 'boot-failed', message: 'soffice.js 404' })
  assert.equal(vm.noWebGL, false)
  assert.equal(vm.statusKey, 'bootFailed')
  assert.equal(vm.bootFailReason, 'soffice.js 404')
  assert.equal(vm.docLoadFailed, false)
})

test('a spare that failed for lack of WebGL shows the preview for the document it is given', async () => {
  const vm = makeVm()
  vm.file = null
  vm.deliver({ type: 'boot-failed', code: EDITOR_NO_WEBGL })
  await tick()
  assert.deepEqual(vm.previewCalls, [])
  const file = { id: 11, name: 'adopted.docx', fileType: 'docx', fileSize: 10 }
  vm.prefetchBytes = () => { vm._bytesPromise = Promise.resolve(new ArrayBuffer(8)) }
  vm.file = file
  OPTIONS.watch.file.call(vm, file, null)
  await tick(); await tick()
  assert.deepEqual(vm.previewCalls, [true])
  assert.equal(vm.ready, false)
  assert.equal(vm.docLoadFailed, true)
})
