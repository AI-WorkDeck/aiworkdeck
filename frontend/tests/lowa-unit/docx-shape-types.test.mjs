// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxShapeTypes.js without an engine: exports in the forms the engine writes, where a watermark or WordArt has lost
// the definition (v:shapetype) it is drawn with, in the part of the file that Word reads.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import JSZip from 'jszip'
import { addShapeTypes, shapeTypesIn, withShapeTypes } from '../../src/utils/docxShapeTypes.js'

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:v="urn:schemas-microsoft-com:vml" xmlns:o="urn:schemas-microsoft-com:office:office" xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006"'
const ART = '<v:shapetype id="_x0000_t136" coordsize="21600,21600" o:spt="136" adj="10800" path="m@7,l@8,m@5,21600l@6,21600e"><v:formulas><v:f eqn="sum #0 0 10800"/></v:formulas><v:path textpathok="t" o:connecttype="rect"/><v:textpath on="t" fitshape="t"/></v:shapetype>'
const OTHER = ART.replace('adj="10800"', 'adj="5400"'), BOX = '<v:shapetype id="_x0000_t202" o:spt="202" path="m,l,21600r21600,l21600,xe"/>'
const shape = (text, type = '_x0000_t136') => `<v:shape id="S${text}" type="${type}" style="width:400pt;height:100pt"><v:textpath string="${text}"/></v:shape>`
const pict = (...inner) => `<w:p><w:r><w:pict>${inner.join('')}</w:pict></w:r></w:p>`
const fallback = inner => `<w:p><w:r><mc:AlternateContent><mc:Choice Requires="wps"><w:t>新</w:t></mc:Choice><mc:Fallback>${inner}</mc:Fallback></mc:AlternateContent></w:r></w:p>`
const text = inner => `<w:p><w:r><w:t>${inner}</w:t></w:r></w:p>`

async function file(parts, ns = NS) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  for (const [name, xml] of Object.entries(parts)) {
    const root = name === 'document' ? 'w:document' : name.startsWith('header') ? 'w:hdr' : name.startsWith('footer') ? 'w:ftr' : 'w:' + name
    zip.file(`word/${name}.xml`, `<?xml version="1.0" encoding="UTF-8"?><${root} ${ns}>${name === 'document' ? `<w:body>${xml}</w:body>` : xml}</${root}>`)
  }
  return zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' })
}
const part = async (bytes, name) => (await JSZip.loadAsync(bytes)).file(`word/${name}.xml`).async('string')
const defined = async (bytes, name) => shapeTypesIn(await part(bytes, name)).read.map(({ id }) => id)
const same = (a, b) => Buffer.compare(Buffer.from(a), Buffer.from(b)) === 0

/** An editor that writes `exports` one after the other, whatever it opened. */
function editor(...exports) {
  const sent = []
  const relay = withShapeTypes({
    dispose() {},
    async executeCommand(action, params) {
      sent.push([action, params])
      if (action === 'load_document') return params.fail ? { success: false } : { success: true, ...(params.baseline && { baselineBytes: params.baseline }) }
      if (action !== 'export_document') return { success: true }
      const bytes = exports.length > 1 ? exports.shift() : exports[0]
      return bytes.success === undefined ? { success: true, bytes, size: bytes.length } : bytes
    },
  })
  return { sent, open: (bytes, more) => relay.executeCommand('load_document', { bytes, ...more }), save: () => relay.executeCommand('export_document', {}), run: relay.executeCommand }
}
const opened = await file({ document: text('合同'), header1: pict(ART, shape('草稿')), header2: pict(ART, shape('草稿')), header3: pict(ART, shape('草稿')) })
const written = await file({ document: text('合同'), header1: pict(ART, shape('草稿')), header2: pict(shape('草稿')), header3: pict(shape('草稿')) })

