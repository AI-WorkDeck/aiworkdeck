// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxShapeWrap.js through the relay, without an engine: text boxes whose words do not wrap. The files are made up
// after page numbers of WPS; what the engine makes of them is copied from real exports.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { shapeForEngine, withEngineShape } from '../../src/utils/docxEngineShape.js'
import { readZipEntryText } from '../../src/utils/docxAppProps.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const NS = 'xmlns:v="urn:schemas-microsoft-com:vml" xmlns:o="urn:schemas-microsoft-com:office:office" xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006" xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape" xmlns:wpg="http://schemas.microsoft.com/office/word/2010/wordprocessingGroup"'
const p = (...runs) => `<w:p ${NS}>${runs.map(run => `<w:r>${run}</w:r>`).join('')}</w:p>`
const t = text => `<w:t xml:space="preserve">${text}</w:t>`
const words = text => `<w:txbxContent><w:p><w:r>${t(text)}</w:r></w:p></w:txbxContent>`
const both = (kind, inner, old) => `<mc:AlternateContent><mc:Choice Requires="${kind}"><w:drawing>${inner}</w:drawing></mc:Choice><mc:Fallback><w:pict>${old}</w:pict></mc:Fallback></mc:AlternateContent>`
const inAnchor = (name, inner, cx = 1828800) => `<wp:anchor behindDoc="0" relativeHeight="2"><wp:extent cx="${cx}" cy="1828800"/><wp:docPr id="9" name="${name}"/><a:graphic><a:graphicData uri="u">${inner}</a:graphicData></a:graphic></wp:anchor>`

/** A page number as WPS puts it in a footer. */
const NUMBER = (text, { name = '文本框 9', body = 'wrap="none" lIns="0" tIns="0" rIns="0" bIns="0"', fit = '<a:spAutoFit/>' } = {}) => both('wps',
  inAnchor(name, `<wps:wsp><wps:cNvSpPr txBox="1"/><wps:spPr/><wps:txbx>${words(text)}</wps:txbx><wps:bodyPr ${body}>${fit}</wps:bodyPr></wps:wsp>`),
  `<v:shape id="${name}" style="position:absolute;width:144pt;mso-wrap-style:none"><v:textbox style="mso-fit-shape-to-text:t" inset="0,0,0,0">${words(text)}</v:textbox></v:shape>`)
/** The same as the engine writes it, for the name it was opened with. */
const SAVED = (text, name, { cx, inset = '0', fit = '<a:spAutoFit/>', none = 'none' } = {}) => both('wps',
  inAnchor(name, `<wps:wsp><wps:cNvSpPr txBox="1"/><wps:spPr/><wps:txbx>${words(text)}</wps:txbx><wps:bodyPr lIns="${inset}" tIns="${inset}" rIns="${inset}" bIns="${inset}" anchor="t">${fit}</wps:bodyPr></wps:wsp>`, cx),
  `<v:rect id="shape_0" ID="${name}" stroked="f" style="position:absolute;width:144pt;mso-wrap-style:${none}"><v:textbox>${words(text)}</v:textbox></v:rect>`)
/** Two boxes of a chart in a group, the first not wrapping. */
const GROUP = (a, b) => both('wpg', inAnchor('组合 1', `<wpg:wgp><wps:wsp><wps:cNvPr id="3" name="比例"/><wps:cNvSpPr/><wps:txbx>${words(a)}</wps:txbx><wps:bodyPr wrap="none"><a:spAutoFit/></wps:bodyPr></wps:wsp><wps:wsp><wps:cNvPr id="4" name="公司"/><wps:cNvSpPr/><wps:txbx>${words(b)}</wps:txbx><wps:bodyPr wrap="square"/></wps:wsp></wpg:wgp>`), `<v:group><v:rect style="mso-wrap-style:none"><v:textbox>${words(a)}</v:textbox></v:rect></v:group>`)
const SAVED_GROUP = (boxes) => both('wpg', inAnchor('组合 1', `<wpg:wgp>${boxes.map(([text, name]) => `<wps:wsp><wps:cNvPr id="3" name="${name}"/><wps:cNvSpPr/><wps:txbx>${words(text)}</wps:txbx><wps:bodyPr anchor="t"><a:noAutofit/></wps:bodyPr></wps:wsp>`).join('')}</wpg:wgp>`), `<v:group>${boxes.map(([text, name]) => `<v:rect id="shape_0" ID="${name}" style="mso-wrap-style:square"><v:textbox>${words(text)}</v:textbox></v:rect>`).join('')}</v:group>`)

