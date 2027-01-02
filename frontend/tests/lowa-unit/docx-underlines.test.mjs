// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Underlines with an automatic color, which the engine reads as white (utils/docxUnderlines.js).
import test from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { markAutoUnderlines, withAutoUnderlines } from '../../src/utils/docxUnderlines.js'

const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
const u = color => '<w:u w:val="single"' + (color ? ` w:color="${color}"` : '') + '/>'
const run = (properties, text) => `<w:r><w:rPr>${properties}</w:rPr><w:t>${text}</w:t></w:r>`
const body = (...runs) => `<w:document ${W}><w:body><w:p>${runs.join('')}</w:p></w:body></w:document>`

async function docx(document, parts = {}) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/></Types>')
  zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>')
  zip.file('word/_rels/document.xml.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>')
  zip.file('word/document.xml', document)
  for (const [name, xml] of Object.entries(parts)) zip.file(`word/${name}.xml`, xml)
  return zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
}
const part = async (bytes, name = 'document') => (await JSZip.loadAsync(bytes)).file(`word/${name}.xml`).async('string')
const underlines = async (bytes, name) => (await part(bytes, name)).match(/<w:u\s[^>]*>/g)
async function change(bytes, edit) {
  const zip = await JSZip.loadAsync(bytes)
  for (const name of Object.keys(zip.files)) if (/^word\/\w+\.xml$/.test(name)) zip.file(name, edit(await zip.file(name).async('string')))
  return zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
}
/** Reads as engine r17 does: an automatic underline color becomes white. `held` is the document it has open. */
function engine() {
  const own = { held: null, log: [], fail: false }
  let deliver
  const answer = async ({ action, params }) => {
    own.log.push(action)
    const white = bytes => change(bytes, xml => xml.replace(/(<w:u\s[^>]*w:color=")auto"/g, '$1FFFFFF"'))
    if (action === 'load_document') {
      if (own.fail) return { success: false, message: 'broken' }
      own.held = await white(params.bytes)
      return { success: true, baselineBytes: own.held }
    }
    if (action === 'compare_document') own.base = await white(params.baseBytes)
    return action === 'export_document' ? { success: true, bytes: own.held, size: own.held.length } : { success: true }
  }
  own.relay = createRelayExecutor({
    subscribe: handler => { deliver = handler; return () => {} },
    send: msg => { answer(msg).then(result => deliver({ __lo: 'lo-relay', type: 'result', reqId: msg.reqId, result })) },
  })
  own.open = bytes => own.relay.executeCommand('load_document', { bytes, baseline: true })
  own.save = async () => (await own.relay.executeCommand('export_document', {})).bytes
  return own
}

test('an automatic underline color stays automatic in every part, in three saves, and the others stay as they were', async () => {
  const changed = '<w:rPrChange w:id="1" w:author="A" w:date="2026-01-01T00:00:00Z"><w:rPr>' + u('auto') + '</w:rPr></w:rPrChange>'
  const runs = [run(u('auto'), '甲'), run(u('FFFFFF'), '白'), run(u(), '无'), run(u('FF0000'), '红'), run('<w:color w:val="FF0000"/>' + u('auto'), '红字'), run(u('FF0000') + changed, '改')]
  const story = name => `<w:${name} ${W}><w:p>${runs.join('')}</w:p></w:${name}>`
  const parts = { styles: `<w:styles ${W}><w:style w:type="character" w:styleId="a"><w:name w:val="a"/><w:rPr>${u('auto')}</w:rPr></w:style></w:styles>`,
    numbering: `<w:numbering ${W}><w:abstractNum w:abstractNumId="0"><w:lvl w:ilvl="0"><w:rPr>${u('auto')}</w:rPr></w:lvl></w:abstractNum></w:numbering>`, header1: story('hdr'), footer1: story('ftr') }
  const original = await docx(body(...runs), parts), own = engine()
  let bytes = original
  for (let round = 1; round <= 3; round++) {
    const opened = await own.open(bytes)
    assert.ok(!(await part(own.held)).includes('"auto"') && (await underlines(own.held))[0] !== u('FFFFFF'), 'shown in white')
    bytes = await own.save()
    for (const name of ['document', ...Object.keys(parts)]) {
      assert.deepEqual(await underlines(bytes, name), await underlines(original, name), name + ', save ' + round)
      assert.deepEqual(await underlines(opened.baselineBytes, name), await underlines(original, name), name + ', baseline ' + round)
    }
  }
})

test('a color given in the editor is kept, white too', async () => {
  const own = engine()
  await own.open(await docx(body(run(u('auto'), '甲'), run(u('auto'), '乙'), run(u('auto'), '丙'))))
  let n = 0
  own.held = await change(own.held, xml => xml.replace(/<w:u\s[^>]*>/g, tag => [u('FFFFFF'), u('00B050'), tag][n++]))
  assert.deepEqual(await underlines(await own.save()), [u('FFFFFF'), u('00B050'), u('auto')])
})

test('a stand-in is near the color of its text and is no color the file has', async () => {
  const runs = [run(u('000001'), '甲'), run(u('auto'), '乙'), run('<w:color w:val="0563c1"/>' + u('auto'), '丙'), run('<w:color w:val="FFFFFF"/>' + u('auto'), '丁'), run('<w:color w:val="auto"/>' + u('auto'), '戊')]
  const own = engine(), original = await docx(body(...runs))
  await own.open(original)
  assert.deepEqual(await underlines(own.held), [u('000001'), u('000002'), u('0563C2'), u('FFFFFE'), u('000002')])
  assert.deepEqual(await underlines(await own.save()), await underlines(original))
})

test('an older version compared with the open document is read the same way, and the open document still saves right', async () => {
  const own = engine(), original = await docx(body(run(u('auto'), '甲')))
  await own.open(original)
  await own.relay.executeCommand('compare_document', { baseBytes: await docx(body(run(u('auto'), '旧'), run('<w:color w:val="FF0000"/>' + u('auto'), '红'))) })
  assert.deepEqual(await underlines(own.base), [u('000001'), u('FF0001')])
  own.held = own.base
  assert.deepEqual(await underlines(await own.save()), [u('auto'), u('auto')])
})

test('a file that fails to open leaves the stand-ins of the open one; another file ends them', async () => {
  const own = engine()
  await own.open(await docx(body(run(u('auto'), '甲'))))
  own.fail = true
  await own.open(await docx(body(run('<w:color w:val="FF0000"/>' + u('auto'), '乙'))))
  assert.deepEqual(await underlines(await own.save()), [u('auto')])
  own.fail = false
  const plain = await docx(body(run(u('000001'), '丙')))
  await own.open(plain)
  assert.equal(await own.save(), own.held, 'a file without automatic underlines keeps its very bytes')
})

test('the copy kept of a refused save has them too, and a save asked for while a file is being prepared goes after it', async () => {
  const log = [], bytes = await docx(body(run(u('auto'), '甲')))
  let held
  const relay = withAutoUnderlines({ dispose() {}, async executeCommand(action, params) {
    log.push(action)
    if (action === 'load_document') held = params.bytes
    return action === 'export_document' ? { success: false, code: 'DOCX_INVALID_XML', copy: held } : { success: true }
  } })
  const [, refused] = await Promise.all([relay.executeCommand('load_document', { bytes }), relay.executeCommand('export_document', {})])
  assert.deepEqual(log, ['load_document', 'export_document'])
  assert.deepEqual([refused.success, await underlines(refused.copy)], [false, [u('auto')]])
  assert.notDeepEqual(await underlines(held), [u('auto')])
})

test('only underlines are marked', () => {
  const xml = '<w:rPr><w:color w:val="auto"/><w:shd w:val="clear" w:color="auto" w:fill="auto"/><w:bdr w:val="single" w:color="auto"/><w:u w:val="single"/></w:rPr>'
  assert.equal(markAutoUnderlines(xml, () => '000001'), xml)
})
