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
  const run = new Function('uni', 'mergeFilesToPdf', 'pdfConversionRecoveryOptions', 'trackMergeProgress', `return async function () { ${body} }`)(
    uni, async () => { throw new Error('failed') }, pdfConversionRecoveryOptions, () => () => {})
  const items = [{ id: 1, name: 'a.docx' }, { id: 2, name: 'b.docx' }]
  await run.call({ contextTargetItems: () => items, projectId: 1, builtInPdfExport: false, closeContextMenu() {}, $t: k => k, $emit: (...args) => emitted.push(args) })
  assert.equal(modal.showCancel, false)
  assert.equal(modal.content, 'failed')
  modal.success({ confirm: true }); assert.deepEqual(emitted, [])
})
