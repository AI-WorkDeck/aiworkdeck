// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「审合同并修订」任务卡（dev-board#2460 方案 B 流程一第 1 步）：真 ChatInterface，合成的文件与 HTTP。
import assert from 'node:assert/strict'
import { readFileSync, mkdirSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import puppeteer from 'puppeteer-core'

const root = fileURLToPath(new URL('../../', import.meta.url))
const fixture = fileURLToPath(new URL('./', import.meta.url))
const shots = process.env.SHOT_DIR || '/tmp/review-task-ui'
mkdirSync(shots, { recursive: true })
const source = readFileSync(`${root}src/App.vue`, 'utf8')
const tokens = source.slice(source.indexOf("html,\nhtml[data-theme='light']"), source.indexOf('</style>', source.indexOf("html,\nhtml[data-theme='light']")))
const server = await createServer({ configFile: false, root: fixture, plugins: [vue()], resolve: { alias: { '@': `${root}src` }, dedupe: ['vue'] }, server: { host: '127.0.0.1', port: 0, fs: { allow: [root] } } })
await server.listen()
const browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const page = await browser.newPage()
const errors = []
page.on('pageerror', e => errors.push(e.message))

const NDA = '保密协议\n甲方（披露方）：东岳电子科技股份有限公司\n乙方（接收方）：星河精密制造（苏州）有限公司\n鉴于双方拟就合作进行洽谈……\n甲方（盖章）：　　　　乙方（盖章）：'
const SOURCE = '东岳电子-保密协议-对方稿.docx'
const FILES = [{ id: 7, name: SOURCE, parentId: 3, isFolder: false }, { id: 8, name: '备忘.pdf', parentId: 3, isFolder: false }, { id: 3, name: '合同', parentId: null, isFolder: true }]
const sleep = ms => new Promise(r => setTimeout(r, ms))
const text = sel => page.$eval(sel, el => el.innerText.trim())
const panel = name => page.$eval('.chat-interface', el => { const r = el.getBoundingClientRect(); return { x: r.x, y: r.y, width: r.width, height: r.height } }).then(r => page.screenshot({ path: `${shots}/${name}.png`, clip: { x: r.x, y: r.y, width: r.width, height: Math.min(r.height, 640) } }))

async function load({ query = '', lang = 'zh-CN', theme = 'light', width = 380, activeTab = { id: '7', name: SOURCE, fileType: 'docx' }, files = FILES, texts = { 7: NDA } } = {}) {
  await page.setViewport({ width, height: 820, deviceScaleFactor: 2 })
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/?lang=${lang}${query}`)
  await page.waitForFunction(() => window.ready)
  await page.addStyleTag({ content: `${tokens}\nhtml,body,#app{margin:0;height:100%;font-family:system-ui;}*{box-sizing:border-box;}view,scroll-view{display:block;}text{display:inline;}#app{height:100dvh;}` })
  await page.evaluate(({ theme, activeTab, files, texts }) => {
    document.documentElement.dataset.theme = theme
    window.projectFiles = files
    window.fileTexts = texts
    window.copyCalls = []; window.renameCalls = []; window.openedFiles = []; window.chatPosts = []
    window.copyFails = false; window.autoOpenFiles = true
    window.copyDelayMs = 0; window.renameFailsOnce = false; window.chatRefuse = false
    window.folderCalls = []; window.cleanCalls = []; window.cleanFails = false
    window.chatFixtureProps.activeTab = activeTab
    window.chat.loadMessages('synthetic-empty', [])
  }, { theme, activeTab, files, texts })
  await page.waitForSelector('[data-home-task="review"]')
}
const openCard = async () => {
  await page.click('[data-home-task="review"]')
  await page.waitForSelector('.review-card')
}
const startDisabled = () => page.$eval('.review-start', el => el.disabled)

try {
  // 1. 打开了对方稿：读出两方，只提示不代选，没选不能开始
  await load()
  await openCard()
  await page.waitForSelector('[data-party="1"]')
  assert.equal(await text('.review-title'), '审《东岳电子-保密协议-对方稿》')
  assert.deepEqual(await page.$$eval('[data-party]', els => els.map(e => e.innerText.trim())), ['甲方 · 东岳电子（披露方）', '乙方 · 星河精密（接收方）'])
  assert.deepEqual(await page.$$eval('[data-party]', els => els.map(e => e.getAttribute('aria-pressed'))), ['false', 'false'], '不替律师选')
  assert.match(await text('.review-card'), /可能是乙方。请点一下确认。/)
  assert.match(await text('.review-card'), /修改写进新文件“东岳电子-保密协议-我方修订v1.docx”，对方稿不动。/)
  assert.equal(await page.$eval('[data-commercial="suggest"]', el => el.getAttribute('aria-pressed')), 'true', '默认只提建议')
  assert.equal(await startDisabled(), true)
  assert.match(await text('.review-actions'), /先选我们代表哪一方/)
  assert.equal(await page.$eval('.review-start', el => getComputedStyle(el).borderStyle), 'dashed', '不可点是虚线')
  await panel('review-light-initial')

  // 2. 键盘：卡片一打开就接住焦点，Esc 直接能关，焦点回到「审合同并修订」
  assert.equal(await page.evaluate(() => document.activeElement.classList.contains('review-card')), true, 'focus lands in the card')
  await page.keyboard.press('Escape')
  await page.waitForFunction(() => !document.querySelector('.review-card'))
  await page.waitForFunction(() => document.activeElement && document.activeElement.dataset.homeTask === 'review')
  await openCard()
  await page.waitForSelector('[data-party="1"]')
  // Tab 走到选项，空格选中；Esc 关卡片回到常用任务
  const box = sel => page.$eval(sel, el => { const r = el.getBoundingClientRect(); return [Math.round(r.x), Math.round(r.y), Math.round(r.width)] })
  const before = { chip: await box('[data-party="1"]'), start: await box('.review-start') }
  await page.focus('[data-party="0"]')
  await page.keyboard.press('Tab')
  assert.equal(await page.evaluate(() => document.activeElement.dataset.party), '1')
  await page.keyboard.press('Space')
  assert.equal(await page.$eval('[data-party="1"]', el => el.getAttribute('aria-pressed')), 'true')
  assert.deepEqual({ chip: await box('[data-party="1"]'), start: await box('.review-start') }, before, '选中不改布局')
  assert.equal(await startDisabled(), false)
  assert.equal(await page.$eval('.review-hint-done', el => getComputedStyle(el).visibility), 'hidden', '选了以后提示隐去（留位置不跳）')
  await panel('review-light-picked-focus')
  await page.keyboard.press('Escape')
  await page.waitForFunction(() => !document.querySelector('.review-card'))
  assert.ok(await page.$('[data-home-task="review"]'))

  // 3. 开始：复制到同一文件夹、改名 v1、打开副本，再带着立场与分界、合同审查工作流发出去
  await openCard()
  await page.waitForSelector('[data-party="1"]')
  await page.click('[data-party="1"]')
  await page.click('.review-start')
  await page.waitForFunction(() => window.chatPosts.length > 0, { timeout: 10000 })
  const state = await page.evaluate(() => ({ copy: window.copyCalls, rename: window.renameCalls, opened: window.openedFiles, post: window.chatPosts[0] }))
  assert.deepEqual(state.copy, [{ fileIds: [7], targetParentId: 3 }])
  assert.equal(state.rename[0].data.name, '东岳电子-保密协议-我方修订v1.docx')
  assert.deepEqual(state.opened, [{ name: '东岳电子-保密协议-我方修订v1.docx', fileId: '901' }])
  assert.ok(state.post.skillIds.includes('contract-review'), JSON.stringify(state.post.skillIds))
  assert.match(state.post.message, /审阅“东岳电子-保密协议-我方修订v1.docx”/)
  assert.match(state.post.message, /“东岳电子-保密协议-对方稿.docx”不动/)
  assert.match(state.post.message, /我方是乙方星河精密制造（苏州）有限公司（接收方）/)
  assert.match(state.post.message, /文档里一律不改/)
  assert.match(state.post.message, /返还期限/)
  assert.equal(await page.$('.review-card'), null, '发出后卡片收起')
  // 气泡只显示一句人话，长指令只给模型
  await page.waitForFunction(() => /审阅“东岳电子-保密协议-我方修订v1.docx”。我方：乙方 · 星河精密（接收方）。商业条款只提建议。/.test(document.querySelector('.chat-interface').innerText))
  assert.doesNotMatch(await text('.chat-interface'), /立场已经确定/)
  assert.match(state.post.message, /立场已经确定/)

  // 4. 可以直接改
  await load()
  await openCard()
  await page.waitForSelector('[data-party="0"]')
  await page.click('[data-party="0"]')
  await page.click('[data-commercial="edit"]')
  await page.click('.review-start')
  await page.waitForFunction(() => window.chatPosts.length > 0, { timeout: 10000 })
  const editMsg = await page.evaluate(() => window.chatPosts[0].message)
  assert.match(editMsg, /商业条款可以直接修订/)
  assert.doesNotMatch(editMsg, /一律不改/)

  // 5. 没打开文档：先选审哪一份，只列 Word
  await load({ activeTab: null })
  await openCard()
  await page.waitForSelector('.review-file')
  assert.equal(await text('.review-title'), '审合同并修订')
  assert.deepEqual(await page.$$eval('.review-file', els => els.map(e => e.innerText.trim())), [SOURCE])
  await panel('review-light-pick-file')
  await page.click('.review-file')
  await page.waitForSelector('[data-party="1"]')

  // 6. 项目里没有 Word 文件
  await load({ activeTab: null, files: [FILES[1]] })
  await openCard()
  await page.waitForFunction(() => /这个项目里还没有 Word 文件/.test(document.querySelector('.review-card')?.innerText || ''))

  // 7. 首页读不出当事人：自己写
  await load({ texts: { 7: '一份没有当事人行的文件' } })
  await openCard()
  await page.waitForSelector('.review-input')
  assert.equal(await startDisabled(), true)
  await page.type('.review-input input, input.review-input', '乙方，接收方')
  await page.waitForFunction(() => !document.querySelector('.review-start').disabled)
  await page.click('.review-start')
  await page.waitForFunction(() => window.chatPosts.length > 0, { timeout: 10000 })
  assert.match(await page.evaluate(() => window.chatPosts[0].message), /我方是乙方，接收方。/)
  await page.waitForFunction(() => /我方：乙方，接收方。/.test(document.querySelector('.chat-interface').innerText))

  // 8. 复制失败：说清对方稿没动，可以再点
  await load()
  await page.evaluate(() => { window.copyFails = true })
  await openCard()
  await page.waitForSelector('[data-party="1"]')
  await page.click('[data-party="1"]')
  await page.click('.review-start')
  await page.waitForSelector('.review-error')
  assert.match(await text('.review-error'), /没能建出“东岳电子-保密协议-我方修订v1.docx”。对方稿没动/)
  assert.equal(await startDisabled(), false)
  assert.equal(await page.evaluate(() => window.chatPosts.length), 0)
  await panel('review-light-error')

  // 9. 副本没能打开：不发（否则会在对方稿上改），再点沿用同一份副本
  await load()
  await page.evaluate(() => { window.autoOpenFiles = false })
  await openCard()
  await page.waitForSelector('[data-party="1"]')
  await page.click('[data-party="1"]')
  await page.click('.review-start')
  await page.waitForSelector('.review-error', { timeout: 20000 })
  assert.match(await text('.review-error'), /已建出“东岳电子-保密协议-我方修订v1.docx”，但没能打开/)
  assert.equal(await page.evaluate(() => window.chatPosts.length), 0, '没切到副本不发')
  await page.evaluate(() => { window.autoOpenFiles = true })
  await page.click('.review-start')
  await page.waitForFunction(() => window.chatPosts.length > 0, { timeout: 10000 })
  assert.equal(await page.evaluate(() => window.copyCalls.length), 1, '沿用已建的副本')

  // 11. 正在准备时关掉卡片：就此取消，不发消息
  await load()
  await page.evaluate(() => { window.copyDelayMs = 800 })
  await openCard(); await page.waitForSelector('[data-party="1"]'); await page.click('[data-party="1"]')
  await page.click('.review-start')
  await page.waitForFunction(() => /正在准备/.test(document.querySelector('.review-start')?.innerText || ''))
  await page.click('.review-close')
  await sleep(1500)
  assert.equal(await page.evaluate(() => window.chatPosts.length), 0, 'closing cancels the review')
  assert.equal(await page.evaluate(() => window.openedFiles.length), 0, 'the copy is not opened after cancel')
  assert.equal(await page.$('.review-card'), null)

  // 12. 双击开始只建一份副本、只发一次
  await load()
  await openCard(); await page.waitForSelector('[data-party="1"]'); await page.click('[data-party="1"]')
  await page.click('.review-start', { clickCount: 2 })
  await page.waitForFunction(() => window.chatPosts.length > 0, { timeout: 10000 })
  await sleep(300)
  assert.equal(await page.evaluate(() => window.copyCalls.length), 1)
  assert.equal(await page.evaluate(() => window.chatPosts.length), 1)

  // 13. 改名失败：再点沿用已建的副本，只补改名
  await load()
  await page.evaluate(() => { window.renameFailsOnce = true })
  await openCard(); await page.waitForSelector('[data-party="1"]'); await page.click('[data-party="1"]')
  await page.click('.review-start')
  await page.waitForSelector('.review-error')
  await page.click('.review-start')
  await page.waitForFunction(() => window.chatPosts.length > 0, { timeout: 10000 })
  assert.equal(await page.evaluate(() => window.copyCalls.length), 1, 'no orphan copy')
  assert.equal(await page.evaluate(() => window.renameCalls.length), 2)

  // 14. 消息被拒（如额度用完）：对话里说清原因，长指令不进输入框；回到新对话，卡片带着选择和错误还在，再点沿用副本
  await load()
  await page.evaluate(() => { window.chatRefuse = true })
  await openCard(); await page.waitForSelector('[data-party="1"]'); await page.click('[data-party="1"]')
  await page.click('.review-start')
  await page.waitForFunction(() => /AI 额度已用完/.test(document.querySelector('.chat-interface').innerText), { timeout: 10000 })
  assert.doesNotMatch(await text('.chat-interface'), /立场已经确定/)
  assert.equal(await page.evaluate(() => [...document.querySelectorAll('.chat-interface [contenteditable]')].map(e => e.innerText.trim()).join('')), '', 'the instruction never lands in the input')
  await panel('review-light-send-refused')
  await page.evaluate(() => { window.chatRefuse = false; window.chat.loadMessages('synthetic-empty', []) })
  await page.waitForSelector('.review-error')
  assert.match(await text('.review-error'), /“东岳电子-保密协议-我方修订v1.docx”已建好，但消息没发出去/)
  assert.equal(await page.$eval('[data-party="1"]', el => el.getAttribute('aria-pressed')), 'true', 'choices kept')
  await page.click('.review-start')
  await page.waitForFunction(() => window.chatPosts.length > 1, { timeout: 10000 })
  assert.equal(await page.evaluate(() => window.copyCalls.length), 1)

  // 15. 本地模型改不了文档：不能开始，说清原因，不建副本
  await load({ query: '&provider=local' })
  await openCard(); await page.waitForSelector('[data-party="1"]'); await page.click('[data-party="1"]')
  await page.waitForFunction(() => /本地模型改不了文档/.test(document.querySelector('.review-actions')?.innerText || ''))
  assert.equal(await startDisabled(), true)
  assert.equal(await page.evaluate(() => window.copyCalls.length), 0)
  await panel('review-light-local-model')

  // 16. 结果卡：一句总结、需要你定（采纳 / 不改）、先问客户、导出对外稿（修订稿 + 清洁稿进「对外」）
  const REPORT = '已按乙方立场审完。\n\n**已完成修订（含批注）**\n1. 第一条 保密信息 — 已收窄。\n\n**需要你定（未改，仅建议）**\n\n'
    + '1. 第六条 违约金｜人民币伍佰万元｜赔偿直接损失，以伍拾万元为限｜与可能的损失相当\n'
    + '2. 第三条 保密期限｜永久有效｜一般信息五年；商业秘密保密至公开之日｜永久义务难以履行\n'
    + '3. 第八条 管辖｜甲方所在地人民法院｜被告住所地人民法院｜对双方对等\n\n说明：第五条改为授权代表。'
  const loadResult = async (opts = {}) => {
    await load(opts)
    await page.evaluate(() => localStorage.setItem('awd.reviewRuns.v1', JSON.stringify({ 'req-1': {
      projectId: '1', copyId: '901', copyName: '东岳电子-保密协议-我方修订v1.docx', sourceName: '东岳电子-保密协议-对方稿.docx',
      parentId: 3, startedAt: Date.now() - 128000, finishedAt: Date.now(), decisions: {}, exported: [] } })))
    await load(opts)
    await page.evaluate(report => window.chat.loadMessages('review-result', [
      { id: 'u1', role: 'USER', content: '审阅“东岳电子-保密协议-我方修订v1.docx”……（长指令）', displayContent: '审阅“东岳电子-保密协议-我方修订v1.docx”。我方：乙方 · 星河精密（接收方）。商业条款只提建议。', clientRequestId: 'req-1' },
      { id: 'a1', role: 'ASSISTANT', content: report },
    ]), REPORT)
    await page.waitForSelector('.review-result')
  }
  await loadResult()
  assert.match(await text('.result-summary'), /“东岳电子-保密协议-我方修订v1.docx”里没有改动。对方稿没动。用时 2 分 8 秒。/)
  assert.match(await text('.review-result'), /需要你定（3 项，文档里还没改）/)
  assert.equal(await page.$$eval('[data-decision]', els => els.length), 3)
  const answer = await page.$eval('.assistant-root-wrapper', el => el.innerText.replace(el.querySelector('.review-result').innerText, ''))
  assert.doesNotMatch(answer, /伍佰万元｜|需要你定（未改/, 'the answer no longer repeats the decision lines')
  assert.match(answer, /说明：第五条改为授权代表。/)
  await panel('result-light')
  await page.click('[data-decision="1"] [data-keep]')
  await page.waitForFunction(() => /✓ 不改/.test(document.querySelector('[data-decision="1"]').innerText))
  assert.match(await text('.review-result'), /需要你定（2 项/)
  await page.click('[data-copy-client]')
  const copied = await page.evaluate(() => window.copiedText)
  assert.match(copied, /^以下 2 项想先跟您确认：/)
  assert.match(copied, /第六条 违约金\n {3}现在：人民币伍佰万元\n {3}建议：赔偿直接损失，以伍拾万元为限/)
  assert.doesNotMatch(copied, /保密期限/, 'a kept item is not sent to the client')
  // 采纳：先切到我方修订稿，再只改这一条
  await page.click('[data-decision="0"] [data-adopt]')
  await page.waitForFunction(() => window.chatPosts.length > 0, { timeout: 10000 })
  const adopt = await page.evaluate(() => ({ post: window.chatPosts[0].message, opened: window.openedFiles }))
  assert.deepEqual(adopt.opened.at(-1), { name: '东岳电子-保密协议-我方修订v1.docx', fileId: '901' })
  assert.match(adopt.post, /只在“东岳电子-保密协议-我方修订v1.docx”里修订这一条/)
  assert.match(adopt.post, /第六条 违约金：现在是人民币伍佰万元；建议赔偿直接损失，以伍拾万元为限/)
  await page.waitForFunction(() => /采纳建议：第六条 违约金/.test(document.querySelector('.chat-interface').innerText))
  await page.waitForFunction(() => /✓ 已采纳/.test(document.querySelector('[data-decision="0"]')?.innerText || ''))
  // 刷新以后状态还在
  await load()
  await page.evaluate(report => window.chat.loadMessages('review-result', [
    { id: 'u1', role: 'USER', content: 'x', clientRequestId: 'req-1' }, { id: 'a1', role: 'ASSISTANT', content: report }]), REPORT)
  await page.waitForSelector('.review-result')
  assert.match(await text('[data-decision="0"]'), /✓ 已采纳/)
  assert.match(await text('[data-decision="1"]'), /✓ 不改/)
  // 导出：焦点落在「导出」，Esc 关闭；导出后结果卡列出两份
  await page.click('[data-export]')
  await page.waitForSelector('.export-dialog')
  assert.equal(await page.evaluate(() => document.activeElement && document.activeElement.hasAttribute('data-export-go')), true)
  assert.match(await text('.export-dialog'), /还有 1 项商业条款没定，导出稿里按原文保留。/)
  assert.match(await text('.export-dialog'), /东岳电子-保密协议-清洁稿\.docx/)
  assert.match(await text('.export-dialog'), /从“东岳电子-保密协议-我方修订v1.docx”导出，“东岳电子-保密协议-对方稿.docx”没有改过。/)
  // 勾选框是按钮（uni-app 的 input 不认 checkbox，真机上显示成文字「true」）：点一下取消、再点勾上
  assert.equal(await page.$eval('[data-export-clean]', el => el.tagName + ':' + el.getAttribute('aria-checked')), 'BUTTON:true')
  await page.click('[data-export-clean]')
  assert.equal(await page.$eval('[data-export-clean]', el => el.getAttribute('aria-checked')), 'false')
  await page.click('[data-export-clean]')
  assert.equal(await page.$eval('[data-export-clean]', el => el.getAttribute('aria-checked')), 'true')
  assert.doesNotMatch(await text('.export-dialog'), /true/)
  await panel('export-light')
  await page.keyboard.press('Escape')
  await page.waitForFunction(() => !document.querySelector('.export-dialog'))
  await page.click('[data-export]')
  await page.waitForSelector('[data-export-go]')
  await page.click('[data-export-go]')
  await page.waitForFunction(() => !document.querySelector('.export-dialog'), { timeout: 10000 })
  const exp = await page.evaluate(() => ({ folder: window.folderCalls, clean: window.cleanCalls, copy: window.copyCalls.at(-1) }))
  assert.deepEqual(exp.folder, [{ parentId: 3, name: '对外' }])
  assert.deepEqual(exp.copy, { fileIds: [901], targetParentId: 950 })
  assert.match(exp.clean[0].url, /\/files\/901\/clean-copy$/)
  assert.deepEqual(exp.clean[0].data, { parentId: 950, name: '东岳电子-保密协议-清洁稿.docx' })
  assert.match(await text('.result-exported'), /已导出 2 份到“对外”文件夹：\n?东岳电子-保密协议-我方修订v1.docx\n?东岳电子-保密协议-清洁稿.docx/)
  await panel('result-light-exported')
  // 清洁稿失败：对话框留着并说清楚
  await loadResult({ theme: 'dark' })
  await page.evaluate(() => { window.cleanFails = true })
  await page.click('[data-export]')
  await page.waitForSelector('[data-export-go]')
  await page.click('[data-export-go]')
  await page.waitForSelector('.export-error')
  assert.match(await text('.export-error'), /没能导出，请再试一次。/)
  await panel('export-dark-error')
  await page.evaluate(() => { window.cleanFails = false })
  await page.keyboard.press('Escape')
  await panel('result-dark')
  await loadResult({ lang: 'en-US', width: 320 })
  assert.match(await text('.result-summary'), /No edits in “东岳电子-保密协议-我方修订v1.docx”/)
  assert.ok(await page.$eval('.review-result', el => el.scrollWidth <= el.clientWidth + 1), 'no overflow at 320px')
  await panel('result-en-320')

  // 10. 深色、英文、窄栏
  await load({ theme: 'dark' })
  await openCard(); await page.waitForSelector('[data-party="1"]'); await page.click('[data-party="1"]')
  await panel('review-dark-picked')
  await load({ lang: 'en-US', width: 320 })
  await openCard(); await page.waitForSelector('[data-party="1"]')
  assert.equal(await text('.review-title'), 'Review “东岳电子-保密协议-对方稿”')
  assert.match(await text('.review-card'), /东岳电子-保密协议-我方修订v1\.docx/, 'a Chinese file keeps a Chinese suffix in the English UI')
  const overflow = await page.$eval('.review-card', el => el.scrollWidth - el.clientWidth)
  assert.ok(overflow <= 1, `no horizontal overflow at 320px (${overflow})`)
  await panel('review-en-320')
  await load({ lang: 'en-US', theme: 'dark', width: 320 })
  await openCard(); await page.waitForSelector('[data-party="1"]')
  await panel('review-en-dark-320')

  assert.deepEqual(errors, [])
  console.log(`PASS: review task card — parties read and never pre-picked, keyboard, Esc, copy/rename/open/send with party and boundary, edit mode, file picker, no Word files, manual party, copy error, open failure guard and copy reuse, cancel on close, double click, rename retry, refused send, local model, focus in/out, result card (summary, decisions adopt/keep, client copy, reload, export redline + clean, export error), dark, English 320px. Shots in ${shots}`)
} finally {
  await browser.close()
  await server.close()
}
