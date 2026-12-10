#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#2194）：AI 的 __ai_anchor_* 定位书签不写进用户文件，活文档里照旧有。
//
// QA 实测（human-sweep G-DS）：一轮 AI 编辑后自动保存，word/document.xml 里有 9 个
// bookmarkStart w:name="__ai_anchor_N"——dropAiAnchors() 只在下次加载时清。修法是导出时
// 摘下、存完按原名原区间挂回（withoutAiAnchors）。这里钉：
//   1. export_document 的 docx 字节里一个 __ai_anchor_ 都没有（含修订开着时）；
//   2. 导出后同一会话里旧锚点仍能定位并改对地方（第二轮 AI 找得到锚点）；
//   3. 导出不进撤销栈：一次 undo 撤的是用户/AI 的最后一笔编辑，不是看不见的书签；
//   4. 导出不改文档文字；export_pdf 也不带锚点名。
//
// Run:  node tests/lowa-e2e/anchor-not-saved.mjs   (from frontend/)
// Env:  同 _boot.mjs（LOWA_ENGINE_DIR / PUPPETEER_EXECUTABLE_PATH / LOWA_E2E_PORT）
import { createRequire } from 'node:module'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const AdmZip = createRequire(import.meta.url)('adm-zip')
preflight()
const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
let passed = 0, failed = 0
function check(label, cond, detail) {
  if (cond) { passed++; console.log('  PASS ' + label) }
  else { failed++; console.log('  FAIL ' + label + (detail ? '  [' + detail + ']' : '')) }
}
try {
  const page = await openEditor(browser, { clipboard: false })
  page.on('pageerror', (e) => console.error('PAGE ERROR:', e.message))
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  const doc = async () => (await exec('get_document_text', { __agent: true })).paragraphs.map((x) => x.text).join('|')
  const anchorOf = async (keyword) => {
    const r = await exec('find_text_locations', { keyword, matchCase: false, __agent: true })
    return r && r.matches && r.matches[0] ? r.matches[0].anchorId : null
  }
  // export_document 的 bytes 在页内转 base64 带出来，再在 node 里解 zip 读全部 word/*.xml
  const exportXml = async () => {
    const b64 = await page.evaluate(async () => {
      const r = await window.__loExecutor.executeCommand('export_document', { name: 'anchor-test.docx' })
      if (!r || !r.success) return null
      const u8 = r.bytes instanceof Uint8Array ? r.bytes : new Uint8Array(Object.values(r.bytes))
      let s = ''
      for (let i = 0; i < u8.length; i += 0x8000) s += String.fromCharCode.apply(null, u8.subarray(i, i + 0x8000))
      return btoa(s)
    })
    if (!b64) return null
    const zip = new AdmZip(Buffer.from(b64, 'base64'))
    return zip.getEntries().filter((e) => /^word\/.*\.xml$/.test(e.entryName)).map((e) => zip.readAsText(e)).join('\n')
  }
  const anchorsIn = (xml) => (xml.match(/w:name="__ai_anchor_[^"]*"/g) || []).length

  const BASE = 'ALPHA 甲方应于十日内付款。BETA 乙方应于收款后交货。GAMMA 争议提交仲裁。'
  await exec('insert_at_cursor', { text: BASE })
  check('准备：正文写入', (await doc()) === BASE, await doc())

  console.log('\n[1] 导出的 docx 不带锚点书签')
  const a1 = await anchorOf('甲方应于十日内付款')
  const a2 = await anchorOf('乙方应于收款后交货')
  const a3 = await anchorOf('争议提交仲裁')
  check('准备：拿到 3 个锚点', !!(a1 && a2 && a3), JSON.stringify([a1, a2, a3]))
  const xml1 = await exportXml()
  check('导出成功', xml1 != null)
  check('word/*.xml 里没有 __ai_anchor_ 书签', xml1 != null && anchorsIn(xml1) === 0, String(xml1 && anchorsIn(xml1)))
  check('导出不改文字', (await doc()) === BASE, await doc())

  console.log('\n[2] 导出后同一会话的锚点仍然有效（第二轮 AI）')
  const r1 = await exec('replace_at_position', { anchor: a2, newText: '乙方应于收款后五日内交货', __agent: true })
  const AFTER = BASE.replace('乙方应于收款后交货', '乙方应于收款后五日内交货')
  check('旧锚点 replace_at_position 成功', r1 && r1.success === true, JSON.stringify(r1))
  check('改在锚点原来的位置', (await doc()) === AFTER, await doc())
  const sel = await exec('set_selection', { anchor: a3, __agent: true })
  check('另一个旧锚点也还能选中', sel && sel.success !== false && JSON.stringify(sel).includes('争议提交仲裁'), JSON.stringify(sel))

  console.log('\n[3] 修订开着时再导出：仍然不带锚点，撤销栈不受影响')
  const tc = await exec('set_track_changes', { on: true })
  check('准备：开修订', tc && tc.success !== false, JSON.stringify(tc))
  const r2 = await exec('replace_at_position', { anchor: a1, newText: '甲方应于七日内付款', __agent: true })
  check('修订下替换成功', r2 && r2.success === true, JSON.stringify(r2))
  const revs1 = ((await exec('list_revisions', { __agent: true })).revisions || []).length
  const xml2 = await exportXml()
  check('修订开着导出：没有 __ai_anchor_ 书签', xml2 != null && anchorsIn(xml2) === 0, String(xml2 && anchorsIn(xml2)))
  check('修订开着导出：修订本身照常写进去', xml2 != null && /<w:ins /.test(xml2) && /<w:del /.test(xml2))
  const revs2 = ((await exec('list_revisions', { __agent: true })).revisions || []).length
  check('导出没有多记修订（摘挂书签不记修订）', revs2 === revs1, revs1 + ' -> ' + revs2)
  const sel2 = await exec('set_selection', { anchor: a3, __agent: true })
  check('第二次导出后锚点还在', sel2 && sel2.success !== false && JSON.stringify(sel2).includes('争议提交仲裁'), JSON.stringify(sel2))
  await exec('set_track_changes', { on: false })
  await exec('resolve_all_revisions', { action: 'accept' })
  const beforeUndoEdit = await doc()
  const r3 = await exec('replace_at_position', { anchor: a3, newText: '争议提交法院', __agent: true })
  check('第三次锚点编辑成功', r3 && r3.success === true, JSON.stringify(r3))
  await exportXml()
  const u = await exec('undo', { steps: 1 })
  check('导出后一次 undo 撤回的是最后那笔编辑（书签摘挂不进撤销栈）', u && u.success === true && (await doc()) === beforeUndoEdit,
    (await doc()) + ' vs ' + beforeUndoEdit)

  console.log('\n[4] export_pdf 也不带锚点名')
  const a4 = await anchorOf('ALPHA')
  const pdf = await page.evaluate(async () => {
    const r = await window.__loExecutor.executeCommand('export_pdf', {})
    if (!r || !r.success) return null
    const u8 = r.bytes instanceof Uint8Array ? r.bytes : new Uint8Array(Object.values(r.bytes))
    let s = ''
    for (let i = 0; i < u8.length; i++) s += String.fromCharCode(u8[i])
    return s
  })
  check('export_pdf 成功', typeof pdf === 'string' && pdf.startsWith('%PDF-'))
  check('PDF 里没有 __ai_anchor_', typeof pdf === 'string' && !pdf.includes('__ai_anchor_'))
  const sel3 = await exec('set_selection', { anchor: a4, __agent: true })
  check('导出 PDF 后锚点还在', !!a4 && sel3 && sel3.success !== false && JSON.stringify(sel3).includes('ALPHA'), JSON.stringify(sel3))

  console.log('\n结果 / result: ' + passed + ' passed, ' + failed + ' failed')
} finally {
  await browser.close()
  server.close()
}
process.exit(failed ? 1 : 0)
