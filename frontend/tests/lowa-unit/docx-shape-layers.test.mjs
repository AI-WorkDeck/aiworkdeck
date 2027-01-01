// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxShapeLayers.js through the relay, without an engine: what floats in front of the text and is written as
// behind it. The files are made up; what the engine makes of them is copied from real exports.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { withEngineShape } from '../../src/utils/docxEngineShape.js'
import { layersOf } from '../../src/utils/docxShapeLayers.js'
import { readZipEntryText } from '../../src/utils/docxAppProps.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const NS = 'xmlns:v="urn:schemas-microsoft-com:vml" xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006" xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"'
const p = (...runs) => `<w:p ${NS}>${runs.map(run => `<w:r>${run}</w:r>`).join('')}</w:p>`
const words = text => text && `<wps:txbx><w:txbxContent><w:p><w:r><w:t>${text}</w:t></w:r></w:p></w:txbxContent></wps:txbx>`
const FLOAT = (text, behind, { wide = 545, high = 28, name = 'Text Box 1' } = {}) => `<mc:AlternateContent><mc:Choice Requires="wps"><w:drawing><wp:anchor behindDoc="${behind}" relativeHeight="2"><wp:extent cx="${wide * 12700}" cy="${high * 12700}"/><wp:docPr id="1" name="${name}"/><a:graphic><a:graphicData><wps:wsp>${words(text)}<wps:bodyPr/></wps:wsp></a:graphicData></a:graphic></wp:anchor></w:drawing></mc:Choice><mc:Fallback><w:pict><v:rect style="position:absolute;width:1pt;height:1pt;z-index:-3"/></w:pict></mc:Fallback></mc:AlternateContent>`
const GROUP = (z, wide = 119) => `<w:pict><v:group style="position:absolute;width:${wide}pt;height:40pt;z-index:${z}"><v:rect style="position:absolute;width:9;height:9"/></v:group></w:pict>`
const body = p('<w:t>正文</w:t>')
const file = (header, text = body) => docx(text, { headers: { header1: header } })

/** Opens a file and returns what saves it: each takes what the engine writes then. */
async function open(original, opened) {
  let now
  const relay = withEngineShape({ dispose() {}, async executeCommand(action) { return action === 'load_document' ? { success: true, baselineBytes: await opened } : { success: true, bytes: now } } })
  assert.ok((await relay.executeCommand('load_document', { bytes: await original })).baselineBytes)
  return async bytes => { now = await bytes; return relay.executeCommand('export_document', { name: 'a.docx' }) }
}
const layers = async (result, part = 'header1') => {
  assert.equal(result.success, true)
  return [...(await readZipEntryText(result.bytes, `word/${part}.xml`)).matchAll(/ behindDoc="(\d)"/g)].map(m => m[1]).join('')
}
const once = async (original, opened, saved = opened) => (await open(original, opened))(saved)

test('a box in a header that opening put behind the text is saved in front of it again', async () => {
  const original = file(p(FLOAT('姓名', 0))), opened = file(p(FLOAT('姓名', 1)))
  assert.equal(await layers(await once(original, opened)), '0')
  // Its words, or its size, changed by somebody.
  assert.equal(await layers(await once(original, opened, file(p(FLOAT('张三', 1))))), '0')
  assert.equal(await layers(await once(original, opened, file(p(FLOAT('姓名', 1, { wide: 300 }))))), '0')
  // The older form an engine export is given besides is left alone.
  assert.match(await readZipEntryText((await once(original, opened)).bytes, 'word/header1.xml'), /z-index:-3/)
})