const parts = x => x instanceof Uint8Array ? x : typeof x === 'string' ? docx(x) : docx(x.body, { headers: x.headers })
const textOf = async (bytes, part = 'document') => readZipEntryText(bytes, `word/${part}.xml`)
const namesIn = xml => [...xml.matchAll(/<(?:wp:docPr|wps:cNvPr)\s[^>]* name="([^"]*)"/g)].map(m => m[1])
/** The names `file` is opened with, in order. */
const opens = async (file, part) => namesIn(await textOf((await shapeForEngine(await parts(file))).bytes, part))
/** Opens `file`, which the engine writes as `opened` before anyone edits it, and saves what it then writes as `saved`. */
async function save(file, saved, opened = saved) {
  const relay = withEngineShape({ dispose() {}, async executeCommand(action) {
    return action === 'load_document' ? { success: true, baselineBytes: await parts(opened) } : { success: true, bytes: await parts(saved) }
  } })
  const open = await relay.executeCommand('load_document', { bytes: await parts(file) })
  assert.ok(open.baselineBytes, open.baselineError)
  assert.doesNotMatch(await textOf(open.baselineBytes), /<[^<>]*awdw/)
  return relay.executeCommand('export_document', { name: 'a.docx' })
}
const kept = async result => {
  assert.deepEqual([result.success, result.code], [false, 'DOCX_INVALID_XML'])
  assert.doesNotMatch(await textOf(result.copy), /awdw/)
}
const saved = async (result, part) => { assert.equal(result.success, true, result.code); return textOf(result.bytes, part) }
/** Each box: its name, whether its words wrap, how it grows, and the same of the older form. */
const shown = xml => [...xml.matchAll(/<wps:wsp>[^]*?<\/wps:wsp>/g)].map(([shape]) => [shape.match(/<w:t(?: [^>]*)?>([^<]*)/)[1], shape.match(/ wrap="(\w+)"/)?.[1], shape.match(/<a:(spAutoFit|noAutofit)/)?.[1]].join(' '))

test('a page number that does not wrap is saved so, in both forms and with its own name', async () => {
  const [name] = await opens(p(NUMBER('1')))
  assert.match(name, /^文本框 9\[awdw:0:n\]$/)
  const xml = await saved(await save(p(NUMBER('1')), p(SAVED('1', name))))
  assert.match(xml, /<wps:bodyPr wrap="none" lIns="0" tIns="0" rIns="0" bIns="0" anchor="t"><a:spAutoFit\/>/)
  assert.deepEqual(namesIn(xml), ['文本框 9'])
  assert.match(xml, /ID="文本框 9" stroked="f" style="position:absolute;width:144pt;mso-wrap-style:none"><v:textbox style="mso-fit-shape-to-text:t" inset="0pt,0pt,0pt,0pt">/)
  assert.doesNotMatch(xml, /awdw/)
})

test('a page number in a footer, which the engine can write twice', async () => {
  const file = { body: p(t('正文')), headers: { footer1: p(NUMBER('1')), footer2: p(NUMBER('2')) } }
  const [one] = await opens(file, 'footer1'), [two] = await opens(file, 'footer2')
  assert.notEqual(one, two)
  const result = await save(file, { body: p(t('正文改')), headers: { footer1: p(SAVED('1', one)), footer2: p(SAVED('2', two)), footer3: p(SAVED('2', two)) } })
  for (const part of ['footer1', 'footer2', 'footer3']) {
    const xml = await saved(result, part)
    assert.match(xml, / wrap="none"/)
    assert.doesNotMatch(xml, /awdw/)
  }
})

