// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxShapeLines.js through the relay, without an engine: lines that name no width get Word's before opening, and
// the leader of an old callout is put where it was in each export. The files are made up; the engine's forms are its own.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { withEngineShape } from '../../src/utils/docxEngineShape.js'
import { sizesOf, outgrown, usualWeight, widenLines, turnLeaders, leadersOf, measureOutlines, plain } from '../../src/utils/docxShapeLines.js'
import { readZipEntryText } from '../../src/utils/docxAppProps.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const old = shapes => `<w:p><w:r><w:t>签字：</w:t></w:r><w:r><w:pict>${shapes}</w:pict></w:r></w:p>`
const LINE = '<v:line id="L1" style="position:absolute;z-index:251659264" from="0,40pt" to="200pt,40pt"/>', RECT = '<v:rect id="R1" style="position:absolute;width:120pt;height:50pt"/>'
const drawn = (inner, style = '') => `<w:p><w:r><mc:AlternateContent><mc:Choice Requires="wps"><w:drawing><wps:wsp><wps:spPr>${inner}</wps:spPr>${style}<wps:bodyPr/></wps:wsp></w:drawing></mc:Choice><mc:Fallback><w:pict>${LINE}</w:pict></mc:Fallback></mc:AlternateContent></w:r></w:p>`
const BLACK = '<a:solidFill><a:srgbClr val="000000"/></a:solidFill>'

/** Opens a file, and exports whatever `write` makes of the body the engine was given. */
async function relayOf(body, write = xml => xml, options, later = write) {
  const seen = {}, file = await docx(body, options)
  const relay = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (action === 'load_document') { seen.bytes = params.bytes; seen.same = params.bytes === file; return { success: true, baselineBytes: await docx(write(body), options) } }
    return { success: true, bytes: await docx(later(body), options) }
  } })
  const opened = await relay.executeCommand('load_document', { bytes: file, baseline: true })
  return { seen, opened, part: (name = 'document') => readZipEntryText(seen.bytes, `word/${name}.xml`), save: () => relay.executeCommand('export_document') }
}
const body = async bytes => readZipEntryText(new Uint8Array(bytes), 'word/document.xml')

test('an old line or box without a width is opened with 0.75 pt, in a header as well', async () => {
  const { part } = await relayOf(old(LINE + RECT), undefined, { headers: { header1: old(LINE) } })
  assert.match(await part(), /<v:line strokeweight=".75pt" id="L1"/)
  assert.match(await part(), /<v:rect strokeweight=".75pt" id="R1"/)
  assert.match(await part('header1'), /<v:line strokeweight=".75pt" id="L1"/)
})

test('a picture gets the width only when it says itself that it has a border', async () => {
  const picture = stroked => `<v:shape id="P" ${stroked}style="width:9pt"><v:imagedata r:id="img"/></v:shape>`
  assert.match(await (await relayOf(old(picture('stroked="t" ')))).part(), /<v:shape strokeweight=".75pt" id="P"/)
  assert.equal((await relayOf(old(picture('')))).seen.same, true)
})

test('a line that names a width, has none, or is not a drawn line stays as it is, and the file with it', async () => {
  const type = (id, more) => `<v:shapetype id="_x0000_t${id}" o:spt="${id}" ${more}><v:stroke joinstyle="miter"/></v:shapetype><v:shape id="S" type="#_x0000_t${id}" style="width:9pt"/>`
  for (const shapes of [
    LINE.replace('<v:line', '<v:line strokeweight="0"'), LINE.replace('<v:line', "<v:line alt=\"a>b\" strokeweight='.25pt'"),
    RECT.replace('<v:rect', '<v:rect stroked="f"'), RECT.replace('<v:rect', '<v:rect o:hr="t"'),
    '<v:shape id="P" style="width:9pt"><v:imagedata r:id="img"/></v:shape>', '<v:oval id="O" style="width:9pt"><v:stroke weight="2pt"/></v:oval>',
    type(75, 'stroked="f"'), type(1, 'strokeweight="3pt"'),
  ]) assert.equal((await relayOf(old(shapes))).seen.same, true, shapes)
  for (const ln of ['<a:ln w="0">' + BLACK + '</a:ln>', '<a:ln w="3175">' + BLACK + '</a:ln>', '<a:ln><a:noFill/></a:ln>', '<a:ln/>', '']) assert.equal((await relayOf(drawn(ln))).seen.same, true, ln)
  assert.equal((await relayOf(drawn(`<a:ln>${BLACK}</a:ln>`, '<wps:style><a:lnRef idx="2"><a:schemeClr val="accent1"/></a:lnRef></wps:style>'))).seen.same, true)
})