test('a picture without words is found by its size, next to a watermark that stays behind', async () => {
  const LOGO = behind => FLOAT('', behind, { wide: 125, high: 63, name: 'Logo' }), MARK = FLOAT('草稿', 1, { wide: 400, high: 200, name: 'Mark' })
  assert.equal(await layers(await once(file(p(LOGO(0), MARK)), file(p(LOGO(1), MARK)))), '01')
  // Same words, another size: the engine measures some boxes otherwise.
  assert.equal(await layers(await once(file(p(FLOAT('标题', 0, { wide: 32 }), MARK)), file(p(FLOAT('标题', 1, { wide: 21 }), MARK)))), '01')
  // Two alike in the file, one in front and one behind: left as they are.
  assert.equal(await layers(await once(file(p(LOGO(0), LOGO(1))), file(p(LOGO(1), LOGO(1))))), '11')
})

test('an old group in the body, whose size the engine writes otherwise, is put back too', async () => {
  const opened = docx(p(FLOAT('', 1, { wide: 111, high: 111, name: 'Group 1' })))
  assert.equal(await layers(await once(docx(p(GROUP(251660288))), opened), 'document'), '0')
  assert.equal(await layers(await once(docx(p(GROUP(-251660288))), opened), 'document'), '1')
  const old = await once(docx(p(GROUP(5))), docx(p(GROUP(-5))))
  assert.match(await readZipEntryText(old.bytes, 'word/document.xml'), /z-index:5"/)
})

test('what somebody sent behind the text stays there', async () => {
  const FRONT = docx(p(FLOAT('姓名', 0))), BEHIND = docx(p(FLOAT('姓名', 1)))
  assert.equal(await layers(await once(FRONT, FRONT, BEHIND), 'document'), '1')
  const save = await open(FRONT, BEHIND)
  assert.equal(await layers(await save(BEHIND), 'document'), '0')
  assert.equal(await layers(await save(FRONT), 'document'), '0')
  assert.equal(await layers(await save(BEHIND), 'document'), '1')
})

test('one that cannot be put back is kept as a copy', async () => {
  const original = file(p(FLOAT('姓名', 0))), opened = file(p(FLOAT('姓名', 1)))
  const result = await once(original, opened, file('<!-- a -->' + p(FLOAT('姓名', 1))))
  assert.deepEqual([result.success, result.code], [false, 'DOCX_INVALID_XML'])
  assert.ok(result.copy?.length > 1000)
  // Deleted by somebody: nothing to keep it back for.
  assert.equal((await once(original, opened, file(body))).success, true)
})

test('a file with nothing that floats in front passes as the same bytes', async () => {
  for (const x of [file(body), file(p(FLOAT('底图', 1)))]) {
    const bytes = await x, result = await once(bytes, bytes)
    assert.equal(result.bytes, bytes)
  }
})

const LOGO = (behind, more) => FLOAT('', behind, { wide: 125, high: 63, name: 'Logo', ...more })

test('what somebody puts behind the text themselves stays there, however much it is like one that opening put there', async () => {
  const original = file(p(FLOAT('抬头', 0))), opened = file(p(FLOAT('抬头', 1)))
  const save = await open(original, opened)
  assert.equal(await layers(await save(file(body))), '', 'deleted')
  assert.equal(await layers(await save(opened)), '1', 'deleted, and put in again behind the text')
  assert.equal(await layers(await once(original, opened, file(p(FLOAT('抬头', 0), FLOAT('抬头', 1))))), '01', 'a copy sent behind')
  const mark = LOGO(1, { wide: 500, high: 700 })
  assert.equal(await layers(await once(file(p(LOGO(0))), file(p(LOGO(1))), file(p(LOGO(1), mark)))), '01', 'a watermark of the same name')
  const two = (a, b, words) => file(p(FLOAT('甲', a, { name: 'A' }), FLOAT(words, b, { name: 'B' })))
  assert.equal(await layers(await once(two(0, 1, '乙'), two(1, 1, '乙'), two(1, 1, '甲'))), '01', 'given the words of the other')
})

const REF = (part, type = 'default') => `<w:${part.slice(0, 6)}Reference w:type="${type}" r:id="${part}"/>`
const SECTION = (...refs) => `<w:p><w:pPr><w:sectPr>${refs.join('')}<w:pgSz w:w="11906" w:h="16838"/></w:sectPr></w:pPr></w:p>`
const parts = async (result, ...names) => (await Promise.all(names.map(name => layers(result, name)))).join(' ')

test('headers are compared with those of their own section', async () => {
  // The engine numbers the parts anew: the sections tell which is which.
  const text = (a, b) => body + SECTION(REF(a)) + body + SECTION(REF(b))
  const original = docx(text('header1', 'header2'), { headers: { header1: p(LOGO(0)), header2: p(LOGO(1)) } })
  const opened = docx(text('header2', 'header1'), { headers: { header2: p(LOGO(1)), header1: p(LOGO(1)) } })
  assert.equal(await parts(await once(original, opened), 'header2', 'header1'), '0 1')
  // A watermark of another section does not keep a group, which comes out another size, from being put back.
  const MARK = FLOAT('机密', 1, { wide: 400, high: 200, name: 'WM' }), one = text('header1', 'header2')
  const grouped = docx(one, { headers: { header1: p(GROUP(251660288)), header2: p(MARK) } }), exported = docx(one, { headers: { header1: p(FLOAT('', 1, { wide: 111, high: 111, name: 'Group 1' })), header2: p(MARK) } })
  assert.equal(await parts(await once(grouped, exported), 'header1', 'header2'), '0 1')
  // The same picture put behind the text in the second section by somebody.
  const files = (...logos) => docx(one, { headers: { header1: p(...logos.slice(0, 1)), header2: p('<w:t>二</w:t>', ...logos.slice(1)) } })
  assert.equal(await parts(await once(files(LOGO(0)), files(LOGO(1)), files(LOGO(1), LOGO(1))), 'header1', 'header2'), '0 1')
  // The engine writes the usual header again for the even pages, where the file has an empty one.
  const even = (x, more = {}) => docx(body + SECTION(REF('header1'), REF('header2', 'even')), { headers: { header1: p(LOGO(x)), header2: body, ...more } })
  assert.equal(await parts(await once(even(0), even(1, { header2: p(LOGO(1)) })), 'header1', 'header2'), '0 0')
  // A section without a header of its own has the one before; that of a section added later is found all the same.
  const added = docx(body + SECTION(REF('header1')) + body + SECTION() + body + SECTION(), { headers: { header1: p(LOGO(1)) } })
  const alone = behind => docx(body + SECTION(REF('header1')) + body + SECTION(), { headers: { header1: p(LOGO(behind)) } })
  assert.equal(await layers(await once(alone(0), alone(1), added)), '0')
})

test('comments and CDATA in a part hide nothing that floats from the comparison', async () => {
  const opened = file(p(FLOAT('姓名', 1)))
  assert.equal(await layers(await once(file('<!-- a -->' + p(FLOAT('姓名', 0))), opened)), '0')
  const result = await once(file(p(FLOAT('姓名', 0))), opened, file(p('<w:t><![CDATA[x]]></w:t>', FLOAT('姓名', 1))))
  assert.deepEqual([result.success, result.code, result.reason], [false, 'DOCX_INVALID_XML', undefined])
  assert.ok(result.copy?.length > 1000)
  // What is only in a comment does not float.
  assert.equal((await once(file(p(FLOAT('姓名', 0))), file(`<!--${FLOAT('姓名', 1)}-->` + p(FLOAT('姓名', 0))))).success, true)
})

test('the time to read a part grows with its length', () => {
  const time = text => { const from = performance.now(); layersOf(text); return performance.now() - from }
  for (const [name, make] of Object.entries({
    'forms left open': n => '<wp:anchor>' + '<mc:Fallback>'.repeat(n) + '</wp:anchor>',
    'tags left open': n => '<wp:anchor '.repeat(n), 'words': n => '<wp:anchor>' + '<w:t>a b</w:t>'.repeat(n),
    'anchors left open': n => '<wp:anchor>'.repeat(n), 'text left open': n => '<w:t '.repeat(n),
  })) assert.ok(time(make(200000)) < 5000, name)
})
