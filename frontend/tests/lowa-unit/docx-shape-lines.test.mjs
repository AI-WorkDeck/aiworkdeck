// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxShapeLines.js through the relay, without an engine: lines that name no width get Word's before opening, and
// the leader of an old callout is put where it was in each export. The files are made up; the engine's forms are its own.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { withEngineShape } from '../../src/utils/docxEngineShape.js'
import { oversizedOf, usualWeight, widenLines } from '../../src/utils/docxShapeLines.js'
import { readZipEntryText } from '../../src/utils/docxAppProps.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const old = shapes => `<w:p><w:r><w:t>签字：</w:t></w:r><w:r><w:pict>${shapes}</w:pict></w:r></w:p>`
const LINE = '<v:line id="L1" style="position:absolute;z-index:251659264" from="0,40pt" to="200pt,40pt"/>', RECT = '<v:rect id="R1" style="position:absolute;width:120pt;height:50pt"/>'
const drawn = (inner, style = '') => `<w:p><w:r><mc:AlternateContent><mc:Choice Requires="wps"><w:drawing><wps:wsp><wps:spPr>${inner}</wps:spPr>${style}<wps:bodyPr/></wps:wsp></w:drawing></mc:Choice><mc:Fallback><w:pict>${LINE}</w:pict></mc:Fallback></mc:AlternateContent></w:r></w:p>`
const BLACK = '<a:solidFill><a:srgbClr val="000000"/></a:solidFill>'

/** Opens a file, and exports whatever `write` makes of the body the engine was given. */
async function relayOf(body, write = xml => xml, options) {
  const seen = {}, file = await docx(body, options)
  const relay = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (action === 'load_document') { seen.bytes = params.bytes; seen.same = params.bytes === file; return { success: true, baselineBytes: await docx(write(body), options) } }
    return { success: true, bytes: await docx(write(body), options) }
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

const HUGE = '<wp:extent cx="2147483647" cy="2147483647"/>', group = (width, height) => `<v:group id="G" style="position:absolute;width:${width}pt;height:${height}pt">${LINE}</v:group>`

test('sizes no drawing can have are told from large ones, in both forms', () => {
  assert.deepEqual(oversizedOf(HUGE), ['2147483647', '2147483647'])
  assert.deepEqual(oversizedOf('<a:chExt cx="55468146600" cy="1"/>'), ['55468146600'])
  assert.deepEqual(oversizedOf(group(4367570.6, -60873552.2)), ['4367570.6pt', '-60873552.2pt'])
  assert.deepEqual(oversizedOf('<wp:extent cx="1999999999" cy="1"/><a:off x="5338013760" y="0"/>' + group(4320, 200) + '<w:t>width:9999999pt</w:t>'), [])
})

test('an export with a size Word cannot take, in either form, is refused with a copy', async () => {
  for (const [name, bad] of Object.entries({ new: drawn(HUGE), old: old(group(4367570.6, 1371424.4)) })) {
    const { save, opened } = await relayOf(old(group(200, 100)), () => bad)
    const result = await save()
    assert.equal(opened.success, true, name)
    assert.equal(result.success, false, name)
    assert.equal(result.code, 'DOCX_INVALID_XML', name)
    assert.ok(result.copy?.byteLength || result.copy?.length, name)
  }
})

test('a size the file had already, and one of usual measure, are no reason to refuse a save', async () => {
  for (const shapes of [group(-656495.75, 320914.2), group(200, 100)]) assert.equal((await (await relayOf(old(shapes))).save()).success, true)
  assert.equal((await (await relayOf(old(group(200, 100)), () => '<w:p/>')).save()).success, true)
})