test('a new line without a width gets it too; the old form kept beside it is left alone', async () => {
  const { part } = await relayOf(drawn(`<a:ln cap="flat">${BLACK}</a:ln>`) + drawn(`<a:ln>${BLACK}</a:ln>`, '<wps:style><a:lnRef idx="0"/></wps:style>'))
  const xml = await part()
  assert.match(xml, /<a:ln w="9525" cap="flat">/)
  assert.equal(xml.split('<a:ln w="9525"').length, 3)
  assert.doesNotMatch(xml, /strokeweight/)
})

test('the width the file sets for its old shapes is used where it sets one', () => {
  const settings = '<w:settings><w:hdrShapeDefaults><o:shapedefaults v:ext="edit"/></w:hdrShapeDefaults><w:shapeDefaults><o:shapedefaults v:ext="edit" fillcolor="white"><v:fill color="white"/><v:stroke weight="1pt"/></o:shapedefaults></w:shapeDefaults></w:settings>'
  assert.equal(usualWeight(settings, 'w:shapeDefaults'), '1pt')
  assert.equal(usualWeight(settings, 'w:hdrShapeDefaults'), '.75pt')
  assert.equal(usualWeight('', 'w:shapeDefaults'), '.75pt')
  assert.match(widenLines(LINE, '1pt'), /strokeweight="1pt"/)
})

const TYPE = '<v:shapetype id="_x0000_t180" coordsize="21600,21600" o:spt="180" adj="-1800,24300,-1800,4050" path="m@0@1l@2@3nfem,l21600,r,21600l,21600xe"/>'
const callout = adj => `<v:shape id="C" type="#_x0000_t180" style="position:absolute;width:113pt;height:35pt" strokeweight="1pt"${adj}><v:textbox><w:txbxContent><w:p/></w:txbxContent></v:textbox></v:shape>`
const written = (values, prst = 'borderCallout1') => drawn(`<a:prstGeom prst="${prst}"><a:avLst>${values.map((v, i) => `<a:gd name="adj${i + 1}" fmla="val ${v}"/>`).join('')}</a:avLst></a:prstGeom>`)
const leader = xml => [...xml.matchAll(/<a:gd name="adj(\d)" fmla="val (-?\d+)"\/>/g)].map(m => [+m[1], +m[2]])

test('the leader of an old callout is written where it was, in the export made on opening and in every save', async () => {
  const { opened, save } = await relayOf(old(TYPE + callout(' adj="-8462,25277,19879,25277,-8873,20742"')), () => written([-8462, 25277, 19879, 25277]))
  const right = [[1, 117023], [2, -39176], [3, 117023], [4, 92032]]
  assert.deepEqual(leader(await body(opened.baselineBytes)), right)
  for (let i = 0; i < 2; i++) assert.deepEqual(leader(await body((await save()).bytes)), right)
})

test('numbers the callout leaves out are those of the engine; a leader that was moved, or never was an old one, is left alone', async () => {
  const usual = await relayOf(old(TYPE + callout(' adj=",,,9000"')), () => written([-1800, 24500, -1800, 9000]))
  assert.deepEqual(leader(await body((await usual.save()).bytes)), [[1, 113426], [2, -8333], [3, 41667], [4, -8333]])
  for (const written_ of [written([-1800, 24500, -1800, 5000]), written([-1800, 24500, -1800, 4000], 'wedgeRectCallout')]) {
    const { save } = await relayOf(old(TYPE + callout('')), () => written_)
    assert.deepEqual(leader(await body((await save()).bytes)), leader(written_))
  }
  const none = await relayOf(written([18750, -8333, 112500, -38333]))
  assert.equal(none.seen.same, true)
})

