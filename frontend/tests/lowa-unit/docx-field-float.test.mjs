// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { guardDocxExport, INVALID_DOCX } from '../../src/utils/docxSaveGuard.js'

// dev-board#3118: a link opened by a field and followed by something the repair must not
// move. Floating pictures can be put right; what Writer writes again is refused by name.
const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const run = content => `<w:r><w:rPr><w:rStyle w:val="Hyperlink"/></w:rPr>${content}</w:r>`
const words = text => run(`<w:t>${text}</w:t>`)
const begin = run('<w:fldChar w:fldCharType="begin"></w:fldChar>')
const rest = run('<w:instrText xml:space="preserve"> PAGE </w:instrText>') + run('<w:fldChar w:fldCharType="separate"/>') + words('1') + run('<w:fldChar w:fldCharType="end"/>')
const link = inner => `<w:hyperlink r:id="rId2">${inner}</w:hyperlink>`
const refusal = async (body, name = 'word/document.xml') => {
  const zip = new JSZip(), xml = `<w:document xmlns:w="${W}" xmlns:r="urn:r" xmlns:m="http://schemas.openxmlformats.org/officeDocument/2006/math"><w:body>${body}</w:body></w:document>`
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  zip.file('word/document.xml', `<w:document xmlns:w="${W}"><w:body><w:p/></w:body></w:document>`)
  zip.file(name, xml)
  return guardDocxExport({ success: true, bytes: await zip.generateAsync({ type: 'uint8array' }) }, { log() {} })
}
const DRAWING = kind => `<w:r><w:drawing><wp:${kind} xmlns:wp="urn:wp"><wp:docPr id="1" name="p"/></wp:${kind}></w:drawing></w:r>`, PICTURE = DRAWING('inline'), FLOAT = DRAWING('anchor')
const NOTE = run('<w:footnoteReference w:id="2"/>'), refused = { success: false, code: INVALID_DOCX, message: INVALID_DOCX, retryable: false }

for (const [name, content] of [
  ['a footnote mark', NOTE.replace('"Hyperlink"/>', '"Hyperlink"/><w:vertAlign w:val="superscript"/>')],
  ['an endnote mark', NOTE.replace('"Hyperlink"/>', '"Hyperlink"/><w:b/>').replace('footnote', 'endnote')],
  ['a picture', PICTURE],
  ['a formula', '<w:r/><m:oMath><m:r><m:t>x</m:t></m:r></m:oMath>'],
  ['a tracked footnote mark', `<w:ins w:id="1" w:author="a">${NOTE.replace('"Hyperlink"/>', '"Hyperlink"/><w:b/>')}`],
]) test('the refusal names the link whose field is followed by ' + name, async () => {
  const tail = content.startsWith('<w:ins') ? '</w:ins>' : ''
  assert.deepEqual(await refusal(`<w:p>${words('另一段')}</w:p><w:p>${words('前文&amp;')}${link(begin + content + rest + tail + words('链接字'))}${words('后文')}</w:p>`),
    { ...refused, link: { paragraph: '前文&1链接字后文', link: '1链接字' } })
})

test('a long paragraph is cut, and a link elsewhere is found', async () => {
  const result = await refusal(`<w:p>${words('一二三四五六七八九十'.repeat(4))}${link(begin + PICTURE + rest)}</w:p>`, 'word/header1.xml')
  assert.deepEqual(result.link, { paragraph: '一二三四五六七八九十'.repeat(2) + '…', link: '1' })
})

test('a field written around floating pictures or shapes is finished before them', async () => {
  const shape = FLOAT.replace('<w:drawing>', '<mc:AlternateContent xmlns:mc="urn:mc"><mc:Choice Requires="wps"><w:drawing>').replace('</w:drawing>', '</w:drawing></mc:Choice><mc:Fallback><w:pict/></mc:Fallback></mc:AlternateContent>')
  const plain = rest.replaceAll('<w:rStyle w:val="Hyperlink"/>', '') // Writer gives the field the format of what follows; BEGIN has its own
  for (const [floats, written] of [[FLOAT, rest], [FLOAT, plain], [FLOAT + FLOAT.replace('"1"', '"2"'), rest], [shape, rest]]) {
    const result = await refusal(`<w:p>${link(begin + floats + written + words('字'))}</w:p>`)
    assert.equal(result.success, true)
    const saved = await (await JSZip.loadAsync(result.bytes)).file('word/document.xml').async('string')
    assert.ok(saved.includes(link(begin + rest + floats + words('字'))), saved)
  }
  const tracked = await refusal(`<w:p>${link('<w:ins w:id="1" w:author="a">' + begin + FLOAT + rest + '</w:ins>' + words('字'))}</w:p>`)
  assert.equal(tracked.code, INVALID_DOCX)
  // The note is written more than once here too.
  assert.deepEqual(await refusal(`<w:p>${link(begin + FLOAT + rest + NOTE + words('字'))}</w:p>`), { ...refused, link: { paragraph: '1字', link: '1字' } })
  // A text box takes part of the field inside itself.
  assert.deepEqual(await refusal(`<w:p>${link(begin + FLOAT.replace('</wp:anchor>', '<w:txbxContent><w:p>' + rest + '</w:p></w:txbxContent></wp:anchor>') + words('字'))}</w:p>`), refused)
})

test('any other refusal keeps the general message', async () => {
  assert.deepEqual(await refusal(`<w:p>${begin}${words('字')}${rest}</w:p>`), refused)
  assert.deepEqual(await refusal(`<w:p>${link(begin + run('<w:object/>') + rest)}</w:p>`), refused)
})
