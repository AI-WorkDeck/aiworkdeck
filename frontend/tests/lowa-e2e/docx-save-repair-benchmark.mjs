// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Run through the heavy-job slot. Every case runs in a worker with a watchdog.
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { Worker, isMainThread, parentPort, workerData } from 'node:worker_threads'
import { repairDeletedFieldStart, repairCrossedDeletionEnd, guardDocxExport } from '../../src/utils/docxSaveGuard.js'

if (isMainThread) {
  for (const mib of [5, 15, 30]) for (const kind of ['field', 'crossed', 'near-miss', 'unterminated', 'unfinished-link']) {
    const row = await new Promise((resolve, reject) => {
      const worker = new Worker(new URL(import.meta.url), { workerData: { mib, kind } })
      const timer = setTimeout(() => { worker.terminate(); reject(Error('Repair exceeded watchdog')) }, 10000)
      worker.once('message', result => { clearTimeout(timer); resolve(result) })
      worker.once('error', error => { clearTimeout(timer); reject(error) })
    })
    console.log(JSON.stringify(row))
  }
} else {
  const { mib, kind } = workerData
  const head = '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>', tail = '</w:body></w:document>'
  const field = '<w:p><w:hyperlink w:anchor="A"><w:del w:id="1" w:author="A"><w:r><w:fldChar w:fldCharType="begin"/></w:r><w:del w:id="2" w:author="A"><w:r><w:delText>after</w:delText></w:r><w:r><w:delInstrText> PAGE </w:delInstrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:delText>1</w:delText></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:del></w:hyperlink></w:p>'
  const crossed = '<w:p><w:hyperlink w:anchor="A"><w:del w:id="1" w:author="A"><w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:delInstrText> PAGE </w:delInstrText></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:hyperlink></w:del></w:p>'
  const unit = kind === 'field' ? field : kind === 'crossed' ? crossed : kind === 'near-miss' ? field.replace(' PAGE ', ' REF A ') : kind === 'unfinished-link' ? '<w:hyperlink attribute="' : '<!--<w:r attribute="'
  const count = Math.floor((mib * 1024 * 1024 - head.length - tail.length) / unit.length)
  const xml = head + unit.repeat(count) + tail, timings = {}
  for (const [name, repair] of [['field', repairDeletedFieldStart], ['crossed', repairCrossedDeletionEnd]]) {
    const start = performance.now(), result = repair(xml)
    timings[name] = { ms: +(performance.now() - start).toFixed(2), repaired: result !== null }
    if (name === kind) {
      // A budget refusal is valid; a returned repair must cover every fault.
      if (result) assert.equal((result.match(/<\/w:del>/g) || []).length, count * (kind === 'field' ? 2 : 1))
    } else assert.equal(result, null)
  }
  if (kind === 'field' || kind === 'crossed') {
    const zip = new JSZip().file('word/document.xml', xml).file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>')
    const input = { success: true, bytes: await zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' }) }
    const started = performance.now(), checked = await guardDocxExport(input)
    timings.guard = { ms: +(performance.now() - started).toFixed(2), success: checked.success, code: checked.code }
    if (!checked.success) { assert.equal(checked.code, 'DOCX_INVALID_XML'); assert.equal(checked.bytes, undefined) }
    else assert.notEqual(checked.bytes, input.bytes)
  }
  parentPort.postMessage({ mib, kind, bytes: xml.length, repeatedUnits: count, timings })
}