const PT = 12700, HUGE = '<wp:extent cx="2147483647" cy="2147483647"/>', extent = (cx, cy) => `<wp:extent cx="${cx * PT}" cy="${cy * PT}"/>`
const group = (width, height) => `<v:group id="G" style="position:absolute;width:${width}pt;height:${height}pt">${LINE}</v:group>`
const refused = async (before, after, name, reason) => {
  const { save, opened } = await relayOf(before, () => after), result = await save()
  assert.equal(opened.success, true, name)
  assert.equal(result.success, false, name)
  assert.equal(result.code, 'DOCX_INVALID_XML', name)
  assert.equal(result.reason, reason, name)
  assert.ok(result.copy?.byteLength || result.copy?.length, name)
}
const saved = async (before, after = before, opened = after) => assert.equal((await (await relayOf(before, () => opened, undefined, () => after)).save()).success, true, after)

test('the sizes of drawings are read in both forms and every unit, and nowhere else', () => {
  assert.equal(sizesOf(extent(100, 300)).largest, 300 * PT)
  assert.equal(sizesOf(old(group(-250, 90))).largest, 250 * PT)
  assert.equal(sizesOf('<v:rect style="width:10in;height:5cm"/>').largest, 9144000)
  assert.equal(sizesOf(extent(1, 2) + '<mc:Fallback>' + old(group(250, 90)) + '</mc:Fallback>').largest, 2 * PT)
  assert.equal(sizesOf('<v:line from="0,40pt" to="260pt,40pt"/>').largest, 260 * PT)
  assert.deepEqual(sizesOf('<w:pgSz w:w="11906" w:h="16838"/><w:t>a width:999pt</w:t><v:shape style="width:999;height:999"/>'), { largest: 0, page: 16838 * 635, beyond: [], inner: [], all: [], unsure: true })
  assert.deepEqual(sizesOf('<a:chExt cx="55468146600" cy="1"/><a:ext cx="1999999999" cy="1"/><a:off x="5338013760" y="0"/>'), { largest: 0, page: 0, beyond: [], inner: [55468146600], all: [], unsure: false })
})

test('drawings that come out many times their size and over the page, in either form, are refused with a copy', async () => {
  const box = old(group(200, 50))
  await refused(box, old(group(200, 4320)), 'old form')
  await refused(box, drawn(extent(2141, 738)), 'new form')
  await refused(old('<v:line id="L" from="0,0" to="223pt,0"/>'), drawn(extent(2141, 738)), 'a line')
  await refused(old(group(570, 456)), old(group(-60873552.2, 60873552.2)), 'below zero', 'hugeDrawing')
  await refused(box, drawn(extent(0, 0) + '<a:chExt cx="55468146600" cy="1"/>'), 'within a group')
})

test('an export with a size Word cannot take is refused also where the file had one as wrong, or names none', async () => {
  await refused(old(group(-656495.75, 320914.2)), drawn(HUGE), 'one as wrong', 'hugeDrawing')
  await refused(old('<v:rect id="R" style="position:absolute"/>'), drawn(HUGE), 'none', 'hugeDrawing')
})

test('sizes of usual growth, those of the file itself and a larger page are no reason to refuse a save', async () => {
  await saved(old(group(-656495.75, 320914.2)))
  await saved(old(group(200, 100)), '<w:p/>')
  await saved(old(group(433, 20)), old(group(867.95, 1.8)))
  await saved(old(group(900, 100)), old(group(1700, 100)))
  await saved(old('<v:rect id="R" style="position:absolute"/>'), drawn(extent(1500, 100)))
  const file = { largest: 200 * PT, page: 16838 * 635, beyond: [], inner: [], all: [], unsure: false }
  assert.equal(outgrown({ largest: 1500 * PT, page: 16838 * 635, beyond: [], inner: [], all: [], unsure: false }, file), true)
  assert.equal(outgrown({ largest: 1500 * PT, page: 31680 * 635, beyond: [], inner: [], all: [], unsure: false }, file), false)
})

test('a shape whose outline names its measure nowhere is opened with the usual one', async () => {
  const shape = (type, more, path = 'm,l21600,r,21600l,21600xe') => `<v:shape id="S" type="#${type}" strokeweight="1pt" style="width:9pt;height:9pt" path="${path}"${more}/>`
  assert.match(await (await relayOf(old(shape('shapetype_202', ' adj="1,2"')))).part(), /<v:shape coordsize="21600,21600" id="S"/)
  for (const shapes of [
    TYPE + shape('_x0000_t180', ''), shape('shapetype_202', ' coordsize="1000,1000"'), shape('shapetype_202', '', 'm,l900,,900,900xe'), shape('shapetype_202', '').replace(' type="#shapetype_202"', ''),
  ]) assert.equal((await relayOf(old(shapes))).seen.same, true, shapes)
})

