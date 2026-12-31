// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxShapeLook.js through the relay, without an engine: text boxes that end up under a picture, gradients turned
// round and WordArt made plain text. The files are made up; what the engine makes of them is copied from real exports.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { withEngineShape } from '../../src/utils/docxEngineShape.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const NS = 'xmlns:v="urn:schemas-microsoft-com:vml" xmlns:o="urn:schemas-microsoft-com:office:office" xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006" xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape" xmlns:wpg="http://schemas.microsoft.com/office/word/2010/wordprocessingGroup"'
const p = (...runs) => `<w:p ${NS}>${runs.map(run => `<w:r>${run}</w:r>`).join('')}</w:p>`
const t = text => `<w:t xml:space="preserve">${text}</w:t>`
const words = text => `<w:txbxContent><w:p><w:r>${t(text)}</w:r></w:p></w:txbxContent>`

const PICTURE = '<w:drawing><wp:inline><wp:extent cx="600000" cy="600000"/><a:graphic><a:graphicData><pic:pic><pic:spPr/></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing>'
/** A label drawn over a picture, as older Word files hold it. */
const LABEL = (text, z = 251658240) => `<w:pict><v:group style="position:absolute;width:200pt;height:40pt;z-index:${z}"><v:shape style="position:absolute;width:200;height:40"><v:textbox>${words(text)}</v:textbox></v:shape></v:group></w:pict>`
/** The same as the engine writes it. */
const SAVED_LABEL = (text, behind = 1) => `<mc:AlternateContent><mc:Choice Requires="wpg"><w:drawing><wp:anchor behindDoc="${behind}" relativeHeight="2"><a:graphic><a:graphicData><wpg:wgp><wps:wsp><wps:spPr/><wps:txbx>${words(text)}</wps:txbx><wps:bodyPr/></wps:wsp></wpg:wgp></a:graphicData></a:graphic></wp:anchor></w:drawing></mc:Choice><mc:Fallback><w:pict><v:group style="position:absolute"><v:rect><v:textbox>${words(text)}</v:textbox></v:rect></v:group></w:pict></mc:Fallback></mc:AlternateContent>`
const BAND = (angle, text = '') => `<w:pict><v:shape style="position:absolute;width:400pt;height:30pt;z-index:3" fillcolor="#6c3"><v:fill color2="white" angle="${angle}" focus="100%" type="gradient"/><v:textbox>${words(text)}</v:textbox></v:shape></w:pict>`
const SAVED_BAND = (degrees, text = '', to = 'ffffff') => `<mc:AlternateContent><mc:Choice Requires="wps"><w:drawing><wp:anchor behindDoc="1" relativeHeight="3"><a:graphic><a:graphicData><wps:wsp><wps:cNvSpPr txBox="1"/><wps:spPr><a:gradFill rotWithShape="0"><a:gsLst><a:gs pos="0"><a:srgbClr val="66cc33"/></a:gs><a:gs pos="100000"><a:srgbClr val="${to}"/></a:gs></a:gsLst><a:lin ang="${degrees * 60000}"/></a:gradFill></wps:spPr><wps:txbx>${words(text)}</wps:txbx><wps:bodyPr/></wps:wsp></a:graphicData></a:graphic></wp:anchor></w:drawing></mc:Choice></mc:AlternateContent>`
const ART = text => `<w:pict><v:shape style="position:absolute;width:200pt;height:50pt"><v:textpath on="t" fitshape="t" string="${text}"/></v:shape></w:pict>`
const DRAWN_ART = (text, warp) => `<w:drawing><wp:anchor behindDoc="0" relativeHeight="4"><a:graphic><a:graphicData><wps:wsp><wps:spPr/><wps:txbx>${words(text)}</wps:txbx><wps:bodyPr>${warp ? `<a:prstTxWarp prst="${warp}"/>` : ''}</wps:bodyPr></wps:wsp></a:graphicData></a:graphic></wp:anchor></w:drawing>`

/** Opens `file`, which the engine writes as `opened` before anyone edits it, and saves what it then writes as `saved`. */
async function save(file, opened, saved = opened, { baseline = true } = {}) {
  const parts = async x => typeof x === 'string' ? docx(x) : docx(x.body, { headers: { header1: x.header } })
  const relay = withEngineShape({ dispose() {}, async executeCommand(action) {
    if (action === 'load_document') return { success: true, ...(baseline && { baselineBytes: await parts(opened) }) }
    return { success: true, bytes: await parts(saved) }
  } })
  const open = await relay.executeCommand('load_document', { bytes: await parts(file) })
  assert.equal(open.success, true)
  assert.equal(!!open.baselineBytes, baseline)
  return relay.executeCommand('export_document', { name: 'a.docx' })
}
const kept = result => { assert.deepEqual([result.success, result.code, result.retryable], [false, 'DOCX_INVALID_XML', false]); assert.ok(result.copy?.length > 1000) }
const saved = result => { assert.equal(result.success, true); assert.ok(result.bytes.length > 1000) }

test('a label that opening put under the picture is kept as a copy', async () => {
  const file = p(LABEL('选择文件'), PICTURE), opened = p(SAVED_LABEL('选择文件'), PICTURE)
  kept(await save(file, opened))
  kept(await save(file, opened, opened + p(t('加一段'))))
  kept(await save(file, opened, p(SAVED_LABEL('选好文件'), PICTURE)))
})

