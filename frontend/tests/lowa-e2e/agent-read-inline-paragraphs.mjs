#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#2126）：稿子里有一整段（连段落标记）被修订删除时，AI 的最终文本读
// （get_document_text __agent，守卫切隐藏修订再切回、不重排）之后，下一次内联读把那一段读成空串，
// 直到下次视图切换。修法是守卫记一笔、下一次内联建索引前重排一次——所以还要证明这次重排不把
// 用户滚到的位置拽回去（dev-board#604 那一类「自动跳回开头」）。还原病灶（不补重排）即转红。
//
// Run:  npm run test:lowa-agent-read-inline   (from frontend/)
import { preflight, loadPuppeteer, startServer, launchBrowser, ORIGIN } from './_boot.mjs'

preflight()
// 测试专用命令：不留痕写 120 段，再开修订删掉第 4 段（连段落标记）；读视口位置。
const server = await startServer({ patchServed(url, b) {
  if (url === '/office_thread.js') return Buffer.from(b.toString().replace('const EXEC = {', `const EXEC = {
    debug_long_deleted_paragraph() {
      xModel.setPropertyValue('RecordChanges', false); const text = xModel.getText(); text.setString('');
      const c = text.createTextCursor();
      insertTextAtCursor(c, Array.from({ length: 120 }, (_, i) => '第' + (i + 1) + '段：甲方应于十日内付款，逾期按日万分之五支付违约金。').join('\\n'));
      xModel.setPropertyValue('RecordChanges', true);
      c.gotoStart(false); for (let i = 0; i < 3; i++) c.gotoNextParagraph(false);
      c.gotoNextParagraph(true); c.setString(''); invalidateParaIndex(); return { success: true };
    },
    debug_view_top() { return { success: true, top: String(ctrl.getViewData()).split(';').slice(3, 7).join(';') }; },`))
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(b.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_long_deleted_paragraph","debug_view_top"'))
  return b
} })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => { console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  — ' + detail : '')); if (!ok) failures++ }
const settle = (ms = 600) => new Promise(r => setTimeout(r, ms))
try {
  const page = await browser.newPage()
  await page.setViewport({ width: 1360, height: 900 })
  await page.goto(ORIGIN + '/editor.html?verify=1&lowa=/lowa/', { waitUntil: 'domcontentloaded' })
  await page.waitForFunction('!!window.__loExecutor', { timeout: 240000 })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  const paragraphs = async (agent) => (await exec('get_document_text', { __agent: agent })).paragraphs.map(p => p.text)

  check('夹具：整段删除写成', (await exec('debug_long_deleted_paragraph')).success === true)
  await settle()
  const inline = await paragraphs(false)
  check('防空断言：内联读含被删的第 4 段', inline.length === 120 && inline[3].startsWith('第4段'), inline.length + ' / ' + inline[3])
  // 滚到文末：用户在看后面的条款时，AI 读了一趟正文。
  await exec('goto', { type: 'end' })
  await settle(1000)
  const topBefore = (await exec('debug_view_top')).top
  for (let round = 1; round <= 2; round++) {
    const final = await paragraphs(true)
    check(`第${round}轮：AI 最终文本读不含被删段`, final.length === 119 && !final.some(t => t.startsWith('第4段')), String(final.length))
    const back = await paragraphs(false)
    check(`第${round}轮：随后的内联读，被删段原文还在`, back.length === 120 && back[3] === inline[3], JSON.stringify(back[3]))
    check(`第${round}轮：其余段落逐字不变`, back.every((t, i) => t === inline[i]))
  }
  await settle(600)
  const topAfter = (await exec('debug_view_top')).top
  check('补的重排不把视口拽走', topAfter === topBefore, topBefore + ' → ' + topAfter)
  const exported = await exec('export_document', { name: 'agent-read.docx' })
  check('导出照常', !!(exported && exported.success), exported && exported.message)
} catch (e) {
  console.log('FAIL  unexpected error  — ' + (e && e.stack || e)); failures++
} finally {
  await browser.close()
  server.close()
}
console.log(failures ? `\n${failures} check(s) failed` : '\nall checks passed')
process.exit(failures ? 1 : 0)