test('the relay goes through it', () => {
  assert.match(readFileSync(new URL('../../src/composables/zetaOfficeRelay.js', import.meta.url), 'utf8'), /return withShapeTypes\(/)
})

test('every header gets the definition its watermark is drawn with', async () => {
  const { open, save } = editor(written)
  await open(opened)
  const saved = await save()
  assert.equal(saved.success, true)
  assert.equal(saved.size, saved.bytes.length)
  for (const name of ['header1', 'header2', 'header3']) assert.deepEqual(await defined(saved.bytes, name), ['_x0000_t136'], name)
  assert.equal(await part(saved.bytes, 'header2'), (await part(written, 'header2')).replace('<w:pict>', '<w:pict>' + ART), 'and nothing else is changed')
  assert.equal(await part(saved.bytes, 'header1'), await part(written, 'header1'))
})

test('a definition in the part only old programs read does not count', async () => {
  const body = fallback(pict(ART, shape('甲'))) + pict(shape('乙'))
  const { open, save } = editor(await file({ document: body }))
  await open(await file({ document: pict(ART, shape('乙')) }))
  const xml = await part((await save()).bytes, 'document')
  assert.deepEqual([shapeTypesIn(xml).read.length, shapeTypesIn(xml).fallback.length], [1, 1])
  assert.match(xml, /<w:pict><v:shapetype id="_x0000_t136"(?:(?!<w:pict>).)*string="乙"/)
  // Two that lack it: once, before the first.
  const two = await file({ document: pict(shape('乙')) + pict(shape('丙')) })
  assert.match(await part((await addShapeTypes(two, [{ layers: [[{ id: '_x0000_t136', xml: ART }]], without: new Set() }])).bytes, 'document'), /^(?:(?!v:shapetype).)*<w:pict><v:shapetype.*string="乙"(?:(?!v:shapetype).)*string="丙"/s)
  // One Fallback inside another: the end of the inner one does not end the outer one.
  assert.equal(shapeTypesIn(`<mc:Fallback>${fallback(pict(BOX))}${pict(ART, shape('甲'))}</mc:Fallback>`).read.length, 0)
})

test('where the definition comes from: the opened file first, then the export, its old part last', async () => {
  const wanted = pict(shape('乙')), take = async parts => part((await addShapeTypes(await file(parts))).bytes, 'document')
  const types = async parts => { const { open, save } = editor(await file({ document: wanted, header1: pict(OTHER, shape('甲')) })); await open(await file(parts)); return part((await save()).bytes, 'document') }
  assert.match(await types({ document: pict(ART) }), /adj="10800"/)
  assert.match(await types({ document: fallback(pict(ART)) }), /adj="10800"/, 'the opened file had been saved wrongly before')
  assert.match(await types({ document: text('无') }), /adj="5400"/, 'a watermark made in the editor')
  assert.match(await take({ document: wanted + fallback(pict(ART)) }), /<w:pict><v:shapetype.*string="乙"/)
})

test('the same definition written another way is still the same', async () => {
  const loose = ART.replace('id="_x0000_t136" coordsize="21600,21600"', `coordsize='21600,21600'  id="_x0000_t136"`).replace('><v:formulas>', '>\n  <v:formulas>')
  const { open, save } = editor(written)
  await open(await file({ document: pict(loose), header1: pict(ART, shape('草稿')) }))
  assert.equal((await save()).success, true)
})

test('nowhere to be found, or two that differ: a copy only', async () => {
  const lost = await file({ document: pict(shape('乙')) })
  for (const source of [{ document: text('无') }, { document: pict(ART), header1: pict(OTHER) }]) {
    const { open, save } = editor(lost)
    await open(await file(source))
    const saved = await save()
    assert.deepEqual([saved.success, saved.code, !!saved.copy, !!saved.bytes], [false, 'DOCX_INVALID_XML', true, false])
  }
})

test('a reference that had no definition in the opened file either stops no save', async () => {
  const lost = await file({ document: pict(shape('乙', '#_x0000_t202')) }), { open, save } = editor(lost)
  await open(lost)
  const saved = await save()
  assert.equal(saved.success, true)
  assert.ok(same(saved.bytes, lost))
})

test('nothing to do: the very same result', async () => {
  for (const parts of [{ document: text('合同') }, { document: pict(ART, shape('甲'), shape('乙', '#_x0000_t136')) }, { document: fallback(pict(shape('甲'))) },
    { document: text('合同') + '<w:p><w:r><w:pict><v:shape id="a" style="width:1pt"/></w:pict></w:r></w:p>' }, { document: `<!--${pict(shape('甲'))}-->` }]) {
    const result = { success: true, bytes: await file(parts), size: 1 }, { open, save } = editor(result)
    await open(opened)
    assert.equal(await save(), result)
  }
})

test('workbooks, slides and PDF pass as they are', async () => {
  const zip = new JSZip().file('xl/workbook.xml', '<workbook/>').file('xl/drawings/vmlDrawing1.vml', shape('甲')), slides = new JSZip().file('ppt/presentation.xml', shape('甲'))
  for (const bytes of [await zip.generateAsync({ type: 'uint8array' }), await slides.generateAsync({ type: 'uint8array' }), new TextEncoder().encode('%PDF-1.7 <v:shape type="a">')]) {
    const result = { success: true, bytes }, { open, save } = editor(result)
    await open(bytes)
    assert.equal(await save(), result)
  }
})

test('saving three times adds it once, and a changed author name forgets nothing', async () => {
  const { open, save } = editor(written)
  await open(opened)
  const first = (await save()).bytes, second = editor(first)
  assert.ok(same((await save()).bytes, first))
  await second.open(first)
  assert.ok(same((await second.save()).bytes, first))
  const renamed = editor(await file({ document: pict(shape('乙')) }))
  await renamed.open(opened)
  await renamed.run('load_document', { authorName: '李四' })
  assert.equal((await renamed.save()).success, true)
})

test('a file that did not open leaves the one before it, a blank one does not', async () => {
  const lost = await file({ document: pict(shape('乙')) }), { open, save, run } = editor(lost)
  await open(opened)
  await open(await file({ document: text('无') }), { fail: true })
  assert.equal((await save()).success, true)
  await run('compare_document', { baseBytes: await file({ document: text('旧') }) })
  assert.equal((await save()).success, true, 'a comparison keeps the open document')
  await run('load_document', { blank: true })
  assert.equal((await save()).success, false)
})

test('a merge takes the definitions of every file', async () => {
  const { save, run } = editor(await file({ document: pict(shape('甲')) + pict(shape('乙', '_x0000_t202')) }))
  await run('build_merge_draft', { baseBytes: await file({ document: pict(ART) }), otherBytes: await file({ document: pict(BOX) }) })
  assert.deepEqual(await defined((await save()).bytes, 'document'), ['_x0000_t136', '_x0000_t202'])
})

test('a definition with a prefix the part does not know is not put there', async () => {
  const strange = ART.replace('o:spt', 'x:spt'), lost = await file({ document: pict(shape('乙')) }), { open, save } = editor(lost)
  await open(await file({ document: pict(strange) }))
  assert.equal((await save()).success, false)
  const own = editor(lost)
  await own.open(await file({ document: pict(ART.replace('<v:shapetype', '<v:shapetype xmlns:v="urn:schemas-microsoft-com:vml" xmlns:o="urn:schemas-microsoft-com:office:office"')) }))
  assert.match(await part((await own.save()).bytes, 'document'), /<w:pict><v:shapetype id/)
})

test('a copy of a refused save and the baseline get it too; an unreadable file stops nothing', async () => {
  const { open, save } = editor({ success: false, code: 'X', copy: written })
  const loaded = await open(opened, { baseline: written })
  assert.deepEqual(await defined(loaded.baselineBytes, 'header3'), ['_x0000_t136'])
  assert.deepEqual(await defined((await save()).copy, 'header3'), ['_x0000_t136'])
  const broken = editor(written)
  await broken.open(new Uint8Array([0x50, 0x4b, 1, 2]))
  assert.deepEqual(await defined((await broken.save()).bytes, 'header2'), ['_x0000_t136'], 'from the export itself')
})

test('a file saved without them by an earlier version gets them before the engine reads it', async () => {
  const { sent, open, run } = editor(written)
  await open(written)
  for (const name of ['header1', 'header2', 'header3']) assert.deepEqual(await defined(sent[0][1].bytes, name), ['_x0000_t136'], name)
  assert.deepEqual(await defined(written, 'header2'), [], 'the bytes of the caller stay')
  await run('compare_document', { baseBytes: written, name: '旧稿' })
  assert.deepEqual(await defined(sent[1][1].baseBytes, 'header3'), ['_x0000_t136'])
  assert.equal(sent[1][1].name, '旧稿')
  const old = editor(written)
  await old.open(await file({ document: fallback(pict(ART, shape('甲'))) + pict(shape('甲')) }))
  assert.deepEqual(await defined(old.sent[0][1].bytes, 'document'), ['_x0000_t136'], 'from the part only old programs read')
})

test('any other file reaches the engine as it is', async () => {
  const nowhere = await file({ document: pict(shape('乙')) }), two = await file({ document: pict(shape('乙')), header1: pict(ART), header2: pict(OTHER) })
  for (const bytes of [opened, nowhere, two, new Uint8Array([0x50, 0x4b, 1, 2]), new TextEncoder().encode('%PDF-1.7')]) {
    const { sent, open } = editor(written)
    assert.equal((await open(bytes)).success, true)
    assert.equal(sent[0][1].bytes, bytes)
  }
})

test('commands keep their order while a file is being read', async () => {
  const { sent, open, save, run } = editor(written)
  const all = [open(written), run('insert_at_cursor', { text: '甲' }), save(), open(opened), run('undo')]
  await Promise.all(all)
  assert.deepEqual(sent.map(([action]) => action), ['load_document', 'insert_at_cursor', 'export_document', 'load_document', 'undo'])
  run('redo')
  assert.equal(sent.at(-1)[0], 'redo', 'nothing waits afterwards')
})

test('long and broken input is read in one go', () => {
  const start = Date.now()
  for (const xml of ['<v:shape ' + '"'.repeat(200000), '<v:shapetype'.repeat(50000), '<!--'.repeat(100000) + '<v:shape', '<v:shape ' + 'a="<'.repeat(50000), '<w:pict><v:shape type="a"'.repeat(50000)]) shapeTypesIn(xml)
  assert.ok(Date.now() - start < 2000, String(Date.now() - start))
})
