// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 存盘只写回原文件写过的缺省、占位字体写成空名（dev-board#2375）：styles.xml 改写与 ZIP 部件改写的纯函数。
import test from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { loadWorkerFunctions } from './_workerFns.mjs'

const { dropDocDefaultFonts, zipRewrite, statedDefaults, pruneUnstatedDefaults, deflateChanges, restoreDocumentProtection, dropMarkAsFinal } = loadWorkerFunctions([
  'dropDocDefaultFonts', 'crc32Bytes', 'zipRewrite', 'xmlChildAttrs', 'xmlInner', 'defaultParaStyleBlock', 'statedDefaults',
  'pruneProps', 'mergeAttrs', 'pruneWrapped', 'pruneUnstatedDefaults', 'deflateRaw', 'deflateChanges', 'restoreDocumentProtection', 'dropMarkAsFinal'])
// 中央目录里每个部件的压缩方法（0 不压缩，8 deflate）
function methods(u8) {
  const dv = new DataView(u8.buffer, u8.byteOffset, u8.byteLength)
  let eocd = u8.length - 22
  while (dv.getUint32(eocd, true) !== 0x06054b50) eocd--
  const out = {}
  for (let i = 0, p = dv.getUint32(eocd + 16, true); i < dv.getUint16(eocd + 10, true); i++) {
    const n = dv.getUint16(p + 28, true)
    out[Buffer.from(u8.subarray(p + 46, p + 46 + n)).toString()] = dv.getUint16(p + 10, true)
    p += 46 + n + dv.getUint16(p + 30, true) + dv.getUint16(p + 32, true)
  }
  return out
}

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

test('rewritten parts are deflated (method 8), read back exactly, and keep the file small', async () => {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types/>')
  zip.file('word/document.xml', '<w:document>' + '正文'.repeat(500) + '</w:document>')
  zip.file('word/styles.xml', STYLES.repeat(200))
  zip.file('word/theme/theme1.xml', '<a:theme/>')
  const src = new Uint8Array(await zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' }))
  const styles = new Uint8Array(Buffer.from(dropDocDefaultFonts(STYLES, { eastAsia: 'OpenSymbol' }).repeat(200), 'latin1'))
  const changes = await deflateChanges({ 'word/styles.xml': styles, 'word/theme/theme1.xml': null })
  const out = zipRewrite(src, changes)
  const m = methods(out)
  assert.equal(m['word/styles.xml'], 8)
  assert.equal(m['word/document.xml'], 8, 'untouched parts keep their own method')
  assert.equal(m['word/theme/theme1.xml'], undefined)
  const back = await JSZip.loadAsync(out, { checkCRC32: true })
  assert.deepEqual([...await back.file('word/styles.xml').async('uint8array')], [...styles])
  const stored = zipRewrite(src, { 'word/styles.xml': styles, 'word/theme/theme1.xml': null })
  assert.equal(methods(stored)['word/styles.xml'], 0)
  assert.ok(out.length * 5 < stored.length, `deflated ${out.length} vs stored ${stored.length}`)
  assert.ok(out.length < src.length * 1.2, `deflated ${out.length} vs source ${src.length}`)
})

test('document protection is written back exactly as the original had it, or not at all (dev-board#2430)', () => {
  const orig = '<w:documentProtection w:edit="readOnly" w:enforcement="1" w:algorithmName="SHA-512" w:hashValue="AbC=" w:saltValue="xYz=" w:spinCount="100000"/>'
  const engine = '<w:settings><w:zoom w:percent="100"/><w:trackRevisions/><w:defaultTabStop w:val="720"/><w:compat/><w:documentProtection w:edit="readOnly" w:enforcement="1" w:cryptProviderType="rsaAES" w:hash="" w:salt=""/></w:settings>'
  assert.equal(restoreDocumentProtection(engine, orig), engine.replace(/<w:documentProtection[^>]*\/>/, orig))
  assert.ok(!restoreDocumentProtection(engine, null).includes('documentProtection'))
  // 引擎去掉了（只允许修订）：插回 trackRevisions 之后
  const dropped = '<w:settings><w:zoom w:percent="100"/><w:trackRevisions/><w:defaultTabStop w:val="720"/></w:settings>'
  const tracked = '<w:documentProtection w:edit="trackedChanges" w:enforcement="1"/>'
  assert.equal(restoreDocumentProtection(dropped, tracked), '<w:settings><w:zoom w:percent="100"/><w:trackRevisions/>' + tracked + '<w:defaultTabStop w:val="720"/></w:settings>')
  assert.equal(restoreDocumentProtection('<w:settings><w:defaultTabStop w:val="720"/></w:settings>', tracked), '<w:settings>' + tracked + '<w:defaultTabStop w:val="720"/></w:settings>')
  assert.equal(restoreDocumentProtection('<w:settings></w:settings>', tracked), '<w:settings>' + tracked + '</w:settings>')
  assert.equal(restoreDocumentProtection(dropped, null), dropped)
  assert.equal(restoreDocumentProtection(engine.replace('w:hash=""', 'w:hash="$&"'), '<w:documentProtection w:edit="forms" w:hash="$\'"/>').includes('w:hash="$\'"'), true)
})

test('only the _MarkAsFinal property is removed from custom.xml; the others keep their pid order', () => {
  const P = (pid, name, v) => `<property fmtid="{D5CDD505-2E9C-101B-9397-08002B2CF9AE}" pid="${pid}" name="${name}">${v}</property>`
  const xml = '<Properties>' + P(2, 'Client', '<vt:lpwstr>A</vt:lpwstr>') + P(3, '_MarkAsFinal', '<vt:bool>1</vt:bool>') + P(4, 'MatterNo', '<vt:lpwstr>7</vt:lpwstr>') + '</Properties>'
  assert.equal(dropMarkAsFinal(xml), '<Properties>' + P(2, 'Client', '<vt:lpwstr>A</vt:lpwstr>') + P(4, 'MatterNo', '<vt:lpwstr>7</vt:lpwstr>') + '</Properties>')
  assert.equal(dropMarkAsFinal('<Properties>' + P(2, 'Client', '<vt:lpwstr>A</vt:lpwstr>') + '</Properties>'), '<Properties>' + P(2, 'Client', '<vt:lpwstr>A</vt:lpwstr>') + '</Properties>')
})
