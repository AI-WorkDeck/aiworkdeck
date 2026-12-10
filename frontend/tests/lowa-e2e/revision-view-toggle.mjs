#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#2048，P1 丢数据）：Word 里手动把修订显示方式切「最终稿」再切回「全部标记」。
// 稿子里有删到段落标记的整段修订删除时，最终稿视图会合并段落；切回之后旧的段落区间失效，
// get_document_text 把被删的几十段读成空串，下一次 export_document（自动保存走的就是它）
// 报「operation does not support unaligned accesses」——自动保存静默失败。
//
// 判据：切换前后读到的正文一致、导出成功、能再改能再导。还原病灶（set_revision_view 不清旧区间）即转红。
//
// Run:  npm run test:lowa-revision-view-toggle   (from frontend/)
import fs from 'node:fs'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => {
  console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  — ' + detail : ''))
  if (!ok) failures++
}
const settle = (ms = 800) => new Promise((r) => setTimeout(r, ms))
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  await page.evaluate(() => {
    window.__relay = []
    window.addEventListener('message', (e) => { if (e.data && e.data.__lo === 'lo-relay') window.__relay.push(e.data.type) })
  })
  const modifiedCount = () => page.evaluate(() => window.__relay.filter((t) => t === 'modified').length)
  const text = async () => (await exec('get_document_text', {})).paragraphs.map((x) => x.text).join('\n')
  const exportDocx = () => page.evaluate(async () => {
    const r = await window.__loExecutor.executeCommand('export_document', { name: 'toggle.docx' })
    return { success: !!(r && r.success), bytes: r && r.bytes ? (r.bytes.byteLength || r.bytes.length) : 0, message: r && r.message }
  })

  // 夹具（同 #2037）：不留痕写一大段，再开修订把它整段换成一句——旧文字全成了跨段的修订删除。
  await exec('set_track_changes', { on: false })
  const long = Array.from({ length: 160 }, (_, i) => '第' + (i + 1) + '段：甲方应于十日内付款，逾期按日万分之五支付违约金。').join('\n')
  await exec('insert_at_cursor', { text: long })
  await settle(1000)
  await exec('set_track_changes', { on: true })
  await exec('ui_command', { name: 'select_all' })
  await exec('replace_selection', { text: '最终稿只有这一句。' })
  await settle(1200)
  const revs = ((await exec('debug_revisions')).redlines || []).length
  check('夹具：文档里有未处理的修订', revs > 0, 'redlines=' + revs)

  const before = await text() // 也让全部标记视图的段落索引建好（切走时会被暂存）
  check('防空断言：全部标记视图读得到被删的长段', before.length > 4000, 'chars=' + before.length)
  const first = await exportDocx()
  check('防空断言：切换前导出成功', first.success && first.bytes > 0, JSON.stringify(first))

  // 第 1 轮：用户连点（最终稿 → 全部标记中间不停）——dev-board#2048 的原始复现，master 上读成 198 字、导出 unaligned accesses。
  // 第 2 轮：在最终稿视图里停留，期间自动保存导出、AI/面板读正文，再切回。
  for (const round of [1, 2]) {
    const modBefore = await modifiedCount()
    const fin = await exec('set_revision_view', { mode: 'final' })
    check(`第${round}轮：切到最终稿`, fin && fin.success && fin.mode === 'final', JSON.stringify(fin))
    if (round === 2) {
      await settle(400)
      // 在最终稿视图里停留期间：自动保存照常导出，AI/面板照常读正文（建出最终稿视图的段落索引）
      const finText = await text()
      check(`第${round}轮：最终稿视图读正文`, finText.length > 0 && finText.length < before.length, 'chars=' + finText.length)
      const finEx = await exportDocx()
      check(`第${round}轮：最终稿视图里导出成功`, finEx.success && finEx.bytes > 0, JSON.stringify(finEx))
    }
    const back = await exec('set_revision_view', { mode: 'all' })
    check(`第${round}轮：切回全部标记`, back && back.success && back.mode === 'all', JSON.stringify(back))
    await settle(400)
    const after = await text()
    check(`第${round}轮：切回后正文与切换前一致（不读成空串）`, after === before, 'chars ' + before.length + ' -> ' + after.length)
    check(`第${round}轮：切换显示方式不把文档标脏`, (await modifiedCount()) === modBefore, 'modified relays +' + ((await modifiedCount()) - modBefore))
    const ex = await exportDocx()
    check(`第${round}轮：切回后导出（自动保存路径）成功`, ex.success && ex.bytes > 0, JSON.stringify(ex))
  }

  // 切回后照常能编辑、能再导出
  await exec('ui_command', { name: 'end_of_document' }).catch(() => {})
  await exec('insert_at_cursor', { text: '补一句。' })
  await settle(600)
  const edited = await exportDocx()
  check('切换后编辑再导出成功', edited.success && edited.bytes > 0, JSON.stringify(edited))

  // 跨格式（CLAUDE.md 跨格式规则）：演示文稿和表格没有修订显示方式（段落索引只有 Word 有），
  // 切换请求必须明确拒绝而不是半切；它们自己的显示开关来回切之后照常导出（自动保存路径）。
  const read = (file) => Array.from(fs.readFileSync(new URL(file, import.meta.url)))
  for (const doc of [
    { name: 'toggle.pptx', bytes: read('./fixtures/impress-smoke.pptx') },
    { name: 'toggle.xlsx', bytes: read('../../../scripts/eval/fixtures/case-ledger.xlsx') },
  ]) {
    const loaded = await exec('load_document', { name: doc.name, bytes: doc.bytes })
    check(`${doc.name}：装载`, loaded && loaded.success, loaded && loaded.message)
    const refused = await exec('set_revision_view', { mode: 'final' })
    check(`${doc.name}：修订显示方式明确拒绝（没有修订机制）`, refused && refused.success === false, JSON.stringify(refused).slice(0, 160))
    for (const on of [false, true, false, true]) await exec('set_view_options', { showGrid: on, paragraphMarks: on })
    const ex = await page.evaluate(async (name) => {
      const r = await window.__loExecutor.executeCommand('export_document', { name })
      return { success: !!(r && r.success), bytes: r && r.bytes ? (r.bytes.byteLength || r.bytes.length) : 0, message: r && r.message }
    }, doc.name)
    check(`${doc.name}：显示开关来回切之后导出成功`, ex.success && ex.bytes > 0, JSON.stringify(ex))
  }
} catch (e) {
  console.log('FAIL  unexpected error  — ' + (e && e.stack || e))
  failures++
} finally {
  await browser.close()
  server.close()
}
console.log(failures ? `\n${failures} check(s) failed` : '\nall checks passed')
process.exit(failures ? 1 : 0)