test('a box keeps its own when its size, its words or its place among the others change', async () => {
  const file = p(NUMBER('1'), NUMBER('附注', { name: '框', body: 'wrap="square"' })), [name, other] = await opens(file)
  assert.equal(other, '框')
  const opened = p(SAVED('1', name), SAVED('附注', other))
  const after = async now => shown(await saved(await save(file, now, opened)))
  assert.deepEqual(await after(p(SAVED('1', name, { cx: 99 }), SAVED('附注', other))), ['1 none spAutoFit', '附注  spAutoFit'])
  assert.deepEqual(await after(p(SAVED('第一页', name), SAVED('1', other))), ['第一页 none spAutoFit', '1  spAutoFit'])
  assert.deepEqual(await after(p(SAVED('1', '形状1'), SAVED('1', name), SAVED('附注', other))), ['1  spAutoFit', '1 none spAutoFit', '附注  spAutoFit'])
  assert.deepEqual(await after(p(SAVED('1', name), SAVED('1', name), SAVED('附注', other))), ['1 none spAutoFit', '1 none spAutoFit', '附注  spAutoFit'])
  assert.deepEqual(await after(p(SAVED('附注', other))), ['附注  spAutoFit'])
  assert.deepEqual(await after(p(SAVED('附注', other), SAVED('1', name))), ['附注  spAutoFit', '1 none spAutoFit'])
})

test('boxes of a group get back what each of them said', async () => {
  const names = await opens(p(GROUP('100%', '甲公司')))
  assert.deepEqual(names, ['组合 1', '比例[awdw:0:ng]', '公司'])
  const xml = await saved(await save(p(GROUP('100%', '甲公司')), p(SAVED_GROUP([['100%', names[1]], ['甲公司', names[2]]]))))
  assert.deepEqual(shown(xml), ['100% none spAutoFit', '甲公司  noAutofit'])
  assert.match(xml, /ID="比例" style="mso-wrap-style:none"><v:textbox style="mso-fit-shape-to-text:t">/)
  assert.match(xml, /ID="公司" style="mso-wrap-style:square"><v:textbox>/)
})

test('words cut off at the edge, and words upright in a turned shape, stay so', async () => {
  const cut = p(NUMBER('长', { body: 'vertOverflow="clip" horzOverflow="clip" wrap="square"' })), [name] = await opens(cut)
  assert.match(await saved(await save(cut, p(SAVED('长', name)))), /<wps:bodyPr(?= )(?=[^>]* vertOverflow="clip")(?=[^>]* horzOverflow="clip")(?=[^>]* wrap="square")/)
  const turned = p(NUMBER('竖', { body: 'upright="1"' }).replace('<wps:spPr/>', '<wps:spPr><a:xfrm rot="5400000"/></wps:spPr>')), [second] = await opens(turned)
  assert.match(await saved(await save(turned, p(SAVED('竖', second)))), / upright="1"/)
  assert.deepEqual(await opens(p(NUMBER('平', { body: 'upright="1"' }))), ['文本框 9'])
})

test('a box of an older file, which only has the older form', async () => {
  const old = (id, text, style = 'mso-wrap-style:none') => `<w:pict><v:shape id="${id}" style="position:absolute;${style}"><v:textbox>${words(text)}</v:textbox></v:shape></w:pict>`
  const file = p(old('_x0000_s1030', '密级'), old('_x0000_s1031', '正文', ''), '<o:r idref="#_x0000_s1030"/>')
  const xml = await textOf((await shapeForEngine(await docx(file))).bytes)
  assert.match(xml, /<v:shape id="\[awdw:0:n\]"[^]*idref="#\[awdw:0:n\]"/)
  assert.match(xml, /<v:shape id="_x0000_s1031"/)
  const out = await saved(await save(file, p(SAVED('密级', '[awdw:0:n]'), SAVED('正文', ''))))
  assert.deepEqual(shown(out), ['密级 none spAutoFit', '正文  spAutoFit'])
  assert.deepEqual(namesIn(out), ['', ''])
})

/** A box of an older file, and a frame, which is what the engine makes of some of them: with a name of its own. */
const OLD = (kind, id, text, more = '', style = 'mso-wrap-style:none') => `<w:pict><v:${kind} id="${id}"${more} style="position:absolute;${style}"><v:textbox>${words(text)}</v:textbox></v:${kind}></w:pict>`
const FRAME = (text, name) => SAVED(text, name).replace(/<v:rect [^>]*>/, '<v:rect fillcolor="#FFFFFF" style="position:absolute;width:114pt">')

