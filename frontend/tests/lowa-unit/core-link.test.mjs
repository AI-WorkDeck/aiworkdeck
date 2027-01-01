// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The engine links the document properties with a relationship type Word does not know (dev-board#3197).
import test from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'

const PACKAGE = 'http://schemas.openxmlformats.org/package/2006/relationships'
const RIGHT = PACKAGE + '/metadata/core-properties'
const WRONG = 'http://schemas.openxmlformats.org/officedocument/2006/relationships/metadata/core-properties'
const CORE = '<cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>股权转让协议 &amp; 附件</dc:title><dc:subject>主题</dc:subject><dc:creator>甲</dc:creator></cp:coreProperties>'

async function exported(main, type) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/></Types>')
  zip.file('_rels/.rels', `<?xml version="1.0"?><Relationships xmlns="${PACKAGE}"><Relationship Id="rId1" Type="${type}" Target="docProps/core.xml"/><Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="${main}"/></Relationships>`)
  zip.file('docProps/core.xml', CORE)
  zip.file(main, '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p/></w:body></w:document>')
  return zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
}
function relayFor(answer) {
  let deliver
  return createRelayExecutor({
    subscribe: handler => { deliver = handler; return () => {} },
    send: msg => queueMicrotask(() => deliver({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result: { success: true, ...answer } })),
  })
}
async function partsOf(bytes) {
  const zip = await JSZip.loadAsync(bytes)
  return Object.fromEntries(await Promise.all(Object.keys(zip.files).filter(name => !zip.files[name].dir).map(async name => [name, await zip.file(name).async('string')])))
}

for (const main of ['word/document.xml', 'xl/workbook.xml', 'ppt/presentation.xml']) {
  test('a save links the document properties the standard way and changes nothing else: ' + main, async () => {
    const wrong = await exported(main, WRONG), result = await relayFor({ bytes: wrong, size: wrong.length }).executeCommand('export_document', { name: 'a' })
    const before = await partsOf(wrong), after = await partsOf(result.bytes)
    assert.equal(after['_rels/.rels'], before['_rels/.rels'].replace(WRONG, RIGHT))
    assert.deepEqual({ ...after, '_rels/.rels': '' }, { ...before, '_rels/.rels': '' })
    assert.equal(result.size, result.bytes.length)
  })
}

test('bytes that arrive as an ArrayBuffer are repaired too', async () => {
  const wrong = await exported('word/document.xml', WRONG)
  const result = await relayFor({ bytes: wrong.buffer.slice(wrong.byteOffset, wrong.byteOffset + wrong.length) }).executeCommand('export_document', {})
  assert.ok((await partsOf(result.bytes))['_rels/.rels'].includes(RIGHT))
})

test('the open-time baseline gets the same link, as it stands for a save', async () => {
  const opened = await exported('word/document.xml', RIGHT)
  const result = await relayFor({ baselineBytes: await exported('word/document.xml', WRONG) }).executeCommand('load_document', { bytes: opened })
  assert.ok((await partsOf(result.baselineBytes))['_rels/.rels'].includes(RIGHT))
})

test('a save that has the standard link already keeps its very bytes', async () => {
  const right = await exported('word/document.xml', RIGHT)
  assert.equal((await relayFor({ bytes: right }).executeCommand('export_document', {})).bytes, right)
})
