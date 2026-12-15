// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 存盘只写回原文件写过的缺省、占位字体写成空名（dev-board#2375）：styles.xml 改写与 ZIP 部件改写的纯函数。
import test from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { loadWorkerFunctions } from './_workerFns.mjs'

const { dropDocDefaultFonts, zipRewrite, statedDefaults, pruneUnstatedDefaults } = loadWorkerFunctions([
  'dropDocDefaultFonts', 'crc32Bytes', 'zipRewrite', 'xmlChildAttrs', 'xmlInner', 'defaultParaStyleBlock', 'statedDefaults',
  'pruneProps', 'mergeAttrs', 'pruneWrapped', 'pruneUnstatedDefaults'])

const STYLES = '<w:styles><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:eastAsia="OpenSymbol" w:cs="OpenSymbol"/><w:sz w:val="21"/></w:rPr></w:rPrDefault></w:docDefaults>'
  + '<w:style w:type="character" w:default="1" w:styleId="DefaultParagraphFont"><w:rPr><w:rFonts w:eastAsia="OpenSymbol"/></w:rPr></w:style>'
  + '<w:style w:type="paragraph" w:styleId="Normal" w:default="1"><w:pPr><w:widowControl/></w:pPr><w:rPr><w:rFonts w:ascii="Calibri" w:eastAsia="OpenSymbol" w:cs="OpenSymbol"/></w:rPr></w:style>'
  + '<w:style w:styleId="Heading"><w:rPr><w:rFonts w:ascii="Liberation Sans" w:eastAsia="OpenSymbol" w:cs="OpenSymbol"/></w:rPr></w:style></w:styles>'

test('docDefaults and the default paragraph style get empty names for the stand-ins; other styles keep theirs', () => {
  const out = dropDocDefaultFonts(STYLES, { eastAsia: 'OpenSymbol', cs: 'OpenSymbol' })
  assert.ok(out.includes('<w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:eastAsia="" w:cs=""/>'))
  assert.ok(out.includes('<w:rFonts w:ascii="Calibri" w:eastAsia="" w:cs=""/></w:rPr></w:style>'))
  assert.ok(out.includes('<w:rFonts w:eastAsia="OpenSymbol"/>'))
  assert.ok(out.includes('<w:rFonts w:ascii="Liberation Sans" w:eastAsia="OpenSymbol" w:cs="OpenSymbol"/>'))
})

// 引擎导出的样子：docDefaults 与 Normal 都写满
const EXPORTED = '<w:styles><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Aptos" w:hAnsi="Aptos" w:eastAsia="DengXian" w:cs=""/><w:kern w:val="2"/><w:sz w:val="24"/><w:szCs w:val="24"/><w:lang w:val="en-US" w:eastAsia="zh-CN" w:bidi="hi-IN"/></w:rPr></w:rPrDefault>'
  + '<w:pPrDefault><w:pPr><w:widowControl/><w:suppressAutoHyphens w:val="true"/><w:spacing w:lineRule="auto" w:line="278"/></w:pPr></w:pPrDefault></w:docDefaults>'
  + '<w:style w:type="paragraph" w:styleId="Normal" w:default="1"><w:name w:val="Normal"/><w:qFormat/><w:pPr><w:widowControl/><w:bidi w:val="0"/><w:spacing w:lineRule="auto" w:line="278" w:before="0" w:after="160"/><w:jc w:val="start"/></w:pPr>'
  + '<w:rPr><w:rFonts w:ascii="Aptos" w:hAnsi="Aptos" w:eastAsia="DengXian" w:cs=""/><w:color w:val="auto"/><w:kern w:val="2"/><w:sz w:val="24"/><w:szCs w:val="24"/><w:lang w:val="en-US" w:eastAsia="zh-CN" w:bidi="hi-IN"/></w:rPr></w:style>'
  + '<w:style w:type="paragraph" w:styleId="Heading"><w:rPr><w:sz w:val="28"/></w:rPr></w:style></w:styles>'

test('a file without a styles part keeps no defaults at all; other styles are untouched', () => {
  const out = pruneUnstatedDefaults(EXPORTED, statedDefaults(null))
  assert.ok(!out.includes('docDefaults'))
  assert.ok(out.includes('<w:pPr><w:bidi w:val="0"/><w:jc w:val="start"/></w:pPr><w:rPr></w:rPr></w:style>'))
  assert.ok(out.includes('<w:style w:type="paragraph" w:styleId="Heading"><w:rPr><w:sz w:val="28"/></w:rPr></w:style>'))
})

test('only what the original stated survives, counted from docDefaults or Normal', () => {
  const original = '<w:styles><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri"/><w:sz w:val="22"/></w:rPr></w:rPrDefault></w:docDefaults>'
    + '<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:pPr><w:spacing w:after="0"/></w:pPr></w:style></w:styles>'
  const out = pruneUnstatedDefaults(EXPORTED, statedDefaults(original))
  assert.ok(out.includes('<w:rPrDefault><w:rPr><w:rFonts w:ascii="Aptos" w:hAnsi="Aptos"/><w:sz w:val="24"/></w:rPr></w:rPrDefault>'))
  assert.ok(!out.includes('pPrDefault'), 'the original had no pPrDefault')
  assert.ok(out.includes('<w:pPr><w:bidi w:val="0"/><w:spacing w:after="160"/><w:jc w:val="start"/></w:pPr>'))
  assert.ok(out.includes('<w:rPr><w:rFonts w:ascii="Aptos" w:hAnsi="Aptos"/><w:sz w:val="24"/></w:rPr></w:style>'))
})

test('a fully stated original is left exactly as exported', () => {
  const full = EXPORTED.replace('<w:style w:type="paragraph" w:styleId="Heading"><w:rPr><w:sz w:val="28"/></w:rPr></w:style>', '')
  assert.equal(pruneUnstatedDefaults(EXPORTED, statedDefaults(full)), EXPORTED)
  const empty = statedDefaults('<w:styles><w:docDefaults/></w:styles>')
  assert.equal(empty.docDefaults, true); assert.equal(empty.rPr, null); assert.equal(empty.pPr, null)
  assert.ok(!pruneUnstatedDefaults(EXPORTED, empty).includes('rPrDefault'))
})

test('zipRewrite replaces and removes parts and keeps the others byte for byte', async () => {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types/>')
  zip.file('word/document.xml', '<w:document>' + '正文'.repeat(500) + '</w:document>')
  zip.file('word/styles.xml', STYLES)
  zip.file('word/theme/theme1.xml', '<a:theme/>')
  zip.file('word/media/image1.png', new Uint8Array([137, 80, 78, 71, 1, 2, 3]))
  const src = new Uint8Array(await zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' }))
  const next = Buffer.from(dropDocDefaultFonts(STYLES, { eastAsia: 'OpenSymbol' }), 'latin1')
  const out = zipRewrite(src, { 'word/styles.xml': new Uint8Array(next), 'word/theme/theme1.xml': null })
  const back = await JSZip.loadAsync(out, { checkCRC32: true })
  assert.equal(await back.file('word/styles.xml').async('string'), next.toString('latin1'))
  assert.equal(back.file('word/theme/theme1.xml'), null)
  assert.equal(await back.file('word/document.xml').async('string'), '<w:document>' + '正文'.repeat(500) + '</w:document>')
  assert.deepEqual([...await back.file('word/media/image1.png').async('uint8array')], [137, 80, 78, 71, 1, 2, 3])
  assert.equal(zipRewrite(src, { 'word/missing.xml': next }), null)
  assert.equal(zipRewrite(new Uint8Array(10), { 'word/styles.xml': next }), null)
})
