#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#3049）：国内版 AI 新建的 Word / PPT / Excel 带一条名为 AIGC 的自定义文件属性
// （后端 AigcFileMark 写入）。律师在编辑器里改完保存、关闭重开再保存，这条属性必须原样还在、只有一条。
//
// Run:  npm run test:lowa-aigc-record   (from frontend/)
//       AIGC_SAMPLE_DIR=<dir> 改用后端真实写出的 blank-marked.docx / marked.docx / marked.pptx / marked.xlsx / visible-blank.docx。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { here, preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const templates = path.resolve(here, '../../../backend/src/main/resources/new-document')
const samples = process.env.AIGC_SAMPLE_DIR
const RECORD = JSON.stringify({
  Label: '1', ContentProducer: '示例科技有限公司', ProduceID: '0f8fad5b-d9cb-469f-a165-70867728950e', ReservedCode1: '',
  ContentPropagator: '示例科技有限公司', PropagateID: '0f8fad5b-d9cb-469f-a165-70867728950e', ReservedCode2: '',
})
const xml = (s) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/"/g, '&quot;')

// 与 AigcFileMark 写出的部件一致：docProps/custom.xml + 内容类型 + 包关系
async function markedTemplate(file) {
  const zip = await JSZip.loadAsync(fs.readFileSync(path.join(templates, file)))
  assert.equal(zip.file('docProps/custom.xml'), null, file + ': 模板本来不该有自定义属性')
  zip.file('docProps/custom.xml', '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Properties xmlns="http://schemas.openxmlformats.org/officeDocument/2006/custom-properties" xmlns:vt="http://schemas.openxmlformats.org/officeDocument/2006/docPropsVTypes"><property fmtid="{D5CDD505-2E9C-101B-9397-08002B2CF9AE}" pid="2" name="AIGC"><vt:lpwstr>' + xml(RECORD) + '</vt:lpwstr></property></Properties>')
  const edit = async (name, end, add) => {
    const text = await zip.file(name).async('string')
    assert.ok(text.includes(end), name)
    zip.file(name, text.replace(end, add + end))
  }
  await edit('[Content_Types].xml', '</Types>', '<Override PartName="/docProps/custom.xml" ContentType="application/vnd.openxmlformats-officedocument.custom-properties+xml"/>')
  await edit('_rels/.rels', '</Relationships>', '<Relationship Id="rIdAigc" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/custom-properties" Target="docProps/custom.xml"/>')
  return zip.generateAsync({ type: 'nodebuffer' })
}

// 可见标识（dev-board#3062）：与 AigcVisibleMark 写出的首段一致，空白稿在它下面留一个空段
async function labelledBlank() {
  const zip = await JSZip.loadAsync(fs.readFileSync(path.join(templates, 'blank-a4.docx')))
  const text = await zip.file('word/document.xml').async('string')
  const body = text.match(/<w:body>[\s\S]*?(?=<w:sectPr)/)[0]
  zip.file('word/document.xml', text.replace(body, '<w:body><w:p><w:pPr><w:spacing w:before="0" w:after="120" w:line="240" w:lineRule="auto"/><w:ind w:left="0" w:right="0" w:firstLineChars="0" w:firstLine="0"/><w:jc w:val="left"/></w:pPr><w:r><w:rPr><w:color w:val="595959"/><w:sz w:val="18"/><w:szCs w:val="18"/></w:rPr><w:t>AI生成内容</w:t></w:r></w:p><w:p/>'))
  return zip.generateAsync({ type: 'nodebuffer' })
}

async function paragraphs(bytes) {
  const zip = await JSZip.loadAsync(Buffer.from(bytes))
  const text = await zip.file('word/document.xml').async('string')
  return [...text.matchAll(/<w:p[ >][\s\S]*?<\/w:p>/g)].map((m) => ({ xml: m[0], text: [...m[0].matchAll(/<w:t[^>]*>([^<]*)<\/w:t>/g)].map((t) => t[1]).join('') }))
}

async function records(bytes) {
  const zip = await JSZip.loadAsync(Buffer.from(bytes))
  const part = zip.file('docProps/custom.xml')
  if (!part) return []
  const text = await part.async('string')
  return [...text.matchAll(/<property\b[^>]*\bname="AIGC"[^>]*>\s*<vt:lpwstr>([\s\S]*?)<\/vt:lpwstr>/g)]
    .map((m) => m[1].replace(/&quot;/g, '"').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&'))
}

preflight()
const server = await startServer({})
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => {
  console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (ok || !detail ? '' : '  — ' + detail))
  if (!ok) failures++
}

