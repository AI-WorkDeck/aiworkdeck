// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import JSZip from 'jszip'
import { guardDocxExport, INVALID_DOCX } from '../../src/utils/docxSaveGuard.js'
import { stuckLink } from '../../src/utils/docxStuckLink.js'

// dev-board#3118. A link that opens with a field, straight before a note mark,
// picture or formula, cannot be saved and undoing does not help: the refusal
// names the link, so the message can say what does.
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
const PICTURE = '<w:r><w:drawing><wp:inline xmlns:wp="urn:wp"><wp:docPr id="1" name="p"/></wp:inline></w:drawing></w:r>'
const NOTE = run('<w:footnoteReference w:id="2"/>')

for (const [name, content] of [
  ['a footnote mark', NOTE.replace('"Hyperlink"/>', '"Hyperlink"/><w:vertAlign w:val="superscript"/>')],
  ['an endnote mark', NOTE.replace('"Hyperlink"/>', '"Hyperlink"/><w:b/>').replace('footnote', 'endnote')],
  ['a picture', PICTURE],
  ['a formula', '<w:r/><m:oMath><m:r><m:t>x</m:t></m:r></m:oMath>'],
  ['a tracked footnote mark', `<w:ins w:id="1" w:author="a">${NOTE.replace('"Hyperlink"/>', '"Hyperlink"/><w:b/>')}`],
]) test('a link whose field is followed by ' + name + ' is named', () => {
  const tail = content.startsWith('<w:ins') ? '</w:ins>' : ''
  assert.deepEqual(stuckLink(`<w:p>${words('另一段')}</w:p><w:p>${words('前文&amp;')}${link(begin + content + rest + tail + words('链接字'))}${words('后文')}</w:p>`),
    { paragraph: '前文&1链接字后文', link: '1链接字' })
})

test('a long paragraph is cut, a link in a header is found, and one with nothing but deleted text is still named', async () => {
  const broken = '<w:p><w:r></w:p>' // whatever makes the export unusable
  const result = await refusal(`<w:p>${words('一二三四五六七八九十'.repeat(4))}${link(begin + PICTURE + rest)}</w:p>${broken}`, 'word/header1.xml')
  assert.deepEqual(result, { success: false, code: INVALID_DOCX, message: INVALID_DOCX, retryable: false, link: { paragraph: '一二三四五六七八九十'.repeat(2) + '…', link: '1' } })
  const gone = '<w:del w:id="1" w:author="a">' + run('<w:delText>旧字</w:delText>') + '</w:del>'
  assert.deepEqual(stuckLink(`<w:p>${words('前文')}${link(begin + PICTURE + rest.replace(words('1'), '') + gone)}</w:p>`), { paragraph: '前文', link: '旧字' })
})

test('any other refusal keeps the general message', async () => {
  for (const body of [link(begin + rest + words('字')), link(begin + rest + NOTE), begin + words('字') + rest]) {
    assert.deepEqual(await refusal(`<w:p>${body}</w:p><w:p><w:r></w:p>`), { success: false, code: INVALID_DOCX, message: INVALID_DOCX, retryable: false })
  }
})

test('every language says which paragraph and link', async () => {
  const locales = new URL('../../src/locales/', import.meta.url)
  for (const locale of readdirSync(locales).filter(name => /^[a-z]{2}-[A-Z]{2}$/.test(name))) {
    const { default: messages } = await import(new URL(locale + '/editor.js', locales).href)
    for (const part of ['{paragraph}', '{link}']) assert.ok(messages.invalidDocxLink?.includes(part), locale + part)
  }
})

test('every place that shows the refusal shows the named link', () => {
  const read = file => readFileSync(new URL('../../src/' + file, import.meta.url), 'utf8')
  for (const [file, count] of [['components/LibreOfficeEditor.vue', 1], ['pages/project-overview/project-overview.vue', 2], ['utils/docxComparison.js', 1]]) {
    assert.equal(read(file).split("'editor.invalidDocxSave'").length - 1, count, file)
    assert.equal(read(file).split("'editor.invalidDocxLink'").length - 1, count, file)
  }
})
