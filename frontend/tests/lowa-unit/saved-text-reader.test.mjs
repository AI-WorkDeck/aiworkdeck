// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import JSZip from 'jszip'

const reader = fileURLToPath(new URL('../lowa-e2e/fixtures/saved-text.py', import.meta.url))
async function read(parts) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'text-reader-'))
  try {
    const zip = new JSZip()
    for (const [name, xml] of Object.entries(parts)) zip.file(name, xml)
    const file = path.join(dir, 'synthetic.zip')
    fs.writeFileSync(file, await zip.generateAsync({ type: 'nodebuffer' }))
    return JSON.parse(execFileSync('python3', [reader, file], { encoding: 'utf8' }))
  } finally { fs.rmSync(dir, { recursive: true, force: true }) }
}

test('worksheet cells, shared-formula links and sheet names remain visible with headers and footers', async () => {
  const ns = 'http://schemas.openxmlformats.org/spreadsheetml/2006/main'
  const data = await read({
    'xl/workbook.xml': `<workbook xmlns="${ns}"><sheets><sheet name="第二张"/></sheets></workbook>`,
    'xl/worksheets/sheet1.xml': `<worksheet xmlns="${ns}"><sheetData><row><c r="A1" t="inlineStr"><is><t>目标三日</t></is></c><c r="B1"><f t="shared" si="0" ref="B1:B2">A1</f><v>3</v></c><c r="B2"><f t="shared" si="0"/><v>4</v></c></row></sheetData><headerFooter><oddHeader>页眉</oddHeader><oddFooter>页脚</oddFooter></headerFooter></worksheet>`,
  })
  assert.equal(data.parts['xl/worksheets/sheet1.xml'].A1[0], '目标三日')
  assert.deepEqual(data.parts['xl/worksheets/sheet1.xml'].B2, ['4', ['', [['si', '0'], ['t', 'shared']]]])
  assert.equal(data.parts['xl/worksheets/sheet1.xml'].B1[1][0], 'A1')
  assert.deepEqual(data.parts['xl/worksheets/sheet1.xml#text'], ['页眉', '页脚'])
  assert.deepEqual(data.parts['xl/workbook.xml#sheets'], ['第二张'])
})

test('PPT line breaks and legacy comment text are part of the snapshot', async () => {
  const data = await read({
    'ppt/slides/slide1.xml': '<a:p xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><a:r><a:t>第一行</a:t></a:r><a:br/><a:r><a:t>第二行</a:t></a:r></a:p>',
    'ppt/comments/comment1.xml': '<p:cmLst xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"><p:cm><p:text>合成批注</p:text></p:cm></p:cmLst>',
  })
  assert.deepEqual(data.parts['ppt/slides/slide1.xml'], ['第一行\n第二行'])
  assert.deepEqual(data.parts['ppt/comments/comment1.xml'], ['合成批注'])
})

test('Word keeps empty paragraphs, move revisions and absolute header relationships', async () => {
  const w = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
  const data = await read({
    'word/document.xml': `<w:document xmlns:w="${w}" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><w:body><w:p/><w:p><w:moveFrom w:author="Original"><w:r><w:delText>移动</w:delText></w:r></w:moveFrom><w:moveTo w:author="Original"><w:r><w:t>移动</w:t></w:r></w:moveTo></w:p><w:sectPr><w:headerReference w:type="default" r:id="h"/></w:sectPr></w:body></w:document>`,
    'word/_rels/document.xml.rels': '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="h" Target="/word/header1.xml"/></Relationships>',
    'word/header1.xml': `<w:hdr xmlns:w="${w}"><w:p><w:r><w:t>页眉不变</w:t></w:r></w:p></w:hdr>`,
  })
  assert.deepEqual(data.parts['word/document.xml'], ['', '移动'])
  assert.deepEqual(data.parts['word/header/0/default'], ['页眉不变'])
  assert.deepEqual(data.revisions.map(r => [r[1], r[4]]), [['moveFrom', '移动'], ['moveTo', '移动']])
})