test('a label that stays where it was saves', async () => {
  saved(await save(p(LABEL('选择文件'), PICTURE), p(SAVED_LABEL('选择文件', 0), PICTURE)))
  saved(await save(p(LABEL('选择文件', -5), PICTURE), p(SAVED_LABEL('选择文件'), PICTURE)))
  saved(await save(p(LABEL('选择文件')), p(SAVED_LABEL('选择文件'))))
  saved(await save(p(LABEL(''), PICTURE), p(SAVED_LABEL(''), PICTURE)))
})

test('what somebody did to a label is theirs', async () => {
  const file = p(LABEL('选择文件'), PICTURE), opened = p(SAVED_LABEL('选择文件'), PICTURE)
  saved(await save(file, opened, p(SAVED_LABEL('选择文件', 0), PICTURE)))
  saved(await save(file, opened, p(PICTURE)))
  saved(await save(file, opened, p(SAVED_LABEL('选择文件'))))
  saved(await save(file, p(SAVED_LABEL('选择文件', 0), PICTURE), opened))
})

test('a gradient that opening turned round is kept as a copy, in a header and without words too', async () => {
  kept(await save(p(BAND(-90, '标题')), p(SAVED_BAND(180, '标题'))))
  kept(await save({ header: p(BAND(-90)) + p(t('公司')), body: p(t('一')) }, { header: p(SAVED_BAND(180)) + p(t('公司')), body: p(t('一')) }))
})

test('a gradient that runs as before, or that somebody changed, saves', async () => {
  saved(await save(p(BAND(-90, '标题')), p(SAVED_BAND(0, '标题'))))
  saved(await save(p(BAND(90, '标题')), p(SAVED_BAND(0, '标题'))))
  saved(await save(p(BAND(-90, '标题')), p(SAVED_BAND(180, '标题')), p(SAVED_BAND(0, '标题'))))
  saved(await save(p(BAND(-90, '标题')), p(SAVED_BAND(180, '标题')), p(SAVED_BAND(180, '标题', 'ff0000'))))
  saved(await save(p(BAND(90, '标题')), p(SAVED_BAND(0, '标题')), p(SAVED_BAND(180, '标题'))))
})

test('WordArt that opening made plain text is kept as a copy', async () => {
  for (const file of [p(ART('Annual &amp; Report&#xA;')), p(DRAWN_ART('Annual &amp; Report', 'textArchUp'))]) {
    const opened = p(DRAWN_ART('Annual &amp; Report'))
    kept(await save(file, opened))
    kept(await save(file, opened, opened + p(t('加一段'))))
    kept(await save(file, opened, p(DRAWN_ART('Annual Report'))))
    kept(await save(file, p(DRAWN_ART('Annual &amp; Report', 'textNoShape'))))
    kept(await save(file, p(DRAWN_ART(''))))
    saved(await save(file, opened, p(t('字'))))
  }
})

test('WordArt that is still WordArt, or a watermark in a header no page shows, saves', async () => {
  saved(await save(p(ART('草稿')), p(ART('草稿'))))
  saved(await save(p(ART('草稿')), p(DRAWN_ART('草稿', 'textInflateTop'))))
  saved(await save(p(ART('草稿')), p(ART('草稿')), p(t('水印删了'))))
  saved(await save(p(DRAWN_ART('正文', 'textNoShape')), p(DRAWN_ART('正文'))))
  saved(await save({ header: p(ART('草稿')), body: p(t('一')) }, p(t('一'))))
  kept(await save({ header: p(ART('草稿')), body: p(t('一')) }, { header: p(DRAWN_ART('草稿')), body: p(t('一')) }))
})

test('without an export from opening nothing is judged, and an ordinary file passes as the same object', async () => {
  saved(await save(p(LABEL('选择文件'), PICTURE), p(SAVED_LABEL('选择文件'), PICTURE), undefined, { baseline: false }))
  const bytes = await docx(p(t('一'))), relay = withEngineShape({ dispose() {}, async executeCommand(action, params) { return action === 'load_document' ? { success: true, same: params.bytes === bytes, baselineBytes: bytes } : { success: true, bytes } } })
  assert.equal((await relay.executeCommand('load_document', { bytes })).same, true)
  assert.equal((await relay.executeCommand('export_document')).bytes, bytes)
})

test('comparing keeps what is known of the open file, and the next file starts afresh', async () => {
  const file = await docx(p(LABEL('选择文件'), PICTURE)), opened = await docx(p(SAVED_LABEL('选择文件'), PICTURE)), other = await docx(p(t('一')))
  let first = true
  const relay = withEngineShape({ dispose() {}, async executeCommand(action) {
    if (action === 'load_document') { const baselineBytes = first ? opened : other; first = false; return { success: true, baselineBytes } }
    return action === 'export_document' ? { success: true, bytes: opened } : { success: true }
  } })
  await relay.executeCommand('load_document', { bytes: file })
  await relay.executeCommand('compare_document', { baseBytes: other })
  kept(await relay.executeCommand('export_document'))
  await relay.executeCommand('load_document', { bytes: other })
  saved(await relay.executeCommand('export_document'))
})