test('an old callout whose type the file names but does not hold is opened with that type, and keeps its leader', async () => {
  const shape = '<v:shape id="S" type="#shapetype_180" o:spt="100" adj="-8280,24300,-1800,4050" path="m,l21600,r,21600l,21600xem@1@0l@3@2nfe" strokeweight="1pt" style="width:99pt;height:34pt"/>'
  const { part, save } = await relayOf(old(shape + shape), () => written([-8280, 24300, -1800, 4050]))
  const given = await part()
  assert.equal(given.match(/<v:shapetype id="_x0000_t180"/g).length, 1)
  assert.equal(given.match(/<v:shape type="#_x0000_t180" id="S" adj="-8280,24300,-1800,4050" strokeweight="1pt" style="width:99pt;height:34pt"\/>/g).length, 2)
  assert.deepEqual(leader(await body((await save()).bytes)), [[1, 112500], [2, -38333], [3, 18750], [4, -8333]])
})

test('a small shape that opening made many times as large is refused; one that somebody made as large is theirs', async () => {
  const seal = old(RECT.replace('120pt;height:50pt', '30pt;height:30pt')), A4 = '<w:p><w:pPr><w:sectPr><w:pgSz w:w="11906" w:h="16838"/></w:sectPr></w:pPr></w:p>'
  await refused(seal + A4, drawn(extent(900, 900)) + A4, 'a seal over the page')
  await refused(old('<v:line id="L" from="0,0" to="500pt,0"/>') + seal, drawn(extent(500, 0)) + drawn(extent(950, 950)), 'next to a long line')
  await refused(old('<v:rect id="R" style="position:absolute;width:100;height:100"/>'), drawn(extent(50000, 50000)), 'without a unit')
  await refused(old(group(456, 570)), drawn(extent(0, 0)) + '<mc:Fallback>' + old(group(-60873552.2, 60873552.2)) + '</mc:Fallback>', 'a canvas that is lost')
  // A line across the page names no width, the engine writes that of the text.
  await saved(old('<v:rect id="H" style="width:0;height:1.5pt" o:hr="t" stroked="f"/>') + A4, drawn(extent(516, 2)) + A4)
  const as = (...size) => drawn(extent(...size)) + A4
  await saved(old(group(200, 100)) + A4, as(1050, 300), as(200, 100))
  await saved(seal + A4, as(900, 900), as(30, 30))
  // Made small again by somebody, or taken out, after opening had made it large.
  await saved(seal + A4, as(30, 30), as(900, 900))
  await saved(seal + A4, A4, as(900, 900))
  // Given as a part of the page, which the engine works out.
  await saved(old('<v:rect id="R" style="position:absolute;width:2pt;height:99pt;mso-height-percent:900"/>') + A4, as(2, 755))
})

test('comments and CDATA in a part hide neither a size nor a leader', async () => {
  const box = old(group(200, 50)), NOTE = '<!-- a -->'
  await refused(NOTE + box, drawn(HUGE), 'a comment in the file', 'hugeDrawing')
  await refused(box, NOTE + drawn(HUGE), 'a comment in the export', 'hugeDrawing')
  await refused(box, '<w:p><w:r><w:t><![CDATA[<]]></w:t></w:r></w:p>' + drawn(HUGE), 'CDATA in the export', 'hugeDrawing')
  const shape = old(TYPE + callout(' adj="-8462,25277,19879,25277"')), points = written([-8462, 25277, 19879, 25277])
  await refused(shape, NOTE + points, 'a leader')
  const { save } = await relayOf(NOTE + shape, () => points)
  assert.deepEqual(leader(await body((await save()).bytes))[0], [1, 117023])
  await saved(NOTE + box)
  await saved(box, `<!--${HUGE}-->` + box)
  const clean = '<w:t>a</w:t>'
  assert.equal(plain(clean), clean)
  assert.equal(plain('<a/><!-- <b/> --><w:t><![CDATA[1<2 & 3]]></w:t><!-- open'), '<a/><w:t>1&lt;2 &amp; 3</w:t>')
})