test('a drawn shape of an older file is opened with the number without which its name is dropped', async () => {
  const xml = await textOf((await shapeForEngine(await docx(p(OLD('rect', '_x0000_s1026', '甲'), OLD('oval', '椭圆', '乙'), OLD('rect', '框', '丙', ' o:spid="_x0000_s1040"'), OLD('rect', '', '丁'), '<o:r idref="#_x0000_s1026"/>')))).bytes)
  assert.deepEqual(xml.match(/<v:(?:rect|oval)[^>]*(?= style)/g), ['<v:rect o:spid="_x0000_s1026" id="[awdw:0:n]"', '<v:oval o:spid="_x0000_s90001" id="椭圆[awdw:1:n]"', '<v:rect id="框[awdw:2:n]" o:spid="_x0000_s1040"', '<v:rect o:spid="_x0000_s90003" id="[awdw:3:n]"'])
  assert.match(xml, /idref="#\[awdw:0:n\]"/)
})

test('a box of an older file that the engine opens as a frame is known by the name the engine gave it', async () => {
  const file = p(OLD('shape', '_x0000_s1031', '第二框'), OLD('shape', '_x0000_s1027', '第一框', '', '')), frames = (...boxes) => p(...boxes.map(([text, name]) => FRAME(text, name)))
  const opened = frames(['第二框', '框架1'], ['第一框', '框架2']), after = async (...boxes) => shown(await saved(await save(file, frames(...boxes), opened)))
  assert.deepEqual(await after(['第二框', '框架1'], ['第一框', '框架2']), ['第二框 none spAutoFit', '第一框  spAutoFit'])
  const xml = await saved(await save(file, opened))
  assert.deepEqual(namesIn(xml), ['框架1', '框架2'])
  assert.equal(xml.match(/<v:rect fillcolor="#FFFFFF" style="mso-wrap-style:none;position/g).length, 1)
  assert.doesNotMatch(xml, /awdw/)
  // Other words, another box before it, and deleted.
  assert.deepEqual(await after(['新插', '形状1'], ['改了', '框架1'], ['第一框', '框架2']), ['新插  spAutoFit', '改了 none spAutoFit', '第一框  spAutoFit'])
  assert.deepEqual(await after(['第一框', '框架2']), ['第一框  spAutoFit'])
  // A copy of it, and a copy of the other one that got its name.
  await kept(await save(file, frames(['第二框', '框架1'], ['第一框', '框架2'], ['第二框', '框架3']), opened))
  await kept(await save(file, frames(['第一框', '框架1'], ['第一框', '框架2']), opened))
  await kept(await save(file, frames(['第一框', '框架1']), opened))
})

test('a frame that could be one of two boxes is not guessed', async () => {
  const file = p(OLD('shape', '_x0000_s1031', '1'), OLD('shape', '_x0000_s1027', '1', '', '')), opened = p(FRAME('1', '框架1'), FRAME('1', '框架2'))
  await kept(await save(file, opened))
  const alike = p(OLD('shape', '_x0000_s1031', '1'), OLD('shape', '_x0000_s1027', '1'))
  assert.deepEqual(shown(await saved(await save(alike, opened))), ['1 none spAutoFit', '1 none spAutoFit'])
  await kept(await save(p(OLD('shape', '_x0000_s1031', '1'), OLD('shape', '_x0000_s1027', '2', '', '')), p(FRAME('1', '框架1'), FRAME('2', '框架1'))))
})

test('a box that lost its mark is kept as a copy, and one that was deleted is not', async () => {
  const file = p(NUMBER('1'), NUMBER('1', { name: '框', body: '' })), [name] = await opens(file)
  const opened = p(SAVED('1', name), SAVED('1', '框'))
  await kept(await save(file, p(SAVED('1', '改了名'), SAVED('1', '框')), opened))
  assert.deepEqual(shown(await saved(await save(file, p(SAVED('1', '框')), opened))), ['1  spAutoFit'])
  // Lost on opening: whatever its words are by now.
  await kept(await save(file, p(SAVED('新字', '形状1'), SAVED('1', '框')), p(SAVED('1', '形状1'), SAVED('1', '框'))))
  await kept(await save(p('<!-- x -->' + NUMBER('1')), p(SAVED('1', '形状1'))))
  await saved(await save(p('<!-- x -->' + NUMBER('1')), p(t('删了'))))
})

test('a box pasted from another document into one without such boxes', async () => {
  const xml = await saved(await save(p(t('正文')), p(SAVED('1', '文本框 9[awdw:4:n]')), p(t('正文'))))
  assert.deepEqual(shown(xml), ['1 none spAutoFit'])
  assert.deepEqual(namesIn(xml), ['文本框 9'])
})

/** A box alone, and two in a group that is drawn twice as large, with their sizes. */
const SIZED = (text, name, cx, cy, fit = '<a:spAutoFit/>') => `<w:drawing>${inAnchor(name, `<wps:wsp><wps:cNvSpPr txBox="1"/><wps:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="${cx}" cy="${cy}"/></a:xfrm></wps:spPr><wps:txbx>${words(text)}</wps:txbx><wps:bodyPr>${fit}</wps:bodyPr></wps:wsp>`, cx).replace(' cy="1828800"', ` cy="${cy}"`)}</w:drawing>`
const SIZED_GROUP = (boxes, scale) => `<w:drawing>${inAnchor('组合 1', `<wpg:wgp><wpg:cNvGrpSpPr/><wpg:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="200000" cy="200000"/><a:chOff x="0" y="0"/><a:chExt cx="${200000 / scale}" cy="${200000 / scale}"/></a:xfrm></wpg:grpSpPr>${boxes.map(([text, name, cx, cy]) => `<wps:wsp><wps:cNvPr id="3" name="${name}"/><wps:cNvSpPr/><wps:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="${cx}" cy="${cy}"/></a:xfrm></wps:spPr><wps:txbx>${words(text)}</wps:txbx><wps:bodyPr><a:spAutoFit/></wps:bodyPr></wps:wsp>`).join('')}</wpg:wgp>`)}</w:drawing>`
const sizes = xml => [...xml.matchAll(/<(?:wp:extent|a:ext) cx="(\d+)" cy="(\d+)"/g)].map(m => m[1] + 'x' + m[2])

test('a box nobody changed is saved as wide and as high as it was', async () => {
  const file = p(SIZED('100%', '框', 54610, 80010)), [name] = await opens(file)
  assert.equal(name, '框[awdw:0:]')
  const opened = p(SIZED('100%', name, 53960, 79960)), after = async now => sizes(await saved(await save(file, p(now), opened)))
  assert.deepEqual(await after(SIZED('100%', name, 53960, 79960)), ['54610x80010', '54610x80010'])
  // Made larger, by little or by much; other words; a second box of its name next to it that was made larger.
  assert.deepEqual(await after(SIZED('100%', name, 54320, 79960)), ['54320x79960', '54320x79960'])
  assert.deepEqual(await after(SIZED('100%', name, 90000, 79960)), ['90000x79960', '90000x79960'])
  assert.deepEqual(await after(SIZED('100.5%', name, 53960, 79960)), ['53960x79960', '53960x79960'])
  assert.deepEqual(await after(SIZED('100%', name, 53960, 79960) + SIZED('100%', name, 53960, 99999)), ['54610x80010', '54610x80010', '53960x99999', '53960x99999'])
  // A box that only had its size to go back can lose its mark: nothing it says is lost.
  assert.deepEqual(await after(SIZED('100%', '形状1', 53960, 79960)), ['53960x79960', '53960x79960'])
})

test('boxes of a group go back to their sizes, in the measure of the group as it is saved', async () => {
  const file = p(SIZED_GROUP([['100%', '比例', 10000, 5000], ['甲公司', '公司', 30000, 5000]], 2)), [, a, b] = await opens(file)
  const opened = p(SIZED_GROUP([['100%', a, 19350, 9900], ['甲公司', b, 59350, 9900]], 1))
  const now = p(SIZED_GROUP([['100%', a, 19350, 9900], ['甲公司', b, 70000, 9900]], 1))
  assert.deepEqual(sizes(await saved(await save(file, now, opened))).slice(-2), ['20000x10000', '70000x9900'])
})

test('a file without such boxes is opened as the very same bytes', async () => {
  for (const body of [p(NUMBER('1', { body: 'wrap="square"' })), p(NUMBER('1', { body: '' })), p(t('wrap="none"'))]) {
    const bytes = await docx(body), opened = await shapeForEngine(bytes)
    assert.equal(opened.bytes, bytes)
  }
})

const bodyOf = async body => textOf((await shapeForEngine(await docx(body))).bytes)

test('the mark goes on the box itself: a bookmark, a style or another box with the same id keeps its own', async () => {
  const plain = '<w:p><w:pPr><w:pStyle w:val="Normal"/></w:pPr><w:bookmarkStart w:id="1" w:name="bm"/><w:r><w:t>#1 Normal</w:t></w:r><w:bookmarkEnd w:id="1"/></w:p>'
  const xml = await bodyOf(plain + p(OLD('shape', '1', '甲'), OLD('shape', 'Normal', '乙'), '<o:r idref="#1"/><o:r idref="#Normal"/><o:r idref="#10"/>'))
  assert.ok(xml.includes(plain))
  assert.deepEqual(xml.match(/<v:shape id="[^"]*"|idref="[^"]*"/g), ['<v:shape id="1[awdw:0:n]"', '<v:shape id="Normal[awdw:1:n]"', 'idref="#1[awdw:0:n]"', 'idref="#Normal[awdw:1:n]"', 'idref="#10"'])
  // The next box of a chain, and a control, name a box too.
  const chained = await bodyOf(p(OLD('shape', '_x0000_s1030', '甲'), '<w:pict><v:shape id="b"><v:textbox style="mso-next-textbox:#_x0000_s1030"/></v:shape></w:pict><w:control w:shapeid="_x0000_s1030"/>'))
  assert.match(chained, /mso-next-textbox:#\[awdw:0:n\]"[^]*w:shapeid="\[awdw:0:n\]"/)
})

test('boxes of an older file that share one id are each opened with what they say', async () => {
  const file = p(OLD('shape', 'shape_0', '甲'), OLD('shape', 'shape_0', '乙', '', 'mso-wrap-style:square'), OLD('shape', 'shape_0', '丙'), '<o:r idref="#shape_0"/>')
  assert.deepEqual((await bodyOf(file)).match(/<v:shape id="[^"]*"|idref="[^"]*"/g), ['<v:shape id="shape_0[awdw:0:n]"', '<v:shape id="shape_0"', '<v:shape id="shape_0[awdw:1:n]"', 'idref="#shape_0"'])
  const opened = p(SAVED('甲', 'shape_0[awdw:0:n]'), SAVED('乙', 'shape_0', { none: 'square' }), SAVED('丙', 'shape_0[awdw:1:n]'))
  assert.deepEqual(shown(await saved(await save(file, opened))), ['甲 none spAutoFit', '乙  spAutoFit', '丙 none spAutoFit'])
})

test('a refused save keeps no mark in its copy, and every word', async () => {
  const text = '标记 [awdw:1:n] 照留', file = p(NUMBER('1'), t(text)), [name] = await opens(p(NUMBER('1')))
  const { refusedWithCopy } = await import('../../src/utils/docxSaveGuard.js')
  const copies = [await refusedWithCopy({ bytes: await docx(p(SAVED('1', name), t(text)), { headers: { footer1: p(SAVED('2', name)) } }) }, { checked: true })]
  // The same through the relay, where the check inside it refuses.
  const relay = withEngineShape({ dispose() {}, executeCommand: async action => action === 'load_document' ? { success: true } : copies[0] })
  await relay.executeCommand('load_document', { bytes: await docx(file) })
  copies.push(await relay.executeCommand('export_document', {}))
  for (const { copy } of copies) {
    const xml = await textOf(copy)
    assert.deepEqual(namesIn(xml), ['文本框 9'])
    assert.ok(xml.includes(text))
    assert.doesNotMatch(await textOf(copy, 'footer1'), /awdw/)
  }
})

test('a box the user lets wrap, or stops from wrapping, is saved so', async () => {
  const file = p(NUMBER('1')), [name] = await opens(file), opened = p(SAVED('1', name)), wraps = p(SAVED('1', name, { none: 'square' }))
  const xml = await saved(await save(file, wraps, opened))
  assert.deepEqual(shown(xml), ['1 square spAutoFit'])
  assert.match(xml, /ID="文本框 9" stroked="f" style="position:absolute;width:144pt;mso-wrap-style:square">/)
  // Only that one of two with one name; and a box of an older file.
  assert.deepEqual(shown(await saved(await save(file, p(SAVED('1', name), SAVED('1', name, { none: 'square' })), opened))), ['1 none spAutoFit', '1 square spAutoFit'])
  const old = p(OLD('rect', '框', '密级')), made = none => p(SAVED('密级', '框[awdw:0:n]', { none }))
  assert.deepEqual(shown(await saved(await save(old, made('square'), made('none')))), ['密级 square spAutoFit'])
  // Where the engine writes that it wraps from the start, as in a group, nothing tells: it stays as the file has it.
  assert.deepEqual(shown(await saved(await save(file, wraps, wraps))), ['1 none spAutoFit'])
  const other = p(SIZED('甲', '框', 54610, 80010)), [second] = await opens(other)
  const now = none => p(SAVED('甲', second, { none }))
  assert.deepEqual(shown(await saved(await save(other, now('none'), now('square')))), ['甲 none spAutoFit'])
})

test('words that look like a mark are words', async () => {
  const text = '示例标记为 [awdw:1:n] 不要删', file = p(NUMBER('1'), t(text)), [name] = await opens(file)
  assert.match(name, /\[awdw:0:n\]$/)
  const xml = await saved(await save(file, p(SAVED('1', name), t(text))))
  assert.ok(xml.includes(text))
  assert.deepEqual(shown(xml), ['1 none spAutoFit'])
})

test('a box in a footer that cannot be marked as the document itself has a comment is kept as a copy', async () => {
  const file = { body: '<!-- x -->' + p(t('正文')), headers: { footer1: p(NUMBER('1')) } }
  await kept(await save(file, { body: p(t('正文')), headers: { footer1: p(SAVED('1', '文本框 9')) } }))
})

test('a box without a name, and an older form that says less', async () => {
  const group = p(GROUP('100%', '甲公司')).replace('<wps:cNvPr id="3" name="比例"/>', '<wps:cNvPr id="3"/>')
  assert.deepEqual(await opens(group), ['组合 1', '[awdw:0:ng]', '公司'])
  const [name] = await opens(p(NUMBER('1')))
  const less = p(SAVED('1', name)).replace(';mso-wrap-style:none', '').replace('<v:textbox>', '<v:textbox style="a:b">')
  assert.match(await saved(await save(p(NUMBER('1')), less)), /ID="文本框 9" stroked="f" style="mso-wrap-style:none;position:absolute;width:144pt"><v:textbox style="mso-fit-shape-to-text:t;a:b" inset=/)
})

test('a header that is named but missing takes nothing from the rest of the file', async () => {
  const lacking = async body => {
    const zip = await JSZip.loadAsync(await docx(body, { headers: { header9: '<w:p/>' } }))
    zip.remove('word/header9.xml')
    return zip.generateAsync({ type: 'uint8array' })
  }
  const file = await lacking(p(NUMBER('1'))), [name] = await opens(file)
  assert.match(name, /\[awdw:0:n\]$/)
  assert.deepEqual(shown(await saved(await save(file, await lacking(p(SAVED('1', name)))))), ['1 none spAutoFit'])
  await kept(await save(await lacking('<!-- x -->' + p(NUMBER('1'))), await lacking(p(SAVED('1', '文本框 9')))))
})

test('the room the engine adds around a box is taken back, and the room of a line, a shadow or a turn is not', async () => {
  const room = (...sides) => `<wp:effectExtent l="${sides[0]}" t="${sides[1]}" r="${sides[2]}" b="${sides[3]}"/>`
  const rooms = xml => [...xml.matchAll(/<wp:effectExtent l="(\d+)" t="(\d+)" r="(\d+)" b="(\d+)"/g)].map(m => m.slice(1).join())
  const NONE = '<a:ln w="0"><a:noFill/></a:ln>'
  /** A box as the engine writes it, with its room, its line and what else it says of its looks. */
  const made = (name, sides, { looks = NONE, turn = '', cx = 1828800, text = '12' } = {}) => SIZED(text, name, cx, 247650)
    .replace('<wp:docPr', (sides ? room(...sides) : '') + '$&').replace('<a:xfrm>', `<a:xfrm${turn}>`).replace('</wps:spPr>', looks + '$&')
  const old = (more = '', style = 'mso-wrap-style:none') => p(OLD('rect', '框', '12', '', style).replace('<v:textbox>', more + '$&'))
  const after = async (file, now, opened = now) => rooms(await saved(await save(file, p(now), p(opened))))

  // An older file says nothing of it: 635 and 1270 are only the rounding of the engine, also once the box has grown.
  const mark = '框[awdw:0:n]', grown = made(mark, [0, 0, 635, 1270], { cx: 10673080 })
  assert.deepEqual(await after(old(), grown, made(mark, [0, 0, 635, 1270])), ['0,0,0,0'])
  assert.deepEqual(await after(old('<v:shadow on="f"/>'), grown), ['0,0,0,0'])
  // So does a newer one without it, whose box may be in the text.
  const bare = p(made('框')), [name] = await opens(bare), inline = xml => xml.replace(/wp:anchor/g, 'wp:inline')
  assert.deepEqual(await after(bare, made(name, [635, 0, 635, 0])), ['0,0,0,0'])
  assert.deepEqual(await after(inline(bare), inline(made(name, [635, 0, 635, 0]))), ['0,0,0,0'])

  // What the box shows needs its room, whoever gave it; and more than rounding is there for a reason.
  const looks = {
    line: '<a:ln w="38100"><a:solidFill><a:srgbClr val="000000"/></a:solidFill></a:ln>', unknown: '',
    shadow: NONE + '<a:effectLst><a:outerShdw dist="12700"/></a:effectLst>', glow: NONE + '<a:effectDag/>',
    solid: NONE + '<a:scene3d/><a:sp3d/>', styled: NONE + '</wps:spPr><wps:style><a:effectRef idx="2"/></wps:style><wps:spPr>',
  }
  for (const [kind, look] of Object.entries(looks)) assert.deepEqual(await after(old(), made(mark, [0, 0, 635, 1270], { looks: look })), ['0,0,635,1270'], kind)
  assert.deepEqual(await after(old(), made(mark, [0, 0, 635, 1270], { turn: ' rot="2700000"' })), ['0,0,635,1270'])
  assert.deepEqual(await after(old(), made(mark, [0, 0, 19050, 19050])), ['0,0,19050,19050'])
  // The file had a shadow, a depth or a turn that the engine may have dropped.
  for (const more of ['<v:shadow on="t"/>', '<v:shadow/>', '<o:extrusion on="t"/>']) assert.deepEqual(await after(old(more), grown), ['0,0,635,1270'], more)
  assert.deepEqual(await after(old('', 'rotation:45;mso-wrap-style:none'), grown), ['0,0,635,1270'])

  // A box that had its own gets that back, as long as nobody changed the box.
  const own = { looks: looks.line }, file = p(made('框', [0, 0, 26670, 23495], own)), [second] = await opens(file)
  const first = made(second, [5715, 5715, 4445, 4445], own)
  assert.deepEqual(await after(file, first), ['0,0,26670,23495'])
  assert.deepEqual(await after(file, made(second, [19050, 19050, 19050, 19050], own), first), ['19050,19050,19050,19050'])
  assert.deepEqual(await after(file, made(second, [5715, 5715, 4445, 4445], { ...own, text: '13' }), first), ['5715,5715,4445,4445'])
  assert.deepEqual(await after(file, made(second, [5715, 5715, 4445, 4445], { ...own, cx: 99000 }), first), ['5715,5715,4445,4445'])
  assert.deepEqual(await after(file, made(second)), [])
  // Also where the file says it without the size of the shape itself.
  const short = p(made('框', [0, 0, 1000, 0]).replace(/<a:ext [^>]*>/, '')), [third] = await opens(short.replace('<wps:bodyPr>', '<wps:bodyPr wrap="none">'))
  assert.match(third, /awdw/)
  assert.deepEqual(await after(short.replace('<wps:bodyPr>', '<wps:bodyPr wrap="none">'), made(third, [0, 0, 635, 0])), ['0,0,1000,0'])
})
