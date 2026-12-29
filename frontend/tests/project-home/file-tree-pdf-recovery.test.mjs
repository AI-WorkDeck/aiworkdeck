// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { pdfConversionRecoveryOptions, builtInPdfFallbackTarget } from '../../src/utils/fileTreePdfActions.js'
const source = readFileSync(new URL('../../src/components/FileTree.vue', import.meta.url), 'utf8')

test('failed Office conversion shows persistent recovery and continues built-in PDF export through a dedicated event', async () => {
  const body = source.match(/    async handleContextConvertToPdf\(\) \{\n([\s\S]*?)\n    \},/)[1]
  let modal, toasts = [], emitted = []
  const item = { id: 7, name: '合同.docx', fileType: 'docx' }
  const uni = { showLoading() {}, hideLoading() {}, showModal: o => { modal = o }, showToast: o => toasts.push(o) }
  const run = new Function('uni', 'convertFileToPdf', 'pdfConversionRecoveryOptions', 'builtInPdfFallbackTarget', `return async function () { ${body} }`)(
    uni, async () => { throw new Error('LibreOffice unavailable') }, pdfConversionRecoveryOptions, builtInPdfFallbackTarget)
  await run.call({ contextMenu: { targetItem: item }, projectId: 1, builtInPdfExport: true, closeContextMenu() {}, $t: k => k, $emit: (...args) => emitted.push(args) })
  assert.equal(toasts.length, 0)
  assert.equal(modal.showCancel, true)
  assert.match(modal.content, /LibreOffice unavailable/)
  assert.match(modal.content, /pdfRecoveryExport/)
  modal.success({ confirm: false }); assert.deepEqual(emitted, [])
  modal.success({ confirm: true }); assert.deepEqual(emitted, [['file-export-pdf', item]])
})

test('mixed merge recovery explicitly asks for individual export, never silently starts another conversion', () => {
  const items = [{ id: 1, name: 'a.pdf' }, { id: 2, name: 'table.xlsx' }, { id: 3, name: 'b.docx' }]
  const opened = []
  const options = pdfConversionRecoveryOptions({ error: new Error('failed'), items, t: k => k, openFile: f => opened.push(f) })
  assert.match(options.content, /pdfRecoveryMerge/)
  options.success({ confirm: true }); assert.deepEqual(opened, [items[1]])
})

test('image/PDF errors do not offer an inapplicable Office editor recovery', () => {
  const opened = []
  const options = pdfConversionRecoveryOptions({ error: new Error('invalid image'), items: [{ name: 'x.png' }], t: k => k, openFile: f => opened.push(f) })
  assert.equal(options.showCancel, false)
  options.success({ confirm: true }); assert.deepEqual(opened, [])
})

// dev-board#2608：本机没有 LibreOffice 时，右键「转为 PDF」不先弹「转 PDF 失败」，直接走内置引擎。
function runConvert(error, item, builtInPdfExport = true) {
  const body = source.match(/    async handleContextConvertToPdf\(\) \{\n([\s\S]*?)\n    \},/)[1]
  const calls = { modal: null, toasts: [], emitted: [] }
  const uni = { showLoading() {}, hideLoading() {}, showModal: o => { calls.modal = o }, showToast: o => calls.toasts.push(o) }
  const run = new Function('uni', 'convertFileToPdf', 'pdfConversionRecoveryOptions', 'builtInPdfFallbackTarget', `return async function () { ${body} }`)(
    uni, async () => { throw error }, pdfConversionRecoveryOptions, builtInPdfFallbackTarget)
  return run.call({ contextMenu: { targetItem: item }, projectId: 1, builtInPdfExport, closeContextMenu() {}, $t: k => k, $emit: (...args) => calls.emitted.push(args) }).then(() => calls)
}

test('no LibreOffice: goes straight to the built-in engine with no failure modal', async () => {
  const item = { id: 7, name: '合同.docx', fileType: 'docx' }
  const err = Object.assign(new Error('LibreOffice was not found'), { reason: 'libreoffice_unavailable' })
  const calls = await runConvert(err, item)
  assert.equal(calls.modal, null)
  assert.deepEqual(calls.emitted, [['file-export-pdf', item]])
})

test('LibreOffice present but the conversion fails: the error modal is still shown, nothing starts by itself', async () => {
  const item = { id: 7, name: '合同.docx', fileType: 'docx' }
  const calls = await runConvert(new Error('LibreOffice conversion failed (exit code 7)'), item)
  assert.ok(calls.modal)
  assert.deepEqual(calls.emitted, [])
})

test('a file tree whose host cannot export (the file picker) keeps the error modal instead of emitting into nothing', async () => {
  const err = Object.assign(new Error('LibreOffice was not found'), { reason: 'libreoffice_unavailable' })
  const calls = await runConvert(err, { id: 7, name: '合同.docx', fileType: 'docx' }, false)
  assert.ok(calls.modal)
  assert.match(calls.modal.content, /LibreOffice was not found/)
  assert.deepEqual(calls.emitted, [])
})

test('only the hosts that listen for file-export-pdf declare built-in PDF export', () => {
  const read = p => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
  const workbench = read('pages/project-overview/project-overview.vue').match(/<FileTree\n[\s\S]*?\/>/)[0]
  assert.match(workbench, /\n\s+built-in-pdf-export\n/)
  assert.match(workbench, /@file-export-pdf=/)
  assert.doesNotMatch(read('components/FilePickerDialog.vue'), /built-in-pdf-export/)
})