test('a width or a hidden line given by the v:stroke of a shape or of its type is kept', async () => {
  const typed = stroke => `<v:shapetype id="_x0000_t1" o:spt="1"><v:stroke ${stroke}/></v:shapetype><v:shape id="S" type="#_x0000_t1" style="width:9pt"/>`
  for (const shapes of [typed('weight="2pt"'), typed('on="f"'), '<v:rect id="R" style="width:9pt"><v:stroke on="f"/></v:rect>']) assert.equal((await relayOf(old(shapes))).seen.same, true, shapes)
})

test('the time to read a part grows with its length', () => {
  const SHAPE = '<v:shape id="S" type="#_x0000_t180" style="width:9pt"/>'
  for (const [name, read, make] of [
    ['forms left open', widenLines, n => '<v:line ' + '<mc:Fallback>'.repeat(n)],
    ['drawings left open', widenLines, n => '<a:ln>' + '<wps:wsp>'.repeat(n)],
    ['types left open', widenLines, n => '<v:line ' + '<v:shapetype '.repeat(n)],
    ['shapes', widenLines, n => SHAPE.repeat(n)],
    ['a long type', widenLines, n => '<v:shapetype id="_x0000_t180">' + '<v:f eqn="1"/>'.repeat(n) + '</v:shapetype>' + SHAPE.repeat(n)],
    ['geometry left open', text => turnLeaders(text, [[-1800, 24500, -1800, 4000]]), n => '<a:prstGeom '.repeat(n)],
    ['leaders', text => turnLeaders(text, leadersOf(text)), n => (TYPE + SHAPE).repeat(n) + written([1, 2, 3, 4]).repeat(n / 10)],
    ['sizes', sizesOf, n => '<v:rect style="width:9pt" '.repeat(n) + extent(1, 2).repeat(n)],
    ['outlines', measureOutlines, n => '21600' + '<v:shape type="#a" path="21600" '.repeat(n)],
    ['comments left open', plain, n => '<!-- a --><!--'.repeat(n)],
  ]) {
    const text = make(50000), from = performance.now()
    read(text)
    assert.ok(performance.now() - from < 5000, name + ' ' + (performance.now() - from))
  }
})

/** A file with a header that its relationships name but that is not there. */
async function lacking(body, headers) {
  const zip = await JSZip.loadAsync(await docx(body, { headers: { ...headers, header9: '<w:p/>' } }))
  zip.remove('word/header9.xml')
  return zip.generateAsync({ type: 'uint8array' })
}

test('a header that is named but missing takes nothing from the rest of the file; a file of another kind is passed without a warning', async t => {
  const warn = t.mock.method(console, 'warn', () => {})
  const behind = value => `<w:p><w:r><w:drawing><wp:anchor behindDoc="${value}"><wp:extent cx="1270000" cy="635000"/><wp:docPr id="1" name="Logo"/></wp:anchor></w:drawing></w:r></w:p>`
  const run = async (file, written) => {
    const seen = {}, relay = withEngineShape({ dispose() {}, async executeCommand(action, params) {
      if (action !== 'load_document') return { success: true, bytes: await written }
      seen.bytes = params.bytes
      return { success: true, baselineBytes: await written }
    } })
    await relay.executeCommand('load_document', { bytes: file, baseline: true })
    return { seen, result: await relay.executeCommand('export_document') }
  }
  const { seen, result } = await run(await lacking(old(LINE), { header1: behind(0) }), lacking(old(LINE), { header1: behind(1) }))
  assert.match(await body(seen.bytes), /strokeweight=".75pt"/)
  assert.equal(result.success, true)
  assert.match(await readZipEntryText(result.bytes, 'word/header1.xml'), / behindDoc="0"/)
  const huge = (await run(await lacking('<!-- a -->' + old(group(200, 50))), lacking(drawn(HUGE)))).result
  assert.deepEqual([huge.success, huge.reason], [false, 'hugeDrawing'])
  const book = new Uint8Array(await new JSZip().file('xl/workbook.xml', '<workbook/>').generateAsync({ type: 'uint8array' }))
  assert.equal((await run(book, book)).seen.bytes, book)
  assert.deepEqual(warn.mock.calls.map(c => c.arguments.join(' ')), [])
})
