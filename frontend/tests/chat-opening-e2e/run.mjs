// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 换对话还没打开的那一段（dev-board#3170），在编译好的 H5 与真浏览器里走一遍。
// 后端是本文件里的替身：历史接口可以扣住、按任意先后放行、报错或一直不回。数据全部自造。
//
// 前置：npm run build:h5。
// 用法：node --test tests/chat-opening-e2e/run.mjs
// Env：H5_DIST（默认 dist/build/h5）、PUPPETEER_EXECUTABLE_PATH
import test, { after, before, beforeEach } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import http from 'node:http'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import puppeteer from 'puppeteer-core'

const DIST = process.env.H5_DIST || fileURLToPath(new URL('../../dist/build/h5', import.meta.url))
const CHROME = process.env.PUPPETEER_EXECUTABLE_PATH || (process.platform === 'darwin'
  ? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' : '/usr/bin/google-chrome')
const MIME = { '.html': 'text/html', '.js': 'application/javascript', '.css': 'text/css', '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png', '.woff2': 'font/woff2' }
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

const A = 'conv-A', B = 'conv-B', C = 'conv-C', MIRROR = 'conv-RO'
const conversations = [[A, '对话甲'], [B, '对话乙'], [C, '对话丙'], [MIRROR, '对话丁', 'office-word']]
  .map(([conversationId, title, sourceChannel = null], i) => ({ conversationId, title, sourceChannel, runStatus: null, lastMessage: title, updatedAt: `2026-12-30T1${i}:00:00Z` }))
const historyOf = (id) => [
  { id: 101, role: 'USER', content: `${id} 的问题`, createdAt: '2026-12-30T10:00:00Z' },
  { id: 102, role: 'ASSISTANT', content: `${id} 的回答`, createdAt: '2026-12-30T10:00:05Z' },
  // 已经发进去的也在历史里
  ...(back.keepPosts ? back.posts : []).filter((p) => p.to === id).map((p, i) => ({ id: 200 + i, role: 'USER', content: p.text, createdAt: '2026-12-30T10:01:00Z' })),
]
const FILES = [101, 102].map((id) => ({ id, name: id === 101 ? '收购协议.docx' : '补充协议.docx', fileType: 'docx', parentId: null, isFolder: false, isDir: false, projectId: 1 }))

let server, browser, origin, page, back
const streams = new Set()

function api(pathname, method, query, body) {
  if (pathname === '/api/auth/me') return { code: 0, data: { id: 1001, username: 'lawyer', displayName: '测试律师', role: 'OWNER' } }
  if (pathname === '/api/ai/config') return { activeProvider: back.provider, model: 'qwen-test' }
  if (pathname === '/api/ai/models') return [{ id: 'qwen-test', name: 'Qwen', provider: back.provider, available: true, supportsVision: false }]
  if (pathname === '/api/projects' || pathname === '/api/projects/list') return { code: 0, data: [{ id: 1, name: '测试并购案', role: 'OWNER' }, { id: 2, name: '另一宗诉讼案', role: 'OWNER' }] }
  const project = pathname.match(/^\/api\/projects\/(\d+)$/)
  if (project) return { code: 0, data: { id: Number(project[1]), name: project[1] === '1' ? '测试并购案' : '另一宗诉讼案', role: 'OWNER', createdAt: '2026-12-01T00:00:00Z' } }
  if (/^\/api\/projects\/\d+\/files/.test(pathname)) return FILES
  if (pathname === '/api/ai/conversations') return conversations
  if (pathname === '/api/agent/chat' && method === 'POST') {
    back.posts.push({ to: body.conversationId, text: String(body.message || ''), body })
    const n = back.posts.length
    return { status: 'accepted', messageId: body.clientRequestId || `msg-${n}`, state: 'applied', submissionMode: body.submissionMode || 'steer', runId: `run-${n}`, sequence: n }
  }
  if (pathname.startsWith('/api/agent/cancel/') && method === 'POST') {
    back.cancelled.push(decodeURIComponent(pathname.slice('/api/agent/cancel/'.length)))
    return { status: 'cancelling' }
  }
  if (/rollback/.test(pathname)) back.rolledBack.push(query.get('conversationId') || body?.conversationId || pathname)
  if (pathname.includes('/metadata')) return { fileChanges: [], tokenUsage: null }
  if (/^\/api\/packs\/[^/]+\/install$/.test(pathname)) { back.installed.push(pathname); return { state: 'downloading' } }
  if (/^\/api\/packs\/[^/]+\/status$/.test(pathname)) return { status: { state: back.packReady ? 'ready' : 'downloading', bytesDownloaded: 1, bytesTotal: 2 } }
  if (/^\/api\/ocr\/(routing|consent)\/choice$/.test(pathname)) { back.chosen.push(body); return { code: 0, data: {} } }
  if (pathname === '/api/skills/list') return ['a', 'b'].map((id) => ({ id: `skill-${id}`, name: `技能${id}`, displayName: `技能${id}`, available: true, enabled: true, triggers: [], activationMode: 'auto' }))
  if (/\/(skills|tasks|plugins|assistants|restarts)/.test(pathname)) return []
  return { code: 0, data: {} }
}

before(async () => {
  assert.ok(fs.existsSync(path.join(DIST, 'index.html')), `先编译 H5：${DIST}`)
  server = http.createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1')
    const reply = (status, data) => { if (!res.writableEnded) { res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' }); res.end(JSON.stringify(data)) } }
    if (url.pathname.startsWith('/api/agent/connect/')) {
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' })
      res.write(': connected\n\n')
      res.conversation = decodeURIComponent(url.pathname.slice('/api/agent/connect/'.length))
      streams.add(res); req.on('close', () => streams.delete(res))
      return
    }
    if (url.pathname.startsWith('/api/')) {
      let raw = ''
      req.on('data', (chunk) => { raw += chunk })
      req.on('end', () => {
        if (url.pathname === '/api/ai/history') {
          const id = url.searchParams.get('conversationId') || ''
          const answer = (ok = true) => reply(ok ? 200 : 500, ok ? { messages: historyOf(id), hasMore: false, nextBefore: null } : { code: 500, message: 'history failed' })
          back.asked.push(id)
          if (back.hold) back.waiting.push({ id, answer })
          else answer()
          return
        }
        let body = null
        try { body = raw ? JSON.parse(raw) : null } catch { /* 上传等非 JSON 请求 */ }
        if (url.pathname === '/api/agent/ppt/generate') {
          back.decks.push({ to: body.conversationId, answer: () => reply(200, { status: 'started' }) })
          if (!back.holdDeck) back.decks.at(-1).answer()
          return
        }
        reply(200, api(url.pathname, req.method, url.searchParams, body))
      })
      return
    }
    let file = path.join(DIST, path.normalize(url.pathname))
    if (!file.startsWith(DIST) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) file = path.join(DIST, 'index.html')
    res.writeHead(200, { 'Content-Type': MIME[path.extname(file)] || 'application/octet-stream' })
    fs.createReadStream(file).pipe(res)
  })
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  origin = `http://127.0.0.1:${server.address().port}`
  browser = await puppeteer.launch({ executablePath: CHROME, headless: true, args: ['--no-sandbox', '--use-mock-keychain', '--password-store=basic'] })
})
after(async () => {
  await browser?.close()
  for (const res of streams) res.end()
  server?.closeAllConnections()
  server?.close()
})
beforeEach(async () => {
  await page?.close()
  back = { provider: 'OLLAMA', hold: false, asked: [], waiting: [], posts: [], cancelled: [], rolledBack: [], installed: [], packReady: false, decks: [], holdDeck: false, chosen: [] }
})

/** 打开工作台，停在甲 */
async function workbench({ layout = 'ide', start = A } = {}) {
  page = await browser.newPage()
  await page.setViewport({ width: 1440, height: 900 })
  await page.evaluateOnNewDocument((mode) => {
    localStorage.setItem('checkba_session_id', 'test-session')
    localStorage.setItem('checkba_user', JSON.stringify({ id: 1001, username: 'lawyer', displayName: '测试律师', role: 'OWNER' }))
    localStorage.setItem('awd_workbench_view_mode', mode)
    localStorage.setItem('awd_layout_default', 'ide'); localStorage.setItem('awd_firm_nudged', '1') // 全新存储会默认进「事务所」布局；这套走的是工作台，按用过的人起步
    localStorage.setItem('app_language', 'zh-CN')
    // 不管包里写的后端地址是哪个，接口一律落到这个替身上
    const here = (url) => String(url).replace(/^https?:\/\/[^/]+(?=\/api\/)/, location.origin)
    const open = XMLHttpRequest.prototype.open
    XMLHttpRequest.prototype.open = function (method, url, ...rest) { return open.call(this, method, here(url), ...rest) }
    const send = window.fetch
    window.fetch = (input, init) => send(typeof input === 'string' ? here(input) : input, init)
    const Source = window.EventSource
    window.EventSource = class extends Source { constructor(url, init) { super(here(url), init) } }
  }, layout)
  await page.goto(`${origin}/#/pages/project-overview/project-overview?id=1`, { waitUntil: 'domcontentloaded' })
  await page.waitForFunction(() => window.__checkbaActiveOverviewVm?.$refs?.chatInterface && document.querySelector('.chat-input-rich'), { timeout: 30000 })
  await page.evaluate(async (mode) => {
    const vm = window.__checkbaActiveOverviewVm
    if (mode === 'chat') await vm.switchViewMode('chat')
    await vm.fetchChatHistory(true)
    // 记下真正画在屏幕上的提示
    window.__toasts = []
    let last = ''
    new MutationObserver(() => {
      const text = [...document.querySelectorAll('.awd-toast__text')].map((el) => el.textContent.trim()).join('|')
      if (text && text !== last) window.__toasts.push(text)
      last = text
    }).observe(document.body, { childList: true, subtree: true, characterData: true })
  }, layout)
  await sleep(300)
  if (start) await settle(start)
  back.asked.length = 0
}
const click = (id) => page.evaluate((conversationId) => {
  const vm = window.__checkbaActiveOverviewVm
  const row = vm.chatHistoryList.find((c) => c.conversationId === conversationId)
  vm.loadHistoryChat(row || { conversationId })
}, id)
async function settle(id) {
  await click(id)
  await page.waitForFunction((want) => window.__checkbaActiveOverviewVm.$refs.chatInterface.currentConversationId === want, { timeout: 5000 }, id)
  await sleep(100)
}
/** 点开 id，历史扣住不回；等到转圈那一刻过去 */
async function openSlowly(id) {
  back.hold = true
  await click(id)
  await waiting(id)
  await sleep(260)
}
async function waiting(id) {
  for (let i = 0; i < 100 && !back.waiting.some((w) => w.id === id); i++) await sleep(20)
  assert.ok(back.waiting.some((w) => w.id === id), `没有去取 ${id} 的历史`)
}
async function release(id, ok = true) {
  const i = back.waiting.findIndex((w) => w.id === id)
  assert.ok(i >= 0, `${id} 没有在等的请求`)
  back.waiting.splice(i, 1)[0].answer(ok)
  await sleep(300)
}
async function type(text) {
  await page.evaluate(() => {
    const box = document.querySelector('.chat-input-rich')
    box.focus()
    getSelection().selectAllChildren(box); getSelection().collapseToEnd()
  })
  await page.keyboard.type(text)
}
const pressSend = async () => { await page.click('.send-btn'); await sleep(120) }
const pressEnter = async () => { await page.focus('.chat-input-rich'); await page.keyboard.press('Enter'); await sleep(120) }
const look = () => page.evaluate(() => {
  const vm = window.__checkbaActiveOverviewVm
  const shown = (selector) => { const el = document.querySelector(selector); return !!el && el.getClientRects().length > 0 }
  return {
    title: vm.currentConversationId || null, open: vm.$refs.chatInterface?.currentConversationId || null, readOnly: vm.pluginReadOnlySource || null,
    box: document.querySelector('.chat-input-rich')?.innerText.trim() ?? null,
    chips: [...document.querySelectorAll('.chat-input-rich [data-file-id]')].map((el) => el.dataset.fileId),
    hint: document.querySelector('.opening-hint')?.textContent.trim() || '',
    sendOff: document.querySelector('.send-btn')?.classList.contains('disabled') ?? null,
    stop: shown('.stop-btn'), steer: shown('.alternate-send'), toasts: [...window.__toasts],
  }
})
const sent = () => back.posts.map((p) => [p.to, p.text])
const HINT = '正在打开对话，打开后再发送'
/** 没打开时的样子：行为都核对完再看它，免得旧代码只红在「没有这句提示」上 */
const notSendable = (then) => assert.deepEqual([then.hint, then.sendOff], [HINT, true])

for (const layout of ['ide', 'chat']) {
  test(`${layout}｜没打开就点发送、按回车：都不发，字留着；打开后自己按才发进点中的那条，只一次`, async () => {
    await workbench({ layout })
    await openSlowly(B)
    await type('发给乙的条款意见')
    const then = await look()
    await pressSend(); await pressEnter()
    assert.deepEqual(sent(), [])
    await release(B)
    assert.deepEqual(sent(), [], '打开后也不自己补发')
    const now = await look()
    assert.deepEqual([now.title, now.open, now.box, now.hint, now.sendOff], [B, B, '发给乙的条款意见', '', false])
    await pressSend()
    assert.deepEqual(sent(), [[B, '发给乙的条款意见']])
    notSendable(then)
  })
}

test('没打开时连按两次发送：打开前后都没有发出去', async () => {
  await workbench()
  await openSlowly(B)
  await type('连按两次')
  await page.click('.send-btn', { count: 2 })
  await release(B)
  assert.deepEqual(sent(), [])
  assert.equal((await look()).box, '连按两次')
})

test('甲乙丙甲连着点、倒着回来：停在甲；途中按的发送不作数', async () => {
  await workbench()
  back.hold = true
  await click(B); await click(C); await click(A)
  await waiting(A)
  await type('回甲之后再发')
  await pressSend()
  await release(C); await release(B); await release(A)
  assert.deepEqual(sent(), [])
  const now = await look()
  assert.deepEqual([now.title, now.open], [A, A])
  await pressSend()
  assert.deepEqual(sent(), [[A, '回甲之后再发']])
})

for (const [name, order] of [['丙先回来', [C, B]], ['乙先回来', [B, C]]]) {
  test(`点乙、按发送、再点丙，${name}：写给乙的话不会发进丙`, async () => {
    await workbench()
    await openSlowly(B)
    await type('专门写给乙的意见')
    await pressSend()
    await click(C); await waiting(C)
    for (const id of order) await release(id)
    assert.deepEqual(sent(), [])
    const now = await look()
    assert.deepEqual([now.title, now.open, now.box, now.sendOff], [C, C, '专门写给乙的意见', false])
    await pressSend()
    assert.deepEqual(sent(), [[C, '专门写给乙的意见']], '打开后由用户自己决定，按一次就发一次')
  })
}

test('历史取不回来：不发，标题退回甲，字和刚加的附件都在，还能再点一次', async () => {
  await workbench()
  await openSlowly(B)
  await page.evaluate((file) => window.__checkbaActiveOverviewVm.$refs.chatInterface.addFile(file), FILES[0])
  await type('失败后保留的话')
  const then = await look()
  await pressSend()
  await release(B, false)
  let now = await look()
  assert.deepEqual([now.title, now.open, now.chips, now.hint], [A, A, ['101'], ''])
  assert.match(now.box, /失败后保留的话/)
  assert.deepEqual(now.toasts, ['加载对话失败'])
  assert.deepEqual(sent(), [])
  back.hold = false
  await settle(B)
  now = await look()
  assert.deepEqual([now.title, now.open], [B, B])
  assert.equal(back.asked.filter((id) => id === B).length, 2)
  notSendable(then)
})

test('历史一直不回来：到时间就停，说打不开；再点一次能打开，旧的回来也不算', async () => {
  await workbench()
  await page.evaluate(() => { window.__checkbaActiveOverviewVm._chatOpeningLimit = 900 })
  await openSlowly(B)
  await type('等着的话')
  const then = await look()
  await sleep(1000)
  let now = await look()
  assert.deepEqual([now.title, now.open, now.hint, now.toasts, now.box], [A, A, '', ['加载对话失败'], '等着的话'])
  await click(B)
  for (let i = 0; i < 50 && back.waiting.length < 2; i++) await sleep(20)
  assert.equal(back.waiting.length, 2, '重试真的又取了一次，没有排在卡住的那次后面')
  back.waiting.pop().answer()
  await sleep(300)
  now = await look()
  assert.deepEqual([now.title, now.open], [B, B])
  notSendable(then)
})

test('卡住时点新对话，再点丙：丙照常能用', async () => {
  await workbench()
  await openSlowly(B)
  await type('等乙卡住时按发送')
  await pressSend()
  await page.evaluate(() => window.__checkbaActiveOverviewVm.$refs.chatInterface.startNewChat())
  await sleep(150)
  assert.equal((await look()).hint, '')
  assert.equal(await page.evaluate(() => !!window.__checkbaActiveOverviewVm.loadingHistory), false, '历史列表不再停在加载中')
  await click(C); await waiting(C)
  await page.evaluate(() => window.__checkbaActiveOverviewVm.$refs.chatInterface.clearComposer())
  await type('发给丙')
  await pressSend()
  await release(C)
  assert.equal((await look()).box, '发给丙')
  await pressSend()
  assert.deepEqual(sent(), [[C, '发给丙']])
  await release(B)
  assert.equal((await look()).open, C)
  await page.evaluate((file) => window.__checkbaActiveOverviewVm.$refs.chatInterface.addFile(file), FILES[0])
  back.hold = false
  await settle(A)
  assert.deepEqual((await look()).chips, [], '丙里挂的附件不跟去甲')
})

test('甲正在回答时点乙：停止键、插话、回车、Esc 都碰不到甲', async () => {
  await workbench()
  await type('让甲开始回答')
  await pressSend()
  assert.deepEqual(sent(), [[A, '让甲开始回答']])
  await type('写了一半')
  await sleep(150)
  let now = await look()
  assert.deepEqual([now.stop, now.steer], [true, true], '甲确实在回答')
  await openSlowly(B)
  now = await look()
  assert.deepEqual([now.stop, now.steer], [false, false])
  await pressEnter()
  await page.keyboard.press('Escape')
  await page.evaluate(() => window.__checkbaActiveOverviewVm.$refs.chatInterface.menuStop())
  await sleep(150)
  assert.deepEqual([back.cancelled, sent().length], [[], 1])
  await release(B)
  now = await look()
  assert.deepEqual([now.open, now.stop, now.box], [B, false, '写了一半'])
})

test('甲的回退确认开着时点乙：确认框收起，按不到，乙打开后也不回来', async () => {
  await workbench()
  await page.hover('.message-row.user')
  await page.click('.message-row.user .rollback-btn')
  const dialog = () => page.evaluate(() => !!document.querySelector('[data-rollback-confirm]'))
  await sleep(200)
  assert.equal(await dialog(), true, '确认框先真的打开了')
  await openSlowly(B)
  assert.equal(await dialog(), false)
  await release(B)
  assert.deepEqual([await dialog(), back.rolledBack], [false, []])
})

test('先点只读的那条、马上再点丙而丙打不开：回到甲，甲仍然能写', async () => {
  await workbench()
  back.hold = true
  await click(MIRROR); await click(C)
  await waiting(C)
  await release(C, false)
  const now = await look()
  assert.deepEqual([now.title, now.open, now.readOnly], [A, A, null])
  await type('甲还能写')
  await pressSend()
  assert.deepEqual(sent(), [[A, '甲还能写']])
})

test('对话布局真点左栏：没打开不发；丙打不开就退回乙，字留着', async () => {
  await workbench({ layout: 'chat' })
  const clickRow = async (title) => {
    const spot = await page.evaluate((name) => {
      const row = [...document.querySelectorAll('.chat-sidebar-row.conversation-row')].find((el) => el.innerText.includes(name))
      if (!row) return null
      row.scrollIntoView({ block: 'center' })
      const { left, top, height } = row.getBoundingClientRect()
      return { x: left + 40, y: top + height / 2 }
    }, title)
    assert.ok(spot, title)
    await page.mouse.click(spot.x, spot.y)
  }
  back.hold = true
  await clickRow('对话乙'); await waiting(B)
  await type('发给乙'); await pressSend()
  await release(B)
  assert.deepEqual(sent(), [])
  await pressSend()
  assert.deepEqual(sent(), [[B, '发给乙']])
  await clickRow('对话丙'); await waiting(C)
  await type('丙打不开时的话'); await pressSend()
  await release(C, false)
  const now = await look()
  assert.deepEqual([now.title, now.open, now.box, sent().length], [B, B, '丙打不开时的话', 1])
})

test('打开的途中换了文件和选区：不会带着后一份文件发出去；按下时开着哪份就是哪份', async () => {
  await workbench()
  const front = (id, text) => page.evaluate((files, fileId, words) => {
    const vm = window.__checkbaActiveOverviewVm
    vm.leftFiles = files; vm.focusedPane = 'left'; vm.activeFileIdLeft = fileId
    vm.activeSelection = { fileId, text: words }
  }, FILES, id, text)
  await front(101, '收购协议第三条')
  await openSlowly(B)
  await type('审一下当前这份协议')
  await pressSend()
  await front(102, '补充协议第九条')
  await release(B)
  assert.deepEqual(sent(), [])
  await front(101, '收购协议第三条')
  await sleep(100)
  await pressSend()
  await sleep(1800)
  assert.equal(back.posts.length, 1)
  assert.deepEqual([back.posts[0].to, String(back.posts[0].body.activeContext?.id)], [B, '101'])
})

test('打开的途中换到另一个案件：旧页面的那次作废，不发、不弹提示', async () => {
  await workbench()
  await openSlowly(B)
  await type('离开前写的话')
  await pressSend()
  const old = await page.evaluateHandle(() => window.__checkbaActiveOverviewVm)
  await page.evaluate(() => { window.__checkbaActiveOverviewVm.leaveWorkbench('/pages/project-overview/project-overview?id=2') })
  await page.waitForFunction(() => String(window.__checkbaActiveOverviewVm?.projectId) === '2', { timeout: 10000 })
  assert.equal(await old.evaluate((vm) => !!vm._chatOpening || !!vm.chatOpening), false)
  await page.evaluate(() => { window.__toasts.length = 0 })
  await release(B)
  assert.deepEqual([sent(), (await look()).toasts], [[], []])
})

test('从空白新对话点乙：不发；打开后按，进乙，不另起一条', async () => {
  await workbench({ start: null })
  await page.evaluate(() => window.__checkbaActiveOverviewVm.$refs.chatInterface.startNewChat())
  await sleep(200)
  await openSlowly(B)
  await type('从空白点到乙')
  const then = await look()
  await pressSend()
  await release(B)
  assert.deepEqual(sent(), [])
  assert.equal((await look()).box, '从空白点到乙')
  await pressSend()
  assert.deepEqual(sent(), [[B, '从空白点到乙']])
  notSendable(then)
})

test('甲里沿用的附件不跟去乙；途中新加的跟过去：气泡上写的和发出去的一致', async () => {
  await workbench()
  const add = (file) => page.evaluate((f) => window.__checkbaActiveOverviewVm.$refs.chatInterface.addFile(f), file)
  await add(FILES[0])
  await type('甲里带附件的一轮')
  await pressSend(); await sleep(250)
  assert.deepEqual((await look()).chips, ['101'], '甲里确实还挂着')
  await openSlowly(B)
  await add(FILES[1])
  await type('到乙再发')
  await pressSend()
  await release(B)
  assert.equal(back.posts.length, 1)
  assert.deepEqual((await look()).chips, ['102'])
  await pressSend(); await sleep(250)
  const post = back.posts[1]
  assert.deepEqual([post.to, (post.body.fileIds || []).map(String)], [B, ['102']])
  assert.match(post.text, /到乙再发/)
  assert.equal(await page.evaluate(() => document.querySelector('.message-area').innerText.includes('收购协议')), false)
})

test('同一条连点两下：只取一次', async () => {
  await workbench()
  await openSlowly(B)
  await click(B)
  await sleep(100)
  assert.equal(back.asked.length, 1)
  notSendable(await look())
  await release(B)
  assert.equal((await look()).open, B)
})

const plugin = (prompt) => page.evaluate((words) => { window.__checkbaActiveOverviewVm.onPluginChatPrompt({ prompt: words }).then((id) => { (window.__given ||= []).push(id) }) }, prompt)
test('插件在乙没打开时替用户发话，点了两下：等乙打开，只发一次，进乙', async () => {
  await workbench()
  await openSlowly(B)
  await type('自己写了一半')
  await plugin('核查会议材料'); await plugin('核查会议材料')
  await sleep(200)
  assert.deepEqual(sent(), [])
  await release(B)
  assert.deepEqual(sent(), [[B, '核查会议材料']])
  assert.deepEqual(await page.evaluate(() => window.__given), [B, B])
  assert.equal((await look()).box, '自己写了一半')
})

for (const [name, order] of [['丙先回来', [C, B]], ['乙先回来', [B, C]]]) {
  test(`插件要发给乙，中途点了丙，${name}：谁也不发，话留在输入框里`, async () => {
    await workbench()
    await openSlowly(B)
    await plugin('写给乙的核查要求')
    await sleep(100)
    await click(C); await waiting(C)
    for (const id of order) await release(id)
    const now = await look()
    assert.deepEqual([sent(), now.open], [[], C])
    assert.match(now.box, /写给乙的核查要求/)
    assert.deepEqual(await page.evaluate(() => window.__given), [null])
  })
}

const push = (to, event, data) => { for (const res of streams) if (res.conversation === to) res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`) }
/** 甲里发一句，回答中弹出一张卡，回答结束；卡还留在屏幕上 */
async function cardInA(action, selector, { answering = false } = {}) {
  await workbench()
  await type('让甲做一份 PPT')
  await pressSend()
  push(A, 'client_action', { ...action, conversationId: A })
  await page.waitForSelector(selector, { timeout: 5000, visible: true })
  if (answering) return
  push(A, 'bubble_end', { status: 'finished' })
  await sleep(200)
  assert.equal((await look()).stop, false, '甲已经答完')
}
const missingComponentInA = () => cardInA({ action: 'component_required', packId: 'pptx-runtime', service: 'pptx-service', modelId: null, sizeMb: 165, features: ['pptxGenerate'] }, '.chat-component-gate .cg-btn.primary')
/** 下载好了；网页里没有本机服务，替它答一句「已启动」 */
const packReady = async () => {
  await page.evaluate(() => { window.checkbaDesktop = { ...window.checkbaDesktop, services: { ensure: async () => ({ ok: true }) } } })
  back.packReady = true
}
const gateShown = () => page.evaluate(() => !!document.querySelector('.chat-component-gate'))
const readyShown = () => page.evaluate(() => !!document.querySelector('.chat-component-ready'))

test('甲里问要不要装组件，没回答就换到乙：途中看不见，到乙也不再问，什么都没装', async () => {
  await missingComponentInA()
  await openSlowly(B)
  assert.equal(await gateShown(), false)
  await release(B)
  assert.equal(await gateShown(), false)
  assert.deepEqual([back.installed, sent()], [[], [[A, '让甲做一份 PPT']]])
})

for (const streaming of [false, true]) {
  test(`甲里正在装组件时换到乙${streaming ? '、乙正在回答' : ''}：装完甲的话不进乙，也没有「继续」，只说可以重发`, async () => {
    await missingComponentInA()
    await page.click('.chat-component-gate .cg-btn.primary')
    for (let i = 0; i < 50 && !back.installed.length; i++) await sleep(20)
    assert.equal(back.installed.length, 1, '确实开始装了')
    await settle(B)
    assert.equal(await gateShown(), false, '甲的卡不挡着乙')
    const mine = [[A, '让甲做一份 PPT']]
    if (streaming) { await type('问乙一句'); await pressSend(); mine.push([B, '问乙一句']) }
    await packReady()
    await page.waitForFunction(() => window.__toasts.some((text) => text.includes('组件已就绪')), { timeout: 5000 }).catch(() => {})
    await sleep(300)
    assert.deepEqual([sent(), await readyShown()], [mine, false])
    assert.ok((await look()).toasts.some((text) => text.includes('组件已就绪，可以重新发送')))
  })
}

for (const asked of [false, true]) {
  test(`甲里正在装组件时换到乙，又换回甲${asked ? '、又问了一句' : ''}：${asked ? '不自动重发，只给「继续」' : '装完只重发一次，进甲'}`, async () => {
    await missingComponentInA()
    back.keepPosts = true
    await page.click('.chat-component-gate .cg-btn.primary')
    for (let i = 0; i < 50 && !back.installed.length; i++) await sleep(20)
    await settle(B)
    await settle(A)
    const mine = [[A, '让甲做一份 PPT']]
    if (asked) {
      await type('先说说大纲'); await pressSend(); mine.push([A, '先说说大纲'])
      push(A, 'bubble_end', { status: 'finished' })
      await sleep(200)
    } else mine.push([A, '让甲做一份 PPT'])
    await packReady()
    for (let i = 0; i < 100 && !(asked ? await readyShown() : back.posts.length > 1); i++) await sleep(40)
    await sleep(1500)
    assert.deepEqual([sent(), await readyShown(), await gateShown()], [mine, asked, false])
  })
}

test('甲里的 PPT 设置框没确认就换到乙：收掉，不会算到乙头上', async () => {
  await cardInA({ action: 'ppt_config_required', topic: '甲的汇报', projectId: 1 }, '.ppt-config-section')
  await settle(B)
  assert.equal(await page.evaluate(() => !!document.querySelector('.ppt-config-section')), false)
})

test('一直停在甲：装完照旧自动重发进甲', async () => {
  await missingComponentInA()
  await packReady()
  await page.click('.chat-component-gate .cg-btn.primary')
  for (let i = 0; i < 100 && back.posts.length < 2; i++) await sleep(40)
  assert.deepEqual(sent(), [[A, '让甲做一份 PPT'], [A, '让甲做一份 PPT']])
})

for (const [name, action, selector] of [
  ['云端识别选择卡', { action: 'ocr_route_required', decisionId: 'd-1', version: 1, reason: '这份扫描件需要识别文字', notice: '', localAvailable: true }, '.ocr-choice'],
  ['云端识别同意卡', { action: 'ocr_consent_required', decisionId: 'd-2', version: 1, notice: '', files: [] }, '.ocr-consent'],
]) {
  test(`甲里的${name}：换到乙的途中看不见；没打开就退回来还在，打开了就收掉`, async () => {
    await cardInA(action, selector)
    const shown = () => page.evaluate((s) => { const el = document.querySelector(s); return !!el && el.getClientRects().length > 0 }, selector)
    await openSlowly(B)
    assert.equal(await shown(), false)
    await release(B, false)
    assert.equal(await shown(), true)
    await openSlowly(B)
    await release(B)
    assert.equal(await page.evaluate((s) => !!document.querySelector(s), selector), false)
    assert.equal(sent().length, 1)
  })
}

test('正在打开乙的时候甲的组件装好了：不往甲里自动重发；乙打不开、退回甲，由用户点「继续」', async () => {
  await missingComponentInA()
  await page.click('.chat-component-gate .cg-btn.primary')
  for (let i = 0; i < 50 && !back.installed.length; i++) await sleep(20)
  await openSlowly(B)
  await packReady()
  await page.waitForFunction(() => window.__toasts.some((text) => text.includes('组件已就绪')), { timeout: 5000 }).catch(() => {})
  await sleep(300)
  assert.deepEqual([sent().length, await readyShown()], [1, false])
  await release(B, false)
  assert.deepEqual([sent().length, await readyShown()], [1, true])
})

const deckShown = () => page.evaluate(() => { const el = document.querySelector('.ppt-config-section'); return !!el && el.getClientRects().length > 0 })
const startDeck = () => page.click('.awd-dialog:has(.ppt-config-section) .awd-btn-primary')
const DECK = { action: 'ppt_config_required', topic: '甲的汇报', projectId: 1 }
test('甲里的 PPT 设置框：打开乙的途中看不见、按不到；乙打不开就退回来还在，点了算甲的', async () => {
  await cardInA(DECK, '.ppt-config-section')
  await openSlowly(B)
  assert.equal(await deckShown(), false)
  await release(B, false)
  assert.equal(await deckShown(), true)
  await startDeck()
  await sleep(200)
  assert.deepEqual(back.decks.map((d) => d.to), [A])
})

test('甲里点了「开始生成」，回执没到就换到乙：乙里不冒出「开始生成」', async () => {
  await cardInA(DECK, '.ppt-config-section')
  back.holdDeck = true
  await startDeck()
  for (let i = 0; i < 50 && !back.decks.length; i++) await sleep(20)
  await settle(B)
  const rows = () => page.evaluate(() => document.querySelector('.message-area').innerText)
  const was = await rows()
  back.decks[0].answer()
  await sleep(300)
  assert.deepEqual([back.decks.map((d) => d.to), await rows()], [[A], was])
})

for (const [name, action, selector, button] of [
  ['云端识别选择卡', { action: 'ocr_route_required', decisionId: 'd-3', version: 1, reason: '这份扫描件需要识别文字', notice: '', localAvailable: true }, '.ocr-choice', '本地'],
  ['云端识别同意卡', { action: 'ocr_consent_required', decisionId: 'd-4', version: 1, notice: '', files: [] }, '.ocr-consent', '跳过'],
]) {
  for (const opens of [true, false]) {
    test(`甲里的${name}选好了、甲还在答；打开乙的途中甲答完：不往甲里重发；${opens ? '乙打开后也不发' : '乙打不开，退回甲才接着发一次'}`, async () => {
      await cardInA(action, selector, { answering: true })
      await page.evaluate((s, label) => {
        const all = [...document.querySelectorAll(`${s} button, ${s} uni-button`)]
        const hit = all.find((el) => el.textContent.includes(label))
        if (!hit) throw new Error(all.map((el) => el.textContent.trim()).join('|'))
        hit.click()
      }, selector, button)
      await sleep(200)
      assert.deepEqual([back.chosen.length, sent().length], [1, 1], '选好了，等甲答完')
      await openSlowly(B)
      push(A, 'bubble_end', { status: 'finished' })
      await sleep(300)
      assert.equal(sent().length, 1)
      await release(B, opens)
      const mine = [A, '让甲做一份 PPT']
      assert.deepEqual(sent(), opens ? [mine] : [mine, mine])
    })
  }
}

/** 真点输入框下面的技能菜单，再点开着的菜单外面收起 */
async function skill(name) {
  await page.click('.skill-selector')
  await page.waitForSelector('.skill-option', { visible: true, timeout: 5000 })
  const box = await page.evaluate((label) => {
    const row = [...document.querySelectorAll('.skill-option')].find((el) => el.innerText.includes(label))
    row.scrollIntoView({ block: 'nearest' })
    const { left, top, height } = row.getBoundingClientRect()
    return { x: left + 30, y: top + height / 2 }
  }, name)
  await page.mouse.click(box.x, box.y)
  await sleep(100)
  const picked = () => page.evaluate((label) => [...document.querySelectorAll('.skill-option.active')].some((el) => el.innerText.includes(label)), name)
  assert.equal(await picked(), true, `${name}要真的勾上`)
  await page.click('.skill-selector > svg')
  await sleep(150)
}
test('打开乙的途中选的技能跟到乙；甲里原来选的不跟', async () => {
  back.provider = 'OPENROUTER' // 本地模型只能「只回答」，用不了技能
  await workbench({ layout: 'chat' })
  await skill('技能a')
  await openSlowly(B)
  await skill('技能b')
  await type('用新选的技能')
  await release(B)
  await pressSend()
  assert.deepEqual([back.posts[0].to, back.posts[0].body.skillIds], [B, ['skill-b']])
})

test('第一次没打开、再点一次才打开：头一次途中加的附件和技能都还在，甲里原来的不跟', async () => {
  back.provider = 'OPENROUTER'
  await workbench({ layout: 'chat' })
  const add = (file) => page.evaluate((f) => window.__checkbaActiveOverviewVm.$refs.chatInterface.addFile(f), file)
  await add(FILES[0]); await skill('技能a')
  await openSlowly(B)
  await add(FILES[1]); await skill('技能b')
  await release(B, false)
  assert.deepEqual((await look()).chips, ['101', '102'])
  await openSlowly(B)
  await release(B)
  assert.deepEqual((await look()).chips, ['102'])
  await type('重试后再发')
  await pressSend(); await sleep(250)
  const { to, body } = back.posts[0]
  assert.deepEqual([to, body.fileIds.map(String), body.skillIds], [B, ['102'], ['skill-b']])
  back.hold = false
  await settle(C)
  assert.deepEqual((await look()).chips, [], '在乙里用过的不再跟去丙')
})
