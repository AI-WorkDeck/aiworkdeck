// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎（dev-board#1910）：用户自己从空白新建的文档，作者本人打的字不记修订；AI 改稿照常留痕；
// 别人来的文档行为不变（装载即开修订）。
//
// 病灶：worker 的 retarget 对每一份 Writer 文档装载都强制 RecordChanges=true（AI_EDITOR_PRIMITIVES §2 原则 4
// 「修订默认开」），律师从零起草，每个字都成了插入修订，发出前得先「全部接受」。而 AI 改稿里有一批原语
// （insert_at_cursor / insert_under_heading / replace_selection / 插表 / 流式写入）自己不开修订、
// 靠的就是这个全局默认——所以不能只把装载默认关掉，AI 写入要在派发层逐条开修订、做完恢复用户的状态。
//
// 人的输入走 executor 不带 __agent（与 IME 覆盖层同一条），AI 命令带 __agent:true（与 AI 工具面同一条）。
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

async function blankDocx() {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
  zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  zip.file('word/document.xml', '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p/></w:body></w:document>')
  return Array.from(await zip.generateAsync({ type: 'uint8array' }))
}

preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
try {
  const page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.equal(r.success, true, a + ': ' + JSON.stringify(r)); return r }
  const revisions = async () => (await ok('list_revisions', { limit: 200, locate: false })).count
  const recording = async () => (await ok('set_track_changes')).recordChanges
  const exportBytes = () => page.evaluate(async () => {
    const r = await window.__loExecutor.executeCommand('export_document', {})
    return r && r.bytes ? Array.from(r.bytes) : null
  })
  const blank = await blankDocx()

  // ① 自己从空白新建：作者本人打字不记修订
  await ok('load_document', { name: 'Untitled document.docx', bytes: blank, authorName: '律师甲', recordChanges: false })
  assert.equal(await recording(), false, '自己的空白稿装载后不开修订')
  await ok('insert_at_cursor', { text: '甲方与乙方就股权转让事宜达成如下协议。' })
  assert.equal(await revisions(), 0, '作者本人起草的正文不是修订')

  // ② AI 在这份稿上改：照常留痕（insert_at_cursor 自己不开修订，靠派发层），做完恢复作者的关态
  await ok('insert_at_cursor', { text: '【AI 补充条款】', __agent: true })
  const afterAi = await revisions()
  assert.ok(afterAi >= 1, 'AI 插入必须是修订：' + afterAi)
  assert.equal(await recording(), false, 'AI 写完恢复作者的修订关态')
  await ok('insert_at_cursor', { text: '作者接着写。' })
  assert.equal(await revisions(), afterAi, 'AI 改过之后作者再打字仍不记修订')

  // ③ AI 流式起草（doc_start_stream 的 stream_insert / stream_flush）同样留痕
  await ok('stream_insert', { text: '\n流式写入的一段。', __agent: true })
  await ok('stream_flush', { __agent: true })
  assert.ok(await revisions() > afterAi, '流式写入必须是修订')
  assert.equal(await recording(), false)
  console.log('PASS own blank draft: author typing untracked, AI edits tracked')

  // ④ 卡片原场景：自动保存 → 关闭重开（仍是自己的空白稿）→ 正文不显示为插入修订
  const ownOnly = await blankDocx()
  await ok('load_document', { name: 'Untitled document 2.docx', bytes: ownOnly, authorName: '律师甲', recordChanges: false })
  await ok('insert_at_cursor', { text: '从零起草的正文。' })
  const saved = await exportBytes()
  await ok('load_document', { name: 'Untitled document 2.docx', bytes: saved, authorName: '律师甲', recordChanges: false })
  assert.equal(await revisions(), 0, '关闭重开后整段不是插入修订')
  console.log('PASS reopen own draft shows no insertion revisions')

  // ⑤ 别人来的文档（宿主不传 recordChanges）：行为不变，装载即开修订，人的输入记修订
  await ok('load_document', { name: 'from-counterparty.docx', bytes: blank, authorName: '律师甲' })
  assert.equal(await recording(), true, '别人来的文档装载即开修订')
  await ok('insert_at_cursor', { text: '对方稿上的修改' })
  assert.ok(await revisions() >= 1, '在别人来的文档上打字仍是修订')
  console.log('PASS documents from others unchanged (record changes on)')

  // ⑥ AI 设修订开关（用户叫 AI 关修订）不被派发层恢复回去
  await ok('set_track_changes', { on: false, __agent: true })
  assert.equal(await recording(), false, 'AI 显式关修订要生效')
  console.log('PASS agent set_track_changes is not overridden')
} finally {
  await browser.close()
  server.close()
}
