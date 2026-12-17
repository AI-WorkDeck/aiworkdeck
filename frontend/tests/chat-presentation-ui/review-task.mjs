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
  console.log(`PASS: review task card — parties read and never pre-picked, keyboard, Esc, copy/rename/open/send with party and boundary, edit mode, file picker, no Word files, manual party, copy error, open failure guard and copy reuse, cancel on close, double click, rename retry, refused send, local model, focus in/out, dark, English 320px. Shots in ${shots}`)
} finally {
  await browser.close()
  await server.close()
}
