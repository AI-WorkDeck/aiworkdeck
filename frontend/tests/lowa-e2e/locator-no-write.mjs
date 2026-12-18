#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#2506）：带定位符打开文档只看不写。
//
// 宿主 LibreOfficeEditor.consumeLocator 现在只发 find_navigate {keyword, fromStart:true, occurrence}。
// 这里对 Word / Excel / PPT 各一份干净文档逐项断言：
//   1. 定位后等过自动保存的防抖窗口（2.5s），worker 一次 'modified' 都没向宿主报（报了宿主就自动保存）；
//   2. 模型 isModified() 仍是 false；
//   3. 选中的正是引文：Writer 视图光标里的文字、Calc 所在单元格、Impress 所在幻灯片与形状；
//   4. occurrence:2 落在第 2 处（Excel 的第 2 处在另一张表上，顺带验证跨表）；
//   5. fromStart：光标已经停在后面一处时，仍从文档开头数；
//   6. Excel：找不到时活动表与选中格不变（逐表扫描不切表）；隐藏表里的引文不算、不会被切过去；
//   7. 定位之后用户真的打字（键盘进编辑器），worker 照常报 modified、模型 isModified() 为 true——
//      证明定位用的「不记修改」闸关得回去，没漏到后面的真实编辑上（漏了自动保存就丢编辑）。
// 对照组（只在 Word 上跑）：旧路径 find_text_locations + set_selection 确实会让 worker 报 modified——
// 那就是走查里原件被重新导出的根因；这一项不成立说明根因判断错了。
//
// Run:  node tests/lowa-e2e/locator-no-write.mjs   (from frontend/; npm run test:lowa-locator-no-write)
// Env:  同 _boot.mjs（LOWA_ENGINE_DIR / LOWA_DIST_DIR / PUPPETEER_EXECUTABLE_PATH / LOWA_E2E_PORT）
import fs from 'node:fs'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const DEBUG = `debug_hide_sheet(p) {
  xModel.getSheets().getByName(p.name).setPropertyValue('IsVisible', false);
  return { success: true };
},
debug_locate_state() {
  let m = null; try { m = !!xModel.isModified(); } catch (e) {}
  const out = { success: true, posts: MOD_POSTS, modified: m };
  try {
    if (isCalcDoc()) {
      const all = xModel.getSheets();
      out.hidden = [];
      for (let i = 0; i < all.getCount(); i++) if (!all.getByIndex(i).getPropertyValue('IsVisible')) out.hidden.push(String(all.getByIndex(i).getName()));
      const s = activeCalcSelection();
      out.sheet = s.sheetName; out.cell = s.cellName;
      try { out.text = String(xModel.getSheets().getByName(s.sheetName).getCellRangeByName(s.cellName).getString()); } catch (e) {}
    } else if (isImpressDoc()) {
      out.slide = activeImpressContext().slideNumber;
      let sel = ctrl.getSelection();
      if (sel && sel.getCount && sel.getCount() > 0) sel = sel.getByIndex(0);
      try { out.text = shapeText(sel); } catch (e) {}
    } else {
      out.text = String(ctrl.getViewCursor().getString());
    }
  } catch (e) { out.err = String(e && e.message || e); }
  return out;
},`