try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = async (action, params = {}) => {
    const r = await page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), action, params)
    assert.equal(r && r.success, true, action + ': ' + JSON.stringify(r).slice(0, 300))
    return r
  }
  const saved = (name) => page.evaluate(async (n) => {
    const r = await window.__loExecutor.executeCommand('export_document', { name: n })
    if (!r.success) throw new Error(r.error || r.message)
    return Array.from(r.bytes, (b) => b & 255)
  }, name)
  const slideText = async (text) => {
    const slide = await exec('slide_get_page', { slideNumber: 1 })
    const title = slide.shapes.find((s) => s.kind === 'title') || slide.shapes[0]
    await exec('slide_set_shape_text', { slideNumber: 1, shapeName: title.name || title.shapeName, text })
  }
  const cases = [
    // AI 新建空白稿（先盖标识）→ 流式写正文 → 自动保存
    { what: 'Word，AI 流式写正文', template: 'blank-a4.docx', sample: 'blank-marked.docx', edit: async () => {
      await exec('stream_insert', { text: '# 法律意见书\n\n甲方应于十日内付款。\n\n| 项目 | 金额 |\n|---|---|\n| 货款 | 100 |', complete: true })
    } },
    { what: 'Word，律师改字', template: 'blank-a4.docx', sample: 'marked.docx', edit: (t) => exec('insert_at_cursor', { text: t }) },
    { what: 'Excel，改单元格', template: 'blank-a4.xlsx', sample: 'marked.xlsx', edit: (t) => exec('sheet_write_cells', { startCell: 'B9', rows: [[t]] }) },
    { what: 'PPT，改标题', template: 'blank-16x9.pptx', sample: 'marked.pptx', edit: slideText },
  ]
  for (const c of cases) {
    const input = samples ? fs.readFileSync(path.join(samples, c.sample)) : await markedTemplate(c.template)
    const before = await records(input)
    assert.equal(before.length, 1, c.what + ': 输入文件应有且只有一条标识')
    let bytes = Array.from(input)
    for (const round of ['第一次保存', '重开后再保存']) {
      await exec('load_document', { name: c.template, bytes, authorName: '测试用户' })
      await c.edit('经办律师修改 ' + round)
      bytes = await saved(c.template)
      const after = await records(bytes)
      check(`${c.what}：${round}，标识原样且只有一条`, after.length === 1 && after[0] === before[0], JSON.stringify(after))
    }
  }

  // 文首已有可见标识的空白稿：流式正文写在它下面，首个 # 仍是居中的主标题，标识那行原样
  const blank = samples ? fs.readFileSync(path.join(samples, 'visible-blank.docx')) : await labelledBlank()
  const answer = '# 法律意见书\n\n甲方应于十日内付款。\n'
  for (const [way, write] of [
    ['AI 流式写正文', async () => { for (const text of [answer.slice(0, 5), answer.slice(5)]) await exec('stream_insert', { text }); await exec('stream_flush') }],
    ['插入整段回答', () => exec('stream_insert', { text: answer, complete: true })],
  ]) {
    await exec('load_document', { name: 'label.docx', bytes: Array.from(blank), authorName: '测试用户' })
    await write()
    const bytes = await saved('label.docx')
    if (process.env.AIGC_OUT_DIR) fs.writeFileSync(path.join(process.env.AIGC_OUT_DIR, way + '.docx'), Buffer.from(bytes))
    const [label, title, first] = await paragraphs(bytes)
    check(way + '：标识仍单独占第一段', label.text === 'AI生成内容' && /w:color w:val="595959"/i.test(label.xml), label.text)
    check(way + '：首个 # 仍是居中的主标题', title.text === '法律意见书' && /w:jc w:val="center"/.test(title.xml), title.xml.slice(0, 300))
    check(way + '：正文不沿用标识的小灰字', first.text === '甲方应于十日内付款。' && !/595959|w:sz w:val="18"/i.test(title.xml + first.xml), first.xml.slice(0, 300))
  }

  // 没有标识的文件，编辑器保存不会凭空加一条
  await exec('load_document', { name: 'own.docx', bytes: Array.from(fs.readFileSync(path.join(templates, 'blank-a4.docx'))), authorName: '测试用户' })
  await exec('insert_at_cursor', { text: '律师自己写的合同。' })
  check('没有标识的 Word 保存后仍然没有', (await records(await saved('own.docx'))).length === 0)
} finally {
  await browser.close()
  server.close()
}
console.log(failures ? `\n${failures} FAILED` : '\nALL PASS')
process.exit(failures ? 1 : 0)
