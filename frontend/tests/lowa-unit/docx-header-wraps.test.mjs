// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { readDocxBaseline, guardDocxExport } from '../../src/utils/docxSaveGuard.js'

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"'
const outline = x => `<wp:wrapPolygon edited="0"><wp:start x="${x}" y="0"/><wp:lineTo x="${x}" y="21544"/><wp:lineTo x="21255" y="0"/></wp:wrapPolygon>`
const through = `<wp:wrapThrough wrapText="bothSides">${outline(-2)}</wp:wrapThrough>`
const tight = `<wp:wrapTight wrapText="left">${outline(5)}</wp:wrapTight>`
const mark = (title, kind, side, inCell = 0) => 'awdr:' + Buffer.from(JSON.stringify([title, kind, side, inCell])).toString('base64')
const picture = (name, wrap, { title = '', cy = 10772140, inCell = 0 } = {}) => `<w:p><w:r><w:drawing><wp:anchor distT="0" layoutInCell="${inCell}"><wp:extent cx="1064895" cy="${cy}"/>${wrap}<wp:docPr id="3" name="${name}" descr="" title="${title}"></wp:docPr></wp:anchor></w:drawing></w:r></w:p>`
async function docx(parts) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  zip.file('word/document.xml', `<w:document ${NS}><w:body><w:p/></w:body></w:document>`)
  for (const [name, xml] of Object.entries(parts)) zip.file(`word/${name}.xml`, `<w:hdr ${NS}>${xml}</w:hdr>`)
  return zip.generateAsync({ type: 'uint8array' })
}
async function saved(opened, exported) {
  const bytes = await docx(exported)
  const result = await guardDocxExport({ success: true, bytes }, { baseline: opened && await readDocxBaseline(await docx(opened)) })
  return result.success ? { same: result.bytes === bytes, xml: async name => (await (await JSZip.loadAsync(result.bytes)).file(`word/${name}.xml`).async('string')).replace(/^<w:hdr[^>]*>|<\/w:hdr>$/g, '') } : result
}
const none = '<wp:wrapNone/>'

test('the wrapping of a header picture and its title come back as they were in the file', async () => {
  const result = await saved({ header2: picture('图 1', through), footer1: picture('图 2', tight, { title: 'a &amp; b' }) },
    { header1: picture('图 1', none, { title: mark('', 'Through', 'bothSides'), inCell: 1 }), footer3: picture('图 2', none, { title: mark('a & b', 'Tight', 'left', 1), inCell: 1 }) })
  assert.equal(await result.xml('header1'), picture('图 1', through))
  assert.equal(await result.xml('footer3'), picture('图 2', tight, { title: 'a &amp; b', inCell: 1 }))
})

test('a shape: its copy for old readers says the wrapping too, and no empty title is added', async () => {
  const shape = (wrap, title, old) => `<w:p><w:r><mc:AlternateContent xmlns:mc="m"><mc:Choice Requires="wps"><w:drawing><wp:anchor distT="0" layoutInCell="0"><wp:extent cx="1" cy="2"/>${wrap}<wp:docPr id="3" name="S"${title}></wp:docPr></wp:anchor></w:drawing></mc:Choice><mc:Fallback><w:pict><v:rect xmlns:v="v" xmlns:w10="w"><w10:wrap ${old}/></v:rect></w:pict></mc:Fallback></mc:AlternateContent></w:r></w:p>`
  for (const [side, old] of [['bothSides', 'type="square"'], ['left', 'type="square" side="left"']]) for (const [title, own] of [['', ''], ['甲', ' title="甲"']]) {
    const wrap = `<wp:wrapSquare wrapText="${side}"/>`, result = await saved({ header1: shape(wrap, own, old) }, { header1: shape(none, ` title="${mark(title, 'Square', side)}"`, 'type="none"') })
    assert.equal(await result.xml('header1'), shape(wrap, own, old))
  }
})

test('two pictures of one name: the size tells which', async () => {
  const other = through.replace('21544', '21000')
  const result = await saved({ header1: picture('P', through) + picture('P', other, { cy: 9000000 }) },
    { header1: picture('P', none, { cy: 9000000, title: mark('', 'Through', 'bothSides') }) })
  assert.equal(await result.xml('header1'), picture('P', other, { cy: 9000000 }))
})

test('a wrapping chosen in the editor is written, not the one of the file', async () => {
  const result = await saved({ header1: picture('P', through) }, { header1: picture('P', none, { title: mark('', 'Square', 'right') }) })
  assert.equal(await result.xml('header1'), picture('P', '<wp:wrapSquare wrapText="right"/>'))
})

test('a picture without a mark, wrapped or not, and the whole file stay byte for byte', async () => {
  const result = await saved({ header1: picture('P', through) }, { header1: picture('P', none) + picture('Q', through) })
  assert.equal(result.same, true)
})

test('no save when a mark cannot be read or there is no place for the wrapping', async () => {
  for (const broken of [picture('P', none, { title: 'awdr:%%' }), picture('P', '<wp:wrapTopAndBottom/>', { title: mark('', 'Square', 'bothSides') })]) {
    assert.equal((await saved({ header1: picture('P', through) }, { header1: broken })).success, false)
  }
})

const inHeader = xml => `<w:hdr ${NS}>${xml}</w:hdr>`
const readCopy = async (copy, name) => (await JSZip.loadAsync(copy)).file(`word/${name}.xml`).async('string')

test('the copy that comes with such a refusal: every picture by itself, in one header or in two', async () => {
  const good = picture('P', none, { title: mark('a & b', 'Through', 'bothSides') }), back = picture('P', through, { title: 'a &amp; b' })
  for (const [broken, left] of [
    [picture('Q', none, { title: 'awdr:%%' }), picture('Q', none, { title: 'awdr:%%' })],
    [picture('Q', '<wp:wrapTopAndBottom/>', { title: mark('公司徽标', 'Square', 'bothSides') }), picture('Q', '<wp:wrapTopAndBottom/>', { title: '公司徽标' })],
    [picture('Q', '<wp:wrapTopAndBottom/>', { title: mark('', 'Square', 'bothSides') }), picture('Q', '<wp:wrapTopAndBottom/>').replace(' title=""', '')]
  ]) {
    const { copy } = await saved({ header1: picture('P', through) }, { header1: good + broken, header2: broken, header3: good })
    assert.equal(await readCopy(copy, 'header1'), inHeader(back + left))
    assert.equal(await readCopy(copy, 'header2'), inHeader(left))
    assert.equal(await readCopy(copy, 'header3'), inHeader(back))
  }
})

test('a title or a name of the user that starts like our mark stays, and does not stop the save', async () => {
  const inLine = title => `<w:p><w:r><w:drawing><wp:inline><wp:extent cx="1" cy="2"/><wp:docPr id="2" name="awdr:logo" title="${title}"/></wp:inline></w:drawing></w:r></w:p>`
  const own = inLine('awdr:客户自定义标题') + picture('Q', none, { title: 'awdr:甲' }) + picture('R', none, { title: mark('', 'Square', 'left') })
  const opened = { header1: own + picture('P', through, { title: 'awdr:合同专用章' }) }
  const exported = own + picture('P', none, { title: mark('awdr:合同专用章', 'Through', 'bothSides') })
  assert.equal(await (await saved(opened, { header1: exported })).xml('header1'), opened.header1)
  const { copy } = await saved(opened, { header1: exported, header2: picture('S', none, { title: 'awdr:%%' }) })
  assert.equal(await readCopy(copy, 'header1'), inHeader(opened.header1))
})