test('builtInPdfFallbackTarget only applies to one Office file', () => {
  const err = { reason: 'libreoffice_unavailable' }
  const doc = { name: 'a.docx' }
  assert.equal(builtInPdfFallbackTarget(err, [doc]), doc)
  assert.equal(builtInPdfFallbackTarget(err, [doc, { name: 'b.docx' }]), null)
  assert.equal(builtInPdfFallbackTarget(err, [{ name: 'x.png' }]), null)
  assert.equal(builtInPdfFallbackTarget({ reason: 'other' }, [doc]), null)
  assert.equal(builtInPdfFallbackTarget(new Error('x'), [doc]), null)
})

// dev-board#2784：文件选择器里的 FileTree 没有宿主接 file-export-pdf / file-open，弹窗不能给点了没反应的按钮。
test('a host without the built-in engine gets the failure text and no dead button (single file)', async () => {
  const item = { id: 7, name: '合同.docx', fileType: 'docx' }
  const calls = await runConvert(new Error('LibreOffice conversion failed (exit code 7)'), item, false)
  assert.equal(calls.modal.showCancel, false)
  assert.equal(calls.modal.confirmText, 'common.confirm')
  assert.equal(calls.modal.content, 'LibreOffice conversion failed (exit code 7)')
  calls.modal.success({ confirm: true }); assert.deepEqual(calls.emitted, [])
})

test('a host without the built-in engine gets no dead button after a failed merge', async () => {
  const body = source.match(/    async handleContextMergeToPdf\(\) \{\n([\s\S]*?)\n    \},/)[1]
  let modal
  const emitted = []
  const uni = { showLoading() {}, hideLoading() {}, showModal: o => { modal = o } }
  const run = new Function('uni', 'mergeFilesToPdf', 'pdfConversionRecoveryOptions', 'trackMergeProgress', 't$', `return async function () { ${body} }`)(
    uni, async () => { throw new Error('failed') }, pdfConversionRecoveryOptions, () => () => {}, k => k)
  const items = [{ id: 1, name: 'a.docx' }, { id: 2, name: 'b.docx' }]
  await run.call({ contextTargetItems: () => items, projectId: 1, builtInPdfExport: false, closeContextMenu() {}, stopMergeProgress() { this._mergeRun = null }, $t: k => k, $emit: (...args) => emitted.push(args) })
  assert.equal(modal.showCancel, false)
  assert.equal(modal.content, 'failed')
  modal.success({ confirm: true }); assert.deepEqual(emitted, [])
})

// dev-board#2485：进度提示全局只有一条，同一时间只许一次合并；离开项目后旧合并不再碰它。
function mergeHarness() {
  const body = source.match(/    async handleContextMergeToPdf\(\) \{\n([\s\S]*?)\n    \},/)[1]
  const stopBody = source.match(/    stopMergeProgress\(\) \{\n([\s\S]*?)\n    \},/)[1]
  const log = [], pending = []
  const uni = { showLoading() {}, hideLoading: () => log.push('hide'), showToast: o => log.push('toast:' + o.title), showModal: o => log.push('modal:' + o.showCancel) }
  const merge = new Function('uni', 'mergeFilesToPdf', 'pdfConversionRecoveryOptions', 'trackMergeProgress', 'pdfDoneTitle', 't$', `return async function () { ${body} }`)(
    uni, () => new Promise((resolve, reject) => pending.push({ resolve, reject })), pdfConversionRecoveryOptions,
    () => { log.push('start'); return () => log.push('stop') }, (_res, t) => t('done'), k => k)
  const vm = {
    contextTargetItems: () => [{ id: 1, name: 'a.docx' }, { id: 2, name: 'b.docx' }], projectId: 1, builtInPdfExport: true,
    closeContextMenu() {}, stopMergeProgress: new Function('uni', `return function () { ${stopBody} }`)(uni),
    loadFiles: async () => log.push('load'), revealFile: id => log.push('reveal:' + id), $t: k => k, $emit() {},
  }
  return { log, pending, vm, merge: () => merge.call(vm) }
}

test('a second merge is refused while one is running, and allowed again afterwards', async () => {
  const { log, pending, merge } = mergeHarness()
  const first = merge()
  await merge()
  assert.equal(pending.length, 1)
  assert.deepEqual(log, ['start', 'toast:fileTree.mergeBusy'])
  pending[0].resolve({ data: { id: 9 } }); await first
  assert.deepEqual(log.slice(2), ['stop', 'load', 'reveal:9', 'toast:done', 'stop', 'hide'])
  const next = merge()
  assert.equal(pending.length, 2)
  pending[1].reject(new Error('x')); await next
  assert.equal(log.at(-1), 'modal:true')
})

test('leaving the project stops the progress; the late result neither hides the new one nor moves the new tree', async () => {
  const { log, pending, vm, merge } = mergeHarness()
  const old = merge()
  vm.stopMergeProgress(); vm.projectId = 2
  assert.deepEqual(log, ['start', 'stop', 'hide'])
  const next = merge()
  log.length = 0
  const $t = vm.$t
  delete vm.$t // vue-i18n removes it when the component unmounts
  pending[0].resolve({ data: { id: 9 } }); await old
  assert.deepEqual(log, ['stop', 'toast:done'])
  vm.$t = $t
  pending[1].resolve({ data: { id: 10 } }); await next
  assert.ok(log.includes('reveal:10'))
  const hooks = source.slice(source.indexOf('  beforeUnmount() {'))
  assert.match(hooks, /^  beforeUnmount\(\) \{\n    this\.stopMergeProgress\(\)/)
  assert.match(source, /if \(key !== prevKey\) \{\n          this\.stopMergeProgress\(\)/)
})
