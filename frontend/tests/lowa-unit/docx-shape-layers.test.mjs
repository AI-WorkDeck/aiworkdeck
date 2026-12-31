// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxShapeLayers.js through the relay, without an engine: what floats in front of the text and is written as
// behind it. The files are made up; what the engine makes of them is copied from real exports.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { withEngineShape } from '../../src/utils/docxEngineShape.js'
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
