// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「在一批文件里查条款」（dev-board#2460 方案 B 流程二）：范围卡 + 逐份核查表。真 ChatInterface，合成的文件与 HTTP。
import assert from 'node:assert/strict'
import { readFileSync, mkdirSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import puppeteer from 'puppeteer-core'

const root = fileURLToPath(new URL('../../', import.meta.url))
const fixture = fileURLToPath(new URL('./', import.meta.url))
const shots = process.env.SHOT_DIR || '/tmp/file-check-ui'
mkdirSync(shots, { recursive: true })
const source = readFileSync(`${root}src/App.vue`, 'utf8')
const tokens = source.slice(source.indexOf("html,\nhtml[data-theme='light']"), source.indexOf('</style>', source.indexOf("html,\nhtml[data-theme='light']")))
const server = await createServer({ configFile: false, root: fixture, plugins: [vue()], resolve: { alias: { '@': `${root}src` }, dedupe: ['vue'] }, server: { host: '127.0.0.1', port: 0, fs: { allow: [root] } } })
await server.listen()
const browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const page = await browser.newPage()
const errors = []
page.on('pageerror', e => errors.push(e.message))

// 数据室：「01-重大合同」3 份 + 「02-股东文件」1 份 + 根目录 1 份 = 5 份
const ROOM = [
  { id: 1, name: '01-重大合同', parentId: null, isFolder: true }, { id: 2, name: '02-股东文件', parentId: null, isFolder: true },
  { id: 11, name: 'XH-HT-012.docx', parentId: 1 }, { id: 12, name: 'XH-HT-020.docx', parentId: 1 }, { id: 13, name: 'XH-HT-021.docx', parentId: 1 },
  { id: 14, name: '股东协议.docx', parentId: 2 }, { id: 15, name: '加密.docx', parentId: null },
]
const OUTPUT = `已读 4 / 5 份，1 份没能读（见下方未读）；以下结论不含未读的文件。
核查要求：控制权变更条款
［给 AI 的要求］回答第一行照写上面第一行的覆盖情况。

有相关内容的 2 份：
1. 01-重大合同/XH-HT-012.docx (fileId=11)｜结论：可解除｜第3条 控制权变更｜「如甲方实际控制人发生变更，乙方有权解除本合同。」｜乙方可解除｜要做：交割前取得乙方书面同意
2. 02-股东文件/股东协议.docx (fileId=14)｜结论：须同意｜第9.2条 股权转让｜「任何一方转让股权导致实际控制人变更的，须经其他股东书面同意。」｜须经同意｜要做：交割前取得其他股东的书面同意

未读 1 份：
- 加密.docx (fileId=15)：文件已加密，请向对方要未加密版本

未发现相关内容的 2 份：01-重大合同/XH-HT-020.docx、01-重大合同/XH-HT-021.docx
`
const ANSWER = `<process name="逐份核查 5 份文件"><tool_code>review_files({"question":"控制权变更条款"})</tool_code><tool_output status="SUCCESS">${OUTPUT}</tool_output></process>已读 4 / 5 份，1 份没能读；以下结论不含这一份。\n\n已读的 4 份里有 2 份有控制权变更的约定，交割前都要取得对方书面同意。`
const sleep = ms => new Promise(r => setTimeout(r, ms))
const text = sel => page.$eval(sel, el => el.innerText.trim())
const panel = name => page.$eval('.chat-interface', el => { const r = el.getBoundingClientRect(); return { x: r.x, y: r.y, width: r.width, height: r.height } }).then(r => page.screenshot({ path: `${shots}/${name}.png`, clip: { x: r.x, y: r.y, width: r.width, height: Math.min(r.height, 720) } }))

async function load({ lang = 'zh-CN', theme = 'light', width = 380, files = ROOM } = {}) {
  await page.setViewport({ width, height: 820, deviceScaleFactor: 2 })
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/?lang=${lang}`)
  await page.waitForFunction(() => window.ready)
  await page.addStyleTag({ content: `${tokens}\nhtml,body,#app{margin:0;height:100%;font-family:system-ui;}*{box-sizing:border-box;}view,scroll-view{display:block;}text{display:inline;}#app{height:100dvh;}` })
  await page.evaluate(({ theme, files }) => {
    document.documentElement.dataset.theme = theme
    window.projectFiles = files
    window.fileTexts = {}
    window.copyCalls = []; window.renameCalls = []; window.openedFiles = []; window.chatPosts = []
    window.chatRefuse = false
    window.chatFixtureProps.activeTab = null
    window.chat.loadMessages('synthetic-empty', [])
  }, { theme, files })
  await page.waitForSelector('[data-home-task="batch-check"]')
}
const openCard = async () => {
  await page.click('[data-home-task="batch-check"]')
  await page.waitForSelector('.batch-card [data-scope="all"]')
}
const showTable = () => page.evaluate(answer => window.chat.loadMessages('file-check', [
  { id: 'u1', role: 'USER', content: 'x', displayContent: '逐份核查全部 5 份：控制权变更条款' },
  { id: 'a1', role: 'ASSISTANT', content: answer },
]), ANSWER).then(() => page.waitForSelector('[data-file-check]'))

try {
  // 1. 范围卡：先说份数和时间，律师选范围；没写要查什么不能开始（虚线）
  await load()
  await openCard()
  assert.match(await text('.batch-card'), /在一批文件里查条款/)
  assert.equal(await text('[data-scope="all"]'), '逐份核查全部 5 份 · 约 1 分钟')
  assert.equal(await text('[data-scope="folder"]'), '只看“01-重大合同” 3 份 · 约 1 分钟')
  assert.equal(await text('[data-scope="quick"]'), '只快速搜一下（可能找不全）')
  assert.equal(await page.$eval('[data-scope="all"]', el => el.disabled), true)
  assert.equal(await page.$eval('[data-scope="all"]', el => getComputedStyle(el).borderStyle), 'dashed')
  // 焦点：数完文件落进输入框
  await page.waitForFunction(() => document.activeElement && document.activeElement.closest('.batch-input'))
  await panel('scope-light-empty')
  await page.keyboard.type('控制权变更条款')
  assert.equal(await page.$eval('[data-scope="all"]', el => el.disabled), false)
  await panel('scope-light-ready')
  // Esc 关卡片，焦点回到「在一批文件里查条款」
  await page.keyboard.press('Escape')
  await page.waitForFunction(() => !document.querySelector('.batch-card'))
  await page.waitForFunction(() => document.activeElement && document.activeElement.dataset.homeTask === 'batch-check')

  // 2. 全部：回车即发；模型拿到完整指令，气泡只显示一句
  await openCard()
  await page.waitForFunction(() => document.activeElement && document.activeElement.closest('.batch-input'))
  await page.keyboard.type('控制权变更条款')
  await page.keyboard.press('Enter')
  await page.waitForFunction(() => window.chatPosts.length > 0, { timeout: 10000 })
  const all = await page.evaluate(() => window.chatPosts[0].message)
  assert.match(all, /用 review_files 逐份核查这个项目里的全部文件，要找的是：控制权变更条款。/)
  assert.match(all, /不要逐份再列一遍/)
  await page.waitForFunction(() => /逐份核查全部 5 份：控制权变更条款/.test(document.querySelector('.chat-interface').innerText))
  assert.doesNotMatch(await text('.chat-interface'), /review_files/, 'the instruction stays out of the bubble')

  // 3. 只看一个文件夹、只快速搜：各自的指令
  await load(); await openCard()
  await page.type('.batch-input input, input.batch-input', '控制权变更条款')
  await page.click('[data-scope="folder"]')
  await page.waitForFunction(() => window.chatPosts.length > 0, { timeout: 10000 })
  assert.match(await page.evaluate(() => window.chatPosts[0].message), /“01-重大合同”文件夹里的文件（folderPath 传 01-重大合同）/)
  await load(); await openCard()
  await page.type('.batch-input input, input.batch-input', '控制权变更条款')
  await page.click('[data-scope="quick"]')
  await page.waitForFunction(() => window.chatPosts.length > 0, { timeout: 10000 })
  assert.match(await page.evaluate(() => window.chatPosts[0].message), /回答第一行写：只按关键词搜了，没有逐份读，可能不全。/)

  // 4. 发送被拒（如额度用完）：对话里说清原因；回到新对话，卡片带着刚写的问题和错误还在
  await load(); await openCard()
  await page.evaluate(() => { window.chatRefuse = true })
  await page.type('.batch-input input, input.batch-input', '控制权变更条款')
  await page.click('[data-scope="all"]')
  await page.waitForFunction(() => /AI 额度已用完/.test(document.querySelector('.chat-interface').innerText), { timeout: 10000 })
  assert.equal(await page.evaluate(() => [...document.querySelectorAll('.chat-interface [contenteditable]')].map(e => e.innerText.trim()).join('')), '', 'the instruction never lands in the input')
  await page.evaluate(() => { window.chatRefuse = false; window.chat.loadMessages('synthetic-empty', []) })
  await page.waitForSelector('.batch-error')
  assert.equal(await text('.batch-error'), '消息没发出去，请再试一次。')
  assert.equal(await page.$eval('.batch-input input, input.batch-input', el => el.value), '控制权变更条款')

  // 5. 空项目、只有一个文件夹装着全部文件：不给文件夹选项
  await load({ files: [] }); await page.click('[data-home-task="batch-check"]')
  await page.waitForFunction(() => /这个项目里还没有文件。/.test(document.querySelector('.batch-card')?.innerText || ''))
  assert.equal(await page.$('[data-scope]'), null)
  await load({ files: [{ id: 1, name: '合同', parentId: null, isFolder: true }, { id: 2, name: 'a.docx', parentId: 1 }] }); await openCard()
  assert.equal(await page.$('[data-scope="folder"]'), null)

  // 6. 核查表：每份一行（文件、结论、条款+摘录、下一步）；未读虚线写原因；没发现的收成一行
  await load()
  await showTable()
  assert.deepEqual(await page.$$eval('.check-row', els => els.map(e => e.querySelector('.check-file').innerText + '｜' + e.querySelector('.check-result').innerText)),
    ['XH-HT-012.docx｜可解除', '股东协议.docx｜须同意', '加密.docx｜未读'])
  assert.match(await text('.check-title'), /核查表 · 2 份有相关内容/)
  assert.match(await text('.check-row'), /第3条 控制权变更 “如甲方实际控制人发生变更，乙方有权解除本合同。”/)
  assert.match(await text('.check-row'), /下一步：交割前取得乙方书面同意/)
  assert.equal(await page.$eval('.check-row.is-unread', el => getComputedStyle(el).borderTopStyle), 'dashed')
  assert.match(await text('.check-row.is-unread'), /文件已加密，请向对方要未加密版本/)
  assert.doesNotMatch(await text('[data-file-check]'), /XH-HT-020/, 'no-match files start collapsed')
  await panel('table-light')
  await page.click('.check-none-toggle')
  assert.match(await text('.check-none'), /01-重大合同\/XH-HT-020.docx、01-重大合同\/XH-HT-021.docx/)
  // 点文件名打开原文；键盘可达
  await page.click('.check-row .check-file')
  assert.deepEqual(await page.evaluate(() => window.openedFiles.at(-1)), { name: 'XH-HT-012.docx', fileId: '11' })
  await page.focus('.check-row .check-file'); await page.keyboard.press('Enter')
  assert.equal(await page.evaluate(() => window.openedFiles.length), 2)
  // 复制表格：制表符分栏，粘进 Excel / Word 是一张表
  await page.click('.check-head .check-link')
  const copied = await page.evaluate(() => window.copiedText)
  assert.equal(copied.split('\n')[0], '文件\t结论\t条款\t原文摘录\t下一步')
  assert.equal(copied.split('\n').length, 1 + 2 + 1 + 2)
  // 别的工具的回答下面不挂表
  await page.evaluate(() => window.chat.loadMessages('plain', [{ id: 'u', role: 'USER', content: 'x' }, { id: 'a', role: 'ASSISTANT', content: '<process name="搜索"><tool_code>search_project_content({})</tool_code><tool_output status="SUCCESS">有相关内容的 1 份：\n1. a.docx (fileId=1)｜x</tool_output></process>答。' }]))
  await sleep(300)
  assert.equal(await page.$('[data-file-check]'), null)

  // 7. 深色、英文 320px：不溢出
  await load({ theme: 'dark' }); await showTable(); await panel('table-dark')
  await load({ theme: 'dark' }); await openCard(); await page.type('.batch-input input, input.batch-input', '控制权变更条款'); await panel('scope-dark')
  await load({ lang: 'en-US', width: 320 }); await openCard()
  assert.equal(await text('[data-scope="all"]'), 'Read all 5 files one by one · about 1 min')
  assert.ok(await page.$eval('.batch-card', el => el.scrollWidth <= el.clientWidth + 1), 'card fits at 320px')
  await panel('scope-en-320')
  await load({ lang: 'en-US', width: 320 }); await showTable()
  assert.match(await text('.check-title'), /Check table · 2 files with a match/)
  assert.ok(await page.$eval('[data-file-check]', el => el.scrollWidth <= el.clientWidth + 1), 'table fits at 320px')
  await panel('table-en-320')

  assert.deepEqual(errors, [])
  console.log(`PASS: batch check — scope card (count, time, folder option, quick search, disabled until a question, focus in/out, Esc, Enter, refused send keeps the question, empty project), check table (one row per file, result, quote, next step, unread dashed with reason, no-match collapsed, open file by click and keyboard, copy as a table, not shown for other tools), dark, English 320px. Shots in ${shots}`)
} finally {
  await browser.close()
  await server.close()
}
