#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎（dev-board#2127）：对话上下文读到的正文/选区是最终文本，修订删除的字不能当现行条款进上下文。
// 工作台 buildSingleFileContext 经 readEditorChatContext 读；旧做法（不带 __agent）在默认内联视图读，
// 删除的字混在正文里。本测试先证明旧读法确实读到删除的字（病灶还在），再证明新读法读不到，
// 且读完视图回到内联、用户看到的删除线不变。
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, startServer, launchBrowser, loadPuppeteer, openEditor } from './_boot.mjs'
import { readEditorChatContext } from '../../src/utils/chatEditorContext.js'

const ns = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const r = text => `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`
const del = text => `<w:del w:id="1" w:author="对方律师" w:date="2026-12-01T08:00:00Z"><w:r><w:delText xml:space="preserve">${text}</w:delText></w:r></w:del>`
async function docx(body) {
  const z = new JSZip()
  z.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
  z.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  z.file('word/document.xml', `<w:document xmlns:w="${ns}"><w:body>${body}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/></w:sectPr></w:body></w:document>`)
  return Array.from(await z.generateAsync({ type: 'uint8array' }))
}

preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
try {
  const page = await openEditor(browser)
  const exec = (action, params = {}) => page.evaluate((action, params) => window.__loExecutor.executeCommand(action, params), action, params)
  const ok = async (action, params) => {
    const result = await exec(action, params)
    assert.equal(result.success, true, action + ': ' + JSON.stringify(result))
    return result
  }
  const deleted = '，逾期按日万分之五支付违约金'
  await ok('load_document', {
    bytes: await docx(`<w:p>${r('第一条 甲方应于十日内付款')}${del(deleted)}${r('。')}</w:p><w:p>${r('第二条 其他事项。')}</w:p>`),
    name: 'tracked.docx', authorName: '测试用户',
  })
  const inlineText = async () => (await ok('get_document_text')).paragraphs.map(p => p.text).join('\n')

  // 病灶还在：默认内联视图的普通读法把删除的字读成正文
  assert.ok((await inlineText()).includes(deleted), 'the inline read still shows the deletion (otherwise this test proves nothing)')

  await ok('select_paragraph', { index: 0 })
  const ctx = await readEditorChatContext(exec)
  assert.equal(ctx.documentText, '第一条 甲方应于十日内付款。\n第二条 其他事项。', 'chat context body is the final text')
  assert.equal(ctx.selectionText.replace(/\s+$/, ''), '第一条 甲方应于十日内付款。', 'chat context selection is the final text')

  // 读完切回内联：用户的显示与修订本身不变
  assert.ok((await inlineText()).includes(deleted), 'the user\'s inline view is restored after the read')
  const revisions = (await ok('list_revisions')).revisions
  assert.ok(revisions.some(x => x.type === 'Delete' && x.text === deleted), 'the tracked deletion is untouched')
  console.log('PASS chat-context-final-text')
} finally {
  await browser.close()
  server.close()
}
