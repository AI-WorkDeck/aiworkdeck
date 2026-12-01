// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 长文档 AI 批注后的审阅窗格（dev-board#1903）：约 300 页合同（每条一页、显式分页），
// AI 用 find_text_locations + add_comment 在前、中、后几页留批注，之后审阅窗格不该停在
// 「审阅更新失败」或「部分审阅条目暂未显示」上——Writer 在空闲里把远页排完以后，
// 每一条批注都要有卡片，提示要自己消失。
//
// Run:  npm run test:lowa-long-doc-review     (from frontend/)
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

preflight()
// 故障注入：让接下来 N 次 get_review_layout 失败（模拟排在长命令之后超时），看提示能否自愈
const server = await startServer({ patchServed(url, bytes) {
  if (url === '/office_thread.js') {
    let source = bytes.toString()
    const patch = (from, to) => {
      if (source.split(from).length !== 2) throw new Error('long-doc-review probe anchor not unique: ' + from)
      source = source.replace(from, to)
    }
    patch('get_review_layout(p) { return reviewLayout(p); },',
      'get_review_layout(p) { if (self.__failReviewLayout > 0) { self.__failReviewLayout--; return { success: false, message: "injected" }; } return reviewLayout(p); },')
    patch('const EXEC = {', 'const EXEC = { debug_fail_review_layout(p) { self.__failReviewLayout = Number(p.count) || 0; return { success: true }; },')
    return Buffer.from(source)
  }
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, match => match + ',"debug_fail_review_layout"'))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
try {
  const page = await openEditor(browser, { viewport: { width: 1600, height: 1000 } })
  page.on('pageerror', (e) => console.error('PAGE ERROR:', e.message))
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.equal(r?.success, true, a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

  // ---------- 合成合同：300 条，每条一页（共 299 个显式分页符），约 18 万字 ----------
  const run = (t) => `<w:r><w:t xml:space="preserve">${t}</w:t></w:r>`
  const filler = '双方确认，本条项下的权利义务依照本协议约定履行，任何一方不得以口头方式变更，未尽事宜由双方另行书面协商确定，协商不成的，按照本协议争议解决条款处理。'
  const paras = []
  for (let n = 1; n <= 300; n++) {
    const brk = n > 1 ? '<w:r><w:br w:type="page"/></w:r>' : ''
    paras.push(`<w:p>${brk}${run('第' + n + '条 条款' + n)}</w:p>`)
    for (let k = 1; k <= 7; k++) {
      const marker = k === 1 ? '第' + n + '.1条约定事项。' : ''
      // 每 10 条有一处既有修订（合同往来稿的常态）：默认内联视图不给修订画卡片
      const redline = k === 3 && n % 10 === 0
        ? `<w:del w:id="${90000 + n}" w:author="对方律师" w:date="2026-11-20T08:00:00Z"><w:r><w:delText>三十日</w:delText></w:r></w:del><w:ins w:id="${80000 + n}" w:author="对方律师" w:date="2026-11-20T08:00:00Z">${run('十五日')}</w:ins>`
        : ''
      paras.push(`<w:p>${run(n + '.' + k + ' ' + marker + filler)}${redline}${run(filler.slice(0, 20))}</w:p>`)
    }
  }
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
  zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  zip.file('word/document.xml', `<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>${paras.join('')}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>`)
  await ok('load_document', { name: '长合同-300页.docx', bytes: Array.from(await zip.generateAsync({ type: 'uint8array' })) })
  await ok('set_chrome', { all: false })
  assert.equal((await ok('set_revision_view', {})).mode, 'all', '用户默认的「全部修订」内联视图')
  const stats = await ok('get_document_stats').catch(() => null)
  if (stats) console.log('stats', JSON.stringify(stats).slice(0, 200))

  // ---------- AI 留批注：与 doc_add_comment 同一对原语 ----------
  const targets = [20, 150, 250, 265, 280, 290, 297]
  for (const n of targets) {
    const loc = await ok('find_text_locations', { keyword: '第' + n + '.1条约定事项' })
    const anchor = loc.locations?.[0]?.anchorId || loc.hits?.[0]?.anchorId || loc.matches?.[0]?.anchorId
    assert.ok(anchor, 'anchor for 第' + n + '条: ' + JSON.stringify(loc).slice(0, 300))
    await ok('add_comment', { anchor, comment: 'AI 审阅意见：第' + n + '条需核对。' })
  }
  const listed = await ok('list_comments', { limit: 500, locate: false })
  assert.equal(listed.count, targets.length, '批注应全部写入')

  // ---------- 观察审阅窗格 60 秒（不滚动、不打字：AI 写完以后用户就在看） ----------
  const samples = []
  const start = Date.now()
  while (Date.now() - start < 60000) {
    const s = await page.evaluate(() => {
      const n = document.querySelector('.awd-rb-notice')
      return { notice: n && !n.hidden ? n.querySelector('.awd-rb-notice-text').textContent : '', cards: document.querySelectorAll('.awd-rb-card').length }
    })
    const layout = await exec('get_review_layout', { fresh: false })
    samples.push({ t: Date.now() - start, ...s, ok: layout?.success, pending: layout?.pending, unread: layout?.unread, items: layout?.items?.length, truncated: layout?.truncated, msg: layout?.success ? undefined : layout?.message })
    await sleep(2000)
  }
  console.log(JSON.stringify(samples))
  const last = samples[samples.length - 1]
  assert.ok(samples.every(s => s.ok), 'get_review_layout 不该失败：' + JSON.stringify(samples.filter(s => !s.ok)[0]))
  assert.equal(last.cards, targets.length, '每条 AI 批注都应有卡片：' + JSON.stringify(last))
  // 防空断言：远页上确有修订没拿到几何——这正是旧口径把它算成「缺卡片」的前提
  const revisions = (await ok('list_revisions', { limit: 500, locate: false })).count
  assert.ok(last.items < targets.length + revisions, '前提：应有修订落在未排版的远页上（items=' + last.items + '，修订 ' + revisions + '）')
  assert.equal(last.notice, '', '内联视图下修订不画卡片，卡片全在却仍显示「' + last.notice + '」（dev-board#1903）')

  // ---------- 一次读失败（排在长命令后超时）不该让「审阅更新失败」一直挂着 ----------
  await ok('debug_fail_review_layout', { count: 2 })
  const loc = await ok('find_text_locations', { keyword: '第100.1条约定事项' })
  await ok('add_comment', { anchor: loc.locations?.[0]?.anchorId || loc.hits?.[0]?.anchorId || loc.matches?.[0]?.anchorId, comment: 'AI 审阅意见：第100条需核对。' })
  const notices = []
  const failStart = Date.now()
  while (Date.now() - failStart < 20000) {
    notices.push(await page.evaluate(() => { const n = document.querySelector('.awd-rb-notice'); return n && !n.hidden ? n.querySelector('.awd-rb-notice-text').textContent : '' }))
    await sleep(500)
  }
  console.log('notices after injected failures', JSON.stringify(notices))
  assert.ok(notices.some(n => n.includes('审阅更新失败')), '前提：注入的失败应当让提示出现过')
  assert.equal(notices[notices.length - 1], '', '读失败后应自行重试并清掉提示，20 秒后仍显示「' + notices[notices.length - 1] + '」')
  assert.equal(await page.evaluate(() => document.querySelectorAll('.awd-rb-card').length), targets.length + 1, '重试成功后新批注也有卡片')
  console.log('PASS 300 页合同：AI 批注后卡片齐全、无误报「部分审阅条目暂未显示」；读失败后自愈')
} finally {
  await browser.close()
  await new Promise((r) => server.close(r))
}
