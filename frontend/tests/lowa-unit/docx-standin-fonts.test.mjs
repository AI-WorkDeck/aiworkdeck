// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 导出时把引擎占位字体写成空名（dev-board#2375）：styles.xml 改写与 ZIP 部件替换两个纯函数。
import test from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { loadWorkerFunctions } from './_workerFns.mjs'

const { dropDocDefaultFonts, zipReplaceEntry } = loadWorkerFunctions(['dropDocDefaultFonts', 'crc32Bytes', 'zipReplaceEntry'])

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
  assert.equal(out.length, STYLES.length - 4 * 'OpenSymbol'.length)
})

test('a font the file named, or a different value, is kept', () => {
  assert.equal(dropDocDefaultFonts(STYLES, { eastAsia: 'SimSun' }), STYLES)
  const one = dropDocDefaultFonts(STYLES, { cs: 'OpenSymbol' })
  assert.ok(one.includes('<w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:eastAsia="OpenSymbol" w:cs=""/>'))
  assert.equal(dropDocDefaultFonts('<w:styles/>', { eastAsia: 'OpenSymbol' }), '<w:styles/>')
})

test('zipReplaceEntry swaps one part and keeps the others byte for byte', async () => {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types/>')
  zip.file('word/document.xml', '<w:document>' + '正文'.repeat(500) + '</w:document>')
  zip.file('word/styles.xml', STYLES)
  zip.file('word/media/image1.png', new Uint8Array([137, 80, 78, 71, 1, 2, 3]))
  const src = new Uint8Array(await zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' }))
  const next = Buffer.from(dropDocDefaultFonts(STYLES, { eastAsia: 'OpenSymbol' }), 'latin1')
  const out = zipReplaceEntry(src, 'word/styles.xml', new Uint8Array(next))
  const back = await JSZip.loadAsync(out, { checkCRC32: true })
  assert.equal(await back.file('word/styles.xml').async('string'), next.toString('latin1'))
  assert.equal(await back.file('word/document.xml').async('string'), '<w:document>' + '正文'.repeat(500) + '</w:document>')
  assert.deepEqual([...await back.file('word/media/image1.png').async('uint8array')], [137, 80, 78, 71, 1, 2, 3])
  assert.deepEqual(Object.keys(back.files), Object.keys(zip.files))
  assert.equal(zipReplaceEntry(src, 'word/missing.xml', next), null)
  assert.equal(zipReplaceEntry(new Uint8Array(10), 'word/styles.xml', next), null)
})
