// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { guardDocxExport, INVALID_DOCX } from '../../src/utils/docxSaveGuard.js'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const document = `<w:document xmlns:w="${W}"><w:body><w:p/></w:body></w:document>`
async function exported(parts = {}, extraTypes = '') {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>' + extraTypes + '</Types>')
  zip.file('word/document.xml', document)
  for (const [name, value] of Object.entries(parts)) zip.file(name, value)
  return { success: true, bytes: await zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' }), editGen: 7 }
}

// dev-board#3118. Shapes copied from real r17 exports: a field that opens a
// hyperlink is finished only after the run that follows it, so that run's text
// sits in the field code (invisible) and the field takes the run's format.
const BLUE = '<w:rPr><w:rStyle w:val="ListLabel1"/></w:rPr>', BOLD = '<w:rPr><w:b/></w:rPr>'
const run = (content, format = BLUE) => `<w:r>${format}${content}</w:r>`
const words = (text, format) => run(`<w:t>${text}</w:t>`, format)
const cut = (text, format) => run(`<w:delText>${text}</w:delText>`, format)
const opens = format => run('<w:fldChar w:fldCharType="begin"></w:fldChar>', format)
const rest = (format, kind = 'PAGE', del = false) => run(`<w:${del ? 'delInstrText' : 'instrText'} xml:space="preserve"> ${kind} </w:${del ? 'delInstrText' : 'instrText'}>`, format) +
  run('<w:fldChar w:fldCharType="separate"/>', format) + (del ? cut : words)('1', format) + run('<w:fldChar w:fldCharType="end"/>', format)
const change = (kind, id, author = '甲') => `<w:${kind} w:id="${id}" w:author="${author}" w:date="2026-01-01T00:00:00Z">`
const link = inner => `<w:hyperlink r:id="rId2">${inner}</w:hyperlink>`
const body = inner => `<w:document xmlns:w="${W}" xmlns:r="urn:r"><w:body><w:p>${words('前文', '')}${inner}${words('后文', '')}</w:p></w:body></w:document>`
const mark = '<w:bookmarkStart w:id="0" w:name="bb"/>'
const image = run('<w:drawing/>')
const savedText = async (inner, part = 'word/document.xml', wrap = body) => {
  const result = await guardDocxExport(await exported({ [part]: wrap(inner) }))
  return result.success ? (await JSZip.loadAsync(result.bytes)).file(part).async('string') : result.code
}

for (const [name, broken, fixed] of [
  ['text', opens() + words('链接里的字') + rest(), opens() + rest() + words('链接里的字')],
  ['any field kind', opens() + words('链接里的字') + rest(BLUE, 'REF _Ref1 \\h'), opens() + rest(BLUE, 'REF _Ref1 \\h') + words('链接里的字')],
  ['formats stay where they were', opens(BOLD) + words('字') + rest() + words('尾'), opens(BOLD) + rest(BOLD) + words('字') + words('尾')],
  ['a tracked format change', opens(BOLD) + words('字', BLUE.replace('</w:rPr>', '<w:rPrChange w:id="3" w:author="甲"><w:rPr><w:b/></w:rPr></w:rPrChange></w:rPr>')) + rest(),
    opens(BOLD) + rest(BOLD) + words('字', BLUE.replace('</w:rPr>', '<w:rPrChange w:id="3" w:author="甲"><w:rPr><w:b/></w:rPr></w:rPrChange></w:rPr>'))],
  ['tab', opens() + run('<w:tab/>') + rest() + words('乙'), opens() + rest() + run('<w:tab/>') + words('乙')],
  ['hyphen and symbol', opens() + run('<w:noBreakHyphen/><w:t>乙</w:t><w:sym w:font="Wingdings" w:char="f0fc"/>') + rest(), opens() + rest() + run('<w:noBreakHyphen/><w:t>乙</w:t><w:sym w:font="Wingdings" w:char="f0fc"/>')],
  ['bookmark between', opens() + mark + words('字') + rest(), opens() + rest() + mark + words('字')],
  ['bookmark before the field', mark + opens() + words('字') + rest(), mark + opens() + rest() + words('字')],
  ['two fields', opens() + opens() + rest() + rest(BLUE, 'NUMPAGES').replace(opens(), '') + words('字'), opens() + rest() + opens() + rest(BLUE, 'NUMPAGES') + words('字')],
  ['inserted field, plain text', change('ins', 0) + opens() + words('字') + rest(), change('ins', 0) + opens() + rest() + '</w:ins>' + words('字')],
  ['deleted field, plain text', change('del', 0) + opens() + words('字') + rest() + words('尾', BOLD), change('del', 0) + opens() + rest(BLUE, 'PAGE', true) + '</w:del>' + words('字') + words('尾', BOLD)],
  ['plain field, inserted text', opens() + change('ins', 0) + words('字') + rest() + '</w:ins>' + words('尾'), opens() + rest() + change('ins', 0) + words('字') + '</w:ins>' + words('尾')],
  ['plain field, deleted text', opens() + change('del', 0) + cut('字') + rest(BLUE, 'PAGE', true) + '</w:del>', opens() + rest() + change('del', 0) + cut('字') + '</w:del>'],
  ['all inserted', change('ins', 0) + opens() + change('ins', 1) + words('字') + rest() + '</w:ins>', change('ins', 0) + opens() + rest() + '</w:ins>' + change('ins', 1) + words('字') + '</w:ins>'],
  ['deleted field, text inserted by another', change('del', 0) + opens() + change('ins', 1, '乙') + words('字') + rest() + '</w:ins>', change('del', 0) + opens() + rest(BLUE, 'PAGE', true) + '</w:del>' + change('ins', 1, '乙') + words('字') + '</w:ins>'],
  ['only an inserted field', change('ins', 0) + opens() + rest(''), change('ins', 0) + opens() + rest() + '</w:ins>'],
  ['two deleted fields', change('del', 0) + opens() + change('del', 1) + opens() + rest(BLUE, 'PAGE', true) + rest(BLUE, 'NUMPAGES', true) + '</w:del>', change('del', 0) + opens() + rest(BLUE, 'PAGE', true) + '</w:del>' + change('del', 1) + opens() + rest(BLUE, 'NUMPAGES', true) + '</w:del>'],
]) test('a field that opens a link gives back the words after it: ' + name, async () => {
  assert.equal(await savedText(link(broken)), body(link(fixed)))
  const good = await exported({ 'word/document.xml': body(link(fixed)) })
  assert.equal(await guardDocxExport(good), good, 'the repaired shape is healthy and never rewritten')
})

test('every link in every text part is repaired, not only the first in the body', async () => {
  const broken = link(opens() + words('字') + rest()), fixed = link(opens() + rest() + words('字'))
  assert.equal(await savedText(broken + words('中') + broken), body(fixed + words('中') + fixed))
  for (const [part, root, item] of [['header1.xml', 'hdr', ''], ['footer2.xml', 'ftr', ''], ['footnotes.xml', 'footnotes', 'footnote'], ['endnotes.xml', 'endnotes', 'endnote']]) {
    const wrap = inner => `<w:${root} xmlns:w="${W}" xmlns:r="urn:r">${item && `<w:${item} w:id="2">`}<w:p>${inner}</w:p>${item && `</w:${item}>`}</w:${root}>`
    assert.equal(await savedText(broken, 'word/' + part, wrap), wrap(fixed), part)
  }
})

test('words in a field code are never saved when the repair is not certain', async () => {
  const w = words('字')
  for (const [name, inner] of [
    ['outside a link', opens() + w + rest()],
    ['after the instruction', run('<w:fldChar w:fldCharType="begin"/>') + run('<w:instrText> PAGE </w:instrText>') + w + run('<w:fldChar w:fldCharType="separate"/>') + words('1') + run('<w:fldChar w:fldCharType="end"/>')],
    ['an image', link(opens() + image + rest())],
    ['a comment mark', link(opens() + run('<w:commentReference w:id="0"/>') + rest())],
    ['a footnote mark', link(opens() + run('<w:footnoteReference w:id="2"/>') + rest())],
    ['the field parts disagree on format', link(opens() + w + rest().replace(BLUE, BOLD))],
    ['the field never ends', link(opens() + w + run('<w:instrText> PAGE </w:instrText>'))],
    ['deleted twice by different people', link(change('del', 0) + opens() + change('del', 1, '乙') + cut('字') + rest(BLUE, 'PAGE', true) + '</w:del>')],
    ['the next link is swallowed', link(opens() + w + rest() + link(opens() + rest())) + words('二')],
  ]) {
    assert.equal(await savedText(inner), INVALID_DOCX, name)
    const logs = [], input = await exported({ 'word/document.xml': body(inner) })
    assert.equal((await guardDocxExport(input, { baseline: null, log: m => logs.push(m) })).code, INVALID_DOCX, name + ', whatever the opened file was')
  }
})

test('healthy fields are left alone: nested, across paragraphs, tabs in the code, unfinished in another note', async () => {
  const nested = run('<w:fldChar w:fldCharType="begin"/>') + run('<w:instrText> IF </w:instrText>') + opens() + rest() + run('<w:instrText> = 1 "a"</w:instrText><w:tab/><w:instrText>"b"</w:instrText>') + run('<w:fldChar w:fldCharType="separate"/>') + words('a') + run('<w:fldChar w:fldCharType="end"/>')
  const across = opens() + run('<w:instrText> TOC </w:instrText>') + run('<w:fldChar w:fldCharType="separate"/>') + words('一') + '</w:p><w:p>' + link(words('二') + run('<w:tab/>') + opens() + rest()) + run('<w:fldChar w:fldCharType="end"/>')
  const notes = `<w:footnotes xmlns:w="${W}"><w:footnote w:id="1"><w:p>${opens()}</w:p></w:footnote><w:footnote w:id="2"><w:p>${words('注')}</w:p></w:footnote></w:footnotes>`
  const input = await exported({ 'word/document.xml': body(nested + across + link(opens() + rest() + words('字'))), 'word/footnotes.xml': notes })
  assert.equal(await guardDocxExport(input), input)
})
