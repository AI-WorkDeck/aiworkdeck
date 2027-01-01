// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// A saved file keeps its parts compressed after the host has rewritten them (utils/docxAppProps.js, dev-board#2775).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { packParts, rewriteEntry, showRevisionsInWord, stampApplication, withPackedParts } from '../../src/utils/docxAppProps.js'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'

const DOCUMENT = 'word/document.xml', W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
const body = word => `<w:document ${W}><w:body>${`<w:p><w:r><w:t>${word}条款</w:t></w:r></w:p>`.repeat(4000)}</w:body></w:document>`
const PNG = Uint8Array.from({ length: 5000 }, (_, i) => (i * 7919) >> 3 & 255)
const RELS = type => `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/><Relationship Id="rId2" Type="${type}" Target="docProps/core.xml"/></Relationships>`
const WRONG = 'http://schemas.openxmlformats.org/officedocument/2006/relationships/metadata/core-properties'

/** A package like the engine's: everything compressed but the picture, [Content_Types].xml last. `stored`: parts left uncompressed. */
async function file(stored = ['word/media/image1.png'], change = {}) {
  const zip = new JSZip(), parts = {
    '_rels/.rels': RELS(WRONG), [DOCUMENT]: body('甲'), 'word/settings.xml': `<w:settings ${W}><w:revisionView w:insDel="0"/>${'<w:rsid w:val="00AA11BB"/>'.repeat(50)}</w:settings>`,
    'word/media/image1.png': PNG, 'docProps/app.xml': `<Properties><Application>Engine</Application>${'<Pages>1</Pages>'.repeat(20)}</Properties>`,
    '[Content_Types].xml': '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/></Types>', ...change }
  for (const [name, data] of Object.entries(parts)) zip.file(name, data, { compression: stored.includes(name) ? 'STORE' : 'DEFLATE', createFolders: false })
  return zip.generateAsync({ type: 'uint8array' })
}
/** [name, method] of every part, in the order of the file. */
function methods(bytes) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.length), out = []
  let at = view.getUint32(bytes.length - 6, true)
  for (let i = view.getUint16(bytes.length - 12, true); i--; at += 46 + view.getUint16(at + 28, true) + view.getUint16(at + 30, true) + view.getUint16(at + 32, true)) {
    out.push([new TextDecoder().decode(bytes.subarray(at + 46, at + 46 + view.getUint16(at + 28, true))), view.getUint16(at + 10, true)])
  }
  return out
}
async function contents(bytes) {
  const zip = await JSZip.loadAsync(bytes, { checkCRC32: true }), out = {}
  for (const name of Object.keys(zip.files)) out[name] = Buffer.from(await zip.file(name).async('uint8array')).toString('base64')
  return out
}
const without = async (name, run) => {
  const own = Object.getOwnPropertyDescriptor(globalThis, name)
  Object.defineProperty(globalThis, name, { value: class { constructor() { throw Error('none') } }, configurable: true, writable: true })
  try { return await run() } finally { Object.defineProperty(globalThis, name, own) }
}

test('a part rewritten several times is compressed again, and nothing else changes', async () => {
  const input = await file()
  let bytes = await rewriteEntry(input, DOCUMENT, xml => xml.replace('甲', '乙'))
  bytes = await rewriteEntry(bytes, 'word/settings.xml', xml => xml.replace('00AA11BB', '00CC'))
  bytes = await rewriteEntry(bytes, DOCUMENT, xml => xml.replace('乙', '丙'))
  assert.ok(bytes.length > 10 * input.length, 'uncompressed until the end')
  const packed = await packParts(bytes)
  assert.ok(packed.length < input.length * 1.1, `${packed.length} of ${input.length}`)
  assert.deepEqual(methods(packed), methods(input))
  assert.deepEqual(await contents(packed), await contents(bytes))
  assert.equal(await packParts(packed), packed)
})

test('a part that was not compressed stays so', async () => {
  const input = await file(['word/media/image1.png', DOCUMENT])
  const bytes = await rewriteEntry(input, DOCUMENT, xml => xml.replace('甲', '乙'))
  assert.equal(await packParts(bytes), bytes)
  assert.deepEqual(methods(bytes), methods(input))
})

test('without a compressor, or with a broken one, the file is saved as large as it is', async () => {
  const bytes = await rewriteEntry(await file(), DOCUMENT, xml => xml.replace('甲', '乙'))
  assert.equal(await without('CompressionStream', () => packParts(bytes)), bytes)
  const own = globalThis.CompressionStream
  globalThis.CompressionStream = class { constructor() { return new TransformStream({ transform(chunk, c) { c.enqueue(chunk.slice(0, 9)) } }) } }
  try { assert.equal(await packParts(bytes), bytes) } finally { globalThis.CompressionStream = own }
})

test('the product name and the shown revisions leave their parts compressed', async () => {
  const input = await file()
  for (const bytes of [await stampApplication(input, 'App 1.0'), await showRevisionsInWord(input)]) {
    assert.notEqual(bytes, input)
    assert.deepEqual(methods(bytes), methods(input))
  }
})

/** The relay, with an engine that exports `result`. */
function relay(result) {
  let receive
  return createRelayExecutor({ subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId }) => queueMicrotask(() => receive({ __lo, type: 'result', reqId, result })) })
}

test('a save through the relay comes out compressed, with its size', async () => {
  const input = await file(), saved = await relay({ success: true, bytes: input, size: input.length }).executeCommand('export_document')
  assert.notEqual(saved.bytes, input, 'the wrong link was put right')
  assert.deepEqual(methods(saved.bytes), methods(input))
  assert.equal(saved.size, saved.bytes.length)
})

test('the copy that comes with a refused save is compressed too; a closed editor gives its own answer', async () => {
  const input = await file(), copy = await rewriteEntry(input, DOCUMENT, xml => xml.replace('甲', '乙'))
  let answer = { success: false, code: 'DOCX_INVALID_XML', copy }
  const executor = withPackedParts({ executeCommand: async () => answer, dispose() { answer = { success: false, code: 'EDITOR_DISPOSED' } } })
  assert.deepEqual(methods((await executor.executeCommand('export_document')).copy), methods(input))
  const sent = executor.executeCommand('export_document')
  await Promise.resolve()
  executor.dispose()
  assert.equal((await sent).code, 'EDITOR_DISPOSED')
})
