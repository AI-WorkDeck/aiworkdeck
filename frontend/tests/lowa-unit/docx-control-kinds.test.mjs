// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// An ordinary content control that the engine wrote as a plain text one is ordinary again after the save (dev-board#2775).
// tests/lowa-e2e/docx-date-controls.mjs runs the engine itself.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { guardDocxExport, readDocxBaseline } from '../../src/utils/docxSaveGuard.js'

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"', TEXT = '<w:text/>'
const PAGE = '<w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText xml:space="preserve"> PAGE </w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:t>1</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r>'
const control = (id, kind = '', inner = PAGE) => `<w:sdt><w:sdtPr>${id === null ? '' : `<w:id w:val="${id}"/>`}${kind}</w:sdtPr><w:sdtContent>${inner}</w:sdtContent></w:sdt>`
function docx(parts) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  for (const [name, inner] of Object.entries({ document: '', ...parts })) zip.file(`word/${name}.xml`, `<w:x ${NS}><w:p>${inner}</w:p></w:x>`)
  return zip.generateAsync({ type: 'uint8array' })
}
async function save(before, after) {
  const bytes = await docx(after), { success, bytes: saved, size } = await guardDocxExport({ success: true, bytes, size: bytes.length }, { baseline: await readDocxBaseline(await docx(before)) })
  assert.equal(success, true); assert.equal(size, saved.length)
  return { saved, same: saved === bytes }
}
async function becomes(before, after, expected, words) {
  const zip = await JSZip.loadAsync((await save(before, after)).saved), wanted = await JSZip.loadAsync(await docx(expected))
  for (const name of Object.keys(wanted.files).filter(n => n.endsWith('.xml'))) assert.equal(await zip.file(name).async('string'), await wanted.file(name).async('string'), words)
}

test('a control without a kind stays so, in every part, under the name the engine gives the part', async () => {
  for (const was of ['', '<w:richText/>', '<w:lock w:val="contentLocked"/>']) {
    await becomes({ document: control(5, was), footer2: control(-6) + control(-6) }, { document: control(5, TEXT), footer7: control(-6, TEXT) + control(-6, TEXT) }, { document: control(5), footer7: control(-6) + control(-6) }, was)
  }
})

test('a plain text control stays one, and so does one that cannot be told from another', async () => {
  for (const [before, after] of [
    [control(5, TEXT), control(5, TEXT)], [control(5, '<w:text w:multiLine="1"/>'), control(5, TEXT)], [control(5, '<w:text></w:text>'), control(5, TEXT)],
    [control(5) + control(5, TEXT), control(5, TEXT) + control(5, TEXT)], [control(5), control(8, TEXT)], [control(null), control(null, TEXT)], ['<w:sdt><w:sdtPr /><w:sdtContent/></w:sdt>' + control(5, TEXT), '<w:sdt><w:sdtPr /><w:sdtContent/></w:sdt>' + control(5, TEXT)],
    [control(5), control(5)], [control(5), control(5) + '<w:r><w:t>&lt;w:text/></w:t></w:r>'],
  ]) assert.equal((await save({ document: before }, { document: after })).same, true, before.slice(0, 90) + ' > ' + after.slice(0, 90))
})