preflight()
const server = await startServer({ patchServed(url, bytes) {
  if (url === '/office_thread.js') {
    const source = bytes.toString()
    for (const anchor of ['function installModifyListener(model) {', "if (modifiedNow) { editGen++; post('modified'); }", "if (!exportInFlight && xModel.isModified()) post('modified');", 'const EXEC = {']) {
      if (!source.includes(anchor)) throw new Error('office_thread.js 里找不到 ' + anchor)
    }
    return Buffer.from(source
      .replace('function installModifyListener(model) {', 'let MOD_POSTS = 0;\nfunction installModifyListener(model) {')
      .replace("if (modifiedNow) { editGen++; post('modified'); }", "if (modifiedNow) { editGen++; MOD_POSTS++; post('modified'); }")
      .replace("if (!exportInFlight && xModel.isModified()) post('modified');", "if (!exportInFlight && xModel.isModified()) { MOD_POSTS++; post('modified'); }")
      .replace('const EXEC = {', 'const EXEC = {\n' + DEBUG))
  }
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_locate_state","debug_hide_sheet"'))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
let passed = 0, failed = 0
function check(label, cond, detail) {
  if (cond) { passed++; console.log('  PASS ' + label) }
  else { failed++; console.log('  FAIL ' + label + (detail ? '  [' + detail + ']' : '')) }
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const read = (file) => Array.from(fs.readFileSync(new URL(file, import.meta.url)))
// 宿主自动保存的空闲防抖是 2.5s（LibreOfficeEditor onDocModified），多等一截
const PAST_AUTOSAVE_MS = 3500

try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  const state = () => exec('debug_locate_state')
  const must = async (a, p) => { const r = await exec(a, p); if (!r || r.success === false) throw new Error(a + ': ' + JSON.stringify(r)); return r }
  // 在页内导出再重新装载：得到一份内容已知、刚打开、未修改的文档（与用户点开文件同一状态）
  const reopen = (name) => page.evaluate(async (n) => {
    const ex = window.__loExecutor
    const out = await ex.executeCommand('export_document', { name: n })
    if (!out || !out.success) return { success: false, step: 'export', out }
    return ex.executeCommand('load_document', { name: n, bytes: out.bytes, authorName: '测试用户' })
  }, name)
  // 宿主 consumeLocator 发的就是这一条
  const locate = (quote, occurrence) => exec('find_navigate', { keyword: quote, direction: 'next', fromStart: true, occurrence })

  async function assertLocateClean(label, quote, occurrence, expect) {
    const before = await state()
    const r = await locate(quote, occurrence)
    check(label + '：找到引文', r && r.found === true, JSON.stringify(r))
    await sleep(PAST_AUTOSAVE_MS)
    const after = await state()
    check(label + '：没向宿主报 modified（不会触发自动保存）', after.posts === before.posts, JSON.stringify({ before: before.posts, after: after.posts }))
    check(label + '：模型未被标成已修改', after.modified === false, String(after.modified))
    expect(after, r)
    return after
  }

  // 定位之后用户真的动手：键盘进编辑器的输入层（与用户按键同一条路），过了防抖窗口 worker 必须报过 modified
  async function assertUserEditStillCounts(label, keys) {
    const before = await state()
    await page.focus('[data-lo-ime]')
    for (const k of keys) {
      if (k.press) await page.keyboard.press(k.press)
      else await page.keyboard.type(k.type)
      await sleep(400) // 输入层把按键转给引擎
    }
    await exec('get_doc_kind') // office 线程是串行的：上面的按键都已处理
    await sleep(PAST_AUTOSAVE_MS)
    const after = await state()
    check(label + '：定位后的真实编辑照常向宿主报 modified（会自动保存）', after.posts > before.posts, JSON.stringify({ before: before.posts, after: after.posts }))
    check(label + '：定位后的真实编辑让模型成为已修改', after.modified === true, String(after.modified))
  }

  // ── Word ──────────────────────────────────────────────────────────────────
  console.log('\n[Word] docx')
  const QW = '甲方应于十日内付款'
  await must('load_document', { name: 'template.docx', bytes: read('../../../docs/template.docx'), authorName: '测试用户' })
  await must('insert_at_cursor', { text: 'ALPHA 甲方应于十日内付款（第一处）。BETA 乙方交货。GAMMA 甲方应于十日内付款（第二处）。' })
  const rw = await reopen('locator-no-write.docx')
  check('准备：Word 重开成功', rw && rw.success !== false, JSON.stringify(rw && rw.message))
  const w0 = await state()
  check('准备：刚打开未修改', w0.modified === false, JSON.stringify(w0))
  await assertLocateClean('Word 第 1 处', QW, undefined, (s) => check('Word：选中的就是引文', s.text === QW, JSON.stringify(s.text)))
  // 光标现在停在第 1 处（选区）；occurrence:2 要落到第 2 处
  await assertLocateClean('Word occurrence:2', QW, 2, (s, r) => {
    check('Word occurrence:2：落在第 2 处', r.index === 2 && r.total === 2, JSON.stringify(r))
    check('Word occurrence:2：选中的就是引文', s.text === QW, JSON.stringify(s.text))
  })
  // 光标停在第 2 处，fromStart 不带 occurrence 要回到第 1 处（不是「下一个」绕回）
  await assertLocateClean('Word fromStart', QW, undefined, (s, r) => check('Word fromStart：从开头数回到第 1 处', r.index === 1, JSON.stringify(r)))
  const wMiss = await locate('这句话文档里没有', undefined)
  check('Word：找不到时如实回 found:false', wMiss && wMiss.success === true && wMiss.found === false, JSON.stringify(wMiss))
  const wOcc = await locate(QW, 9)
  check('Word：occurrence 超出实际处数，落第 1 处并标 occurrenceMissing', wOcc && wOcc.index === 1 && wOcc.occurrenceMissing === true, JSON.stringify(wOcc))
  await assertUserEditStillCounts('Word', [{ type: 'Z' }])
  // 对照组要从未修改的文档起步
  const rw2 = await reopen('locator-no-write-2.docx')
  check('准备：Word 对照前重开成功', rw2 && rw2.success !== false && (await state()).modified === false, JSON.stringify(rw2 && rw2.message))

  console.log('\n[Word 对照] 旧路径 find_text_locations + set_selection')
  const c0 = await state()
  const old = await exec('find_text_locations', { keyword: QW })
  const first = old && old.matches && old.matches[0]
  if (first && first.anchorId) await exec('set_selection', { anchor: first.anchorId })
  await sleep(PAST_AUTOSAVE_MS)
  const c1 = await state()
  console.log('  对照：modified 上报 ' + c0.posts + ' → ' + c1.posts + '，isModified ' + c0.modified + ' → ' + c1.modified + '，锚点 ' + (first && first.anchorId))
  check('对照：旧路径插锚点书签后 worker 报了 modified / 模型已修改（走查里原件被改写的根因）',
    c1.posts > c0.posts || c1.modified === true, JSON.stringify({ before: c0, after: c1 }))

  // ── Excel ─────────────────────────────────────────────────────────────────
  console.log('\n[Excel] xlsx（第 2 处在另一张表）')
  const QX = 'ZQ-违约金-7731'
  await must('load_document', { name: 'case-ledger.xlsx', bytes: read('../../../scripts/eval/fixtures/case-ledger.xlsx'), authorName: '测试用户' })
  await must('sheet_write_cells', { sheet: '0', startCell: 'H2', rows: [['第一处 ' + QX]] })
  await must('sheet_manage_sheets', { op: 'add', name: 'LocatorSecond' })
  await must('sheet_write_cells', { sheet: 'LocatorSecond', startCell: 'B3', rows: [['第二处 ' + QX]] })
  // 隐藏表排在两处之间：要是隐藏表也被查，occurrence:2 就会落进它
  await must('sheet_manage_sheets', { op: 'add', name: 'LocatorHidden', position: 1 })
  await must('sheet_write_cells', { sheet: 'LocatorHidden', startCell: 'A1', rows: [['隐藏表里的 ' + QX]] })
  await must('sheet_select_range', { sheet: '0', range: 'A1' })
  await must('debug_hide_sheet', { name: 'LocatorHidden' })
  const rx = await reopen('locator-no-write.xlsx')
  check('准备：Excel 重开成功', rx && rx.success !== false, JSON.stringify(rx && rx.message))
  const x0 = await state()
  check('准备：刚打开未修改', x0.modified === false, JSON.stringify(x0))
  check('准备：隐藏表重开后仍隐藏', Array.isArray(x0.hidden) && x0.hidden.includes('LocatorHidden'), JSON.stringify(x0.hidden))
  // 找不到：逐表扫完后用户仍在原表原格（旧实现每扫一张表切一次活动表，最后停在最后一张表）
  const xMiss = await locate('这句话表格里没有', undefined)
  const x1 = await state()
  check('Excel：找不到时如实回 found:false', xMiss && xMiss.success === true && xMiss.found === false, JSON.stringify(xMiss))
  check('Excel：找不到时活动表与选中格不变', x1.sheet === x0.sheet && x1.cell === x0.cell, JSON.stringify({ before: [x0.sheet, x0.cell], after: [x1.sheet, x1.cell] }))
  check('Excel：找不到时也没报 modified', x1.posts === x0.posts && x1.modified === false, JSON.stringify(x1))
  await assertLocateClean('Excel 第 1 处', QX, undefined, (s, r) => {
    check('Excel：选中 H2 且单元格含引文', s.cell === 'H2' && String(s.text).includes(QX), JSON.stringify(s))
    check('Excel：隐藏表里的那处不计数', r.total === 2, JSON.stringify(r))
  })
  await assertLocateClean('Excel occurrence:2', QX, 2, (s, r) => {
    check('Excel occurrence:2：跨表落到 LocatorSecond!B3', s.sheet === 'LocatorSecond' && s.cell === 'B3' && String(s.text).includes(QX), JSON.stringify({ s, r }))
  })
  await assertLocateClean('Excel fromStart', QX, undefined, (s) => {
    check('Excel fromStart：当前停在第二张表，仍回到第一张表 H2', s.cell === 'H2' && s.sheet !== 'LocatorSecond', JSON.stringify(s))
  })
  const xOcc3 = await locate(QX, 3)
  const x2 = await state()
  check('Excel：occurrence:3（只有隐藏表里还有一处）不进隐藏表', xOcc3 && xOcc3.occurrenceMissing === true && x2.sheet !== 'LocatorHidden', JSON.stringify({ xOcc3, sheet: x2.sheet }))
  await assertUserEditStillCounts('Excel', [{ type: 'Z' }, { press: 'Enter' }])

  // ── PPT ───────────────────────────────────────────────────────────────────
  console.log('\n[PPT] pptx（第 2 处在第 2 页）')
  const QP = 'ZQ-引文-5521'
  await must('load_document', { name: 'impress-smoke.pptx', bytes: read('./fixtures/impress-smoke.pptx'), authorName: '测试用户' })
  const second = await exec('slide_get_page', { slideNumber: 2 })
  if (!second || second.success === false) await must('slide_add_page', {})
  await must('slide_add_text_box', { slideNumber: 1, text: '第一处 ' + QP, left: 40, top: 300, width: 300, height: 40 })
  await must('slide_add_text_box', { slideNumber: 2, text: '第二处 ' + QP, left: 40, top: 300, width: 300, height: 40 })
  await must('slide_goto', { slideNumber: 1 })
  const rp = await reopen('locator-no-write.pptx')
  check('准备：PPT 重开成功', rp && rp.success !== false, JSON.stringify(rp && rp.message))
  const p0 = await state()
  check('准备：刚打开未修改', p0.modified === false, JSON.stringify(p0))
  await assertLocateClean('PPT 第 1 处', QP, undefined, (s, r) => {
    check('PPT：第 1 页、选中含引文的形状', r.slideNumber === 1 && s.slide === 1 && String(s.text).includes(QP), JSON.stringify({ s, r }))
  })
  await assertLocateClean('PPT occurrence:2', QP, 2, (s, r) => {
    check('PPT occurrence:2：跳到第 2 页、选中含引文的形状', r.slideNumber === 2 && s.slide === 2 && String(s.text).includes(QP), JSON.stringify({ s, r }))
  })
  await assertLocateClean('PPT fromStart', QP, undefined, (s, r) => {
    check('PPT fromStart：回到第 1 页', r.slideNumber === 1 && s.slide === 1, JSON.stringify({ s, r }))
  })
  await assertUserEditStillCounts('PPT', [{ press: 'Delete' }])
} catch (e) {
  failed++
  console.log('  FAIL 运行异常: ' + (e && e.stack || e))
} finally {
  await browser.close()
  server.close()
}
console.log(`\nlocator-no-write: ${passed} passed, ${failed} failed`)
process.exit(failed ? 1 : 0)
