#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎（dev-board#1942）：本机 MCP 客户端提交的待审修订，律师点「接受」后落成带修订痕迹的 DOCX。
//
// 走产品同一个套用函数 applyPendingRevision（pendingRevisionStore.acceptRevision 调的就是它），
// claim 回的 edits 与后端 POST /api/revisions/pending/{id}/accept 同形；execute 是真引擎的执行器。
// 断言导出的 word/document.xml：每条 edit 都是 w:del + w:ins，署名是 MCP 客户端名，不是律师、不是 AI WorkDeck；
// 律师随后手打的字仍署律师本人。
//
// Run:  node tests/lowa-e2e/mcp-pending-revision.mjs     (from frontend/; 前置同 run.mjs，见 _boot.mjs)
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { applyPendingRevision, proposalAuthor } from '../../src/utils/pendingRevision.js'
import { groupRevisions, countByAuthorKind } from '../../src/utils/reviewGrouping.js'

const USER = '陆知微'
const CLIENT = proposalAuthor('mcp:claude-code')

preflight()
const puppeteer = await loadPuppeteer()
const server = await startServer({})

let passed = 0, failed = 0
function check(label, cond, detail) {
  if (cond) { passed++; console.log('  PASS ' + label) }
  else { failed++; console.log('  FAIL ' + label + (detail ? '  [' + detail + ']' : '')) }
}

const decode = (s) => s.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&')
function revisionsOf(xml) {
  const out = []
  const re = /<w:(ins|del)\b([^>]*?)(\/?)>/g
  let m
  while ((m = re.exec(xml))) {
    if (m[3]) continue
    const author = (m[2].match(/\sw:author="([^"]*)"/) || [])[1] || ''
    const close = xml.indexOf('</w:' + m[1] + '>', m.index)
    const text = [...xml.slice(m.index, close).matchAll(/<w:(t|delText)\b[^>]*>([^<]*)<\/w:\1>/g)].map((x) => decode(x[2])).join('')
    if (text) out.push({ type: m[1], author: decode(author), text })
  }
  return out
}

const browser = await launchBrowser(puppeteer)
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p) => page.evaluate(async (a2, p2) => {
    const res = await window.__loExecutor.executeCommand(a2, p2 || {})
    if (res && res.bytes) res.bytes = Array.from(res.bytes) // Uint8Array 过不了 CDP 序列化
    return res
  }, a, p)
  await exec('load_document', { authorName: USER })
  await exec('set_track_changes', { on: false })
  await exec('ui_command', { name: 'select_all' })
  await exec('replace_selection', { text: '第一条 甲方应于收到发票后七日内付款。' })
  await exec('set_track_changes', { on: false })

  const edits = [
    { find: '七日内', replace: '十五日内', reason: '账期与框架协议一致' },
    { find: '甲方', replace: '买方', reason: null },
  ]
  let marked = null
  const result = await applyPendingRevision({
    id: 1,
    author: CLIENT,
    claim: async () => ({ ok: true, edits, appliedCount: 0 }),
    execute: (a, p) => exec(a, p),
    markApplied: async (id) => { marked = id },
  })
  check('接受成功、两条全部套用、记录才删除', result.ok === true && result.applied === 2 && marked === 1, JSON.stringify(result))

  await exec('goto', { type: 'end' })
  await exec('insert_at_cursor', { text: '律师补' })

  // 审阅面板（ReviewPanel 用的 list_revisions + 分桶纯函数）：MCP 客户端的修订归 AI，显示客户端名，不算「其他人」
  const listed = ((await exec('list_revisions', { limit: 200 })) || {}).revisions || []
  const counts = countByAuthorKind(groupRevisions(listed, { selfAuthor: USER }))
  check('审阅面板把 MCP 修订归 AI、律师自己的归「我」、其他人 0',
    counts.ai >= 2 && counts.me >= 1 && counts.other === 0 && listed.some((r) => r.author === CLIENT), JSON.stringify({ counts, authors: [...new Set(listed.map((r) => r.author))] }))

  const exported = await exec('export_document', { name: 'mcp.docx' })
  check('导出 DOCX', exported && exported.success !== false && exported.bytes, JSON.stringify(exported && { success: exported.success, message: exported.message }))
  const xml = await (await JSZip.loadAsync(new Uint8Array(exported.bytes))).file('word/document.xml').async('string')
  const revs = revisionsOf(xml)
  const byClient = revs.filter((r) => r.author === CLIENT)
  const joined = (type) => byClient.filter((r) => r.type === type).map((r) => r.text).join('')
  check('MCP 提案落成 w:del（删掉的原文）', joined('del').includes('七') && joined('del').includes('甲'), JSON.stringify(revs))
  check('MCP 提案落成 w:ins（换进的新文）', joined('ins').includes('十五') && joined('ins').includes('买'), JSON.stringify(revs))
  check('提案的修订一条也不署律师或 AI WorkDeck',
    revs.filter((r) => r.author !== CLIENT).every((r) => r.text === '律师补'), JSON.stringify(revs))
  check('律师随后手打的字仍署律师本人', revs.some((r) => r.type === 'ins' && r.author === USER && r.text === '律师补'), JSON.stringify(revs))
} finally {
  await browser.close()
  server.close()
}
console.log('\n' + passed + ' passed, ' + failed + ' failed')
process.exit(failed ? 1 : 0)
