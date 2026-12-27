// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real ChatInterface, synthetic HTTP: a question stopped by the cross-border consent card.
// The card is not a failed send; the question goes out as it was once the user agrees; and no words of
// the user are lost, whatever they do instead.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import puppeteer from 'puppeteer-core'

const root = fileURLToPath(new URL('../../', import.meta.url))
const fixture = fileURLToPath(new URL('./', import.meta.url))
const source = readFileSync(`${root}src/App.vue`, 'utf8')
const tokens = source.slice(source.indexOf("html,\nhtml[data-theme='light']"), source.indexOf('</style>', source.indexOf("html,\nhtml[data-theme='light']")))
const PORT = 5217
const server = await createServer({ configFile: false, root: fixture, plugins: [vue()], resolve: { alias: { '@': `${root}src` }, dedupe: ['vue'] }, server: { host: '127.0.0.1', port: PORT, strictPort: true, fs: { allow: [root] } } })
await server.listen()
const browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, args: ['--use-mock-keychain', '--password-store=basic'] })
const page = await browser.newPage()
const errors = []
page.on('pageerror', e => errors.push(e.message))

const Q = '请查一下违约金上限的规定'
const DOC_A = { id: 11, name: '股份认购协议.docx', fileType: 'docx' }
const DOC_B = { id: 13, name: '公司章程.docx', fileType: 'docx' }

/** `answer`: what the server says to the next questions ('consent' | 'down' | 'ok'); `empty`: a new chat */
const open = async ({ empty = false } = {}) => {
  await page.goto(`http://127.0.0.1:${PORT}/`)
  await page.waitForFunction(() => window.ready)
  await page.addStyleTag({ content: `${tokens}\nhtml,body,#app {margin:0;height:100%;font-family:system-ui;} *{box-sizing:border-box;} view,scroll-view{display:block;} text{display:inline;} #app{height:100dvh;}` })
  await page.evaluate((empty) => {
    sessionStorage.removeItem('awd_chat_draft_carry')
    window.answer = 'consent'
    const json = body => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })
    const fetch = window.fetch
    window.fetch = async (url, options = {}) => {
      if (!String(url).endsWith('/api/agent/chat') || window.answer === 'ok') return fetch(url, options)
      window.chatPosts.push(JSON.parse(options.body))
      if (window.answer === 'down') throw new TypeError('Failed to fetch')
      return json({ code: 1, reason: 'cross_border_consent_required', message: 'consent' })
    }
    const request = window.uni.request
    window.uni.request = (options) => (String(options.url).includes('/api/ai/cross-border-consent')
      ? options.success?.({ statusCode: 200, data: { code: 0, data: { site: 'cn', mainlandModel: { id: 'mainland/model', name: '内地模型' } } } })
      : request(options))
    window.box = () => { const all = [...document.querySelectorAll('.chat-input-rich')]; return all.find(el => el.offsetParent !== null) || all.at(-1) }
    window.type = (text) => { const el = window.box(); el.append(text); el.dispatchEvent(new InputEvent('input', { bubbles: true })) }
    if (empty) window.chat.startNewChat()
  }, empty)
  await rest()
}
const rest = () => page.evaluate(() => new Promise(resolve => setTimeout(resolve, 120)))
const ask = async (text) => {
  await page.evaluate(async (text) => { window.lastToast = null; if (text) window.type(text); await window.chatState.handleSubmit('steer') }, text)
  await rest()
}
const look = () => page.evaluate(() => {
  const clone = window.box().cloneNode(true)
  clone.querySelectorAll('[data-file-id]').forEach(el => el.remove())
  return {
    words: clone.textContent.trim(),
    cards: document.querySelectorAll('.awd-consent-card').length,
    posts: window.chatPosts,
    toast: window.lastToast,
    files: window.chatState.contextFiles.map(f => String(f.id)),
    images: window.chatState.pastedImages.length,
    stash: (JSON.parse(sessionStorage.getItem('awd_chat_draft_carry') || 'null') || {}).text || '',
    asked: window.chatState.bubbles.filter(b => b.role === 'USER').map(b => b.content),
  }
})
/** nth 0 = agree, 1 = use the mainland model */
const answerCard = async (answer, nth = 0) => {
  await page.waitForFunction(n => document.querySelectorAll('.awd-consent-card .awd-consent-accept').length > n, { timeout: 3000 }, nth)
  await page.evaluate(({ answer, nth }) => { window.answer = answer; document.querySelectorAll('.awd-consent-card .awd-consent-accept')[nth].click() }, { answer, nth })
  await rest()
}
const setTab = async (tab) => { await page.evaluate((tab) => { window.chatFixtureProps.activeTab = tab }, tab); await rest() }

const cases = {
  '1 first question: the card is not a failed send and the words are not put back': async () => {
    await open({ empty: true })
    await ask(Q)
    const s = await look()
    assert.equal(s.cards, 1)
    assert.equal(s.toast, null)
    assert.equal(s.words, '')
    assert.equal(s.stash, Q, 'still safe across a reload')
  },
  '1 a send that really failed still says so and puts the words back': async () => {
    await open({ empty: true })
    await page.evaluate(() => { window.answer = 'down' })
    await ask(Q)
    const s = await look()
    assert.match(String(s.toast), /草稿/)
    assert.equal(s.words, Q)
  },
  '2 later question: once accepted, box and stash are cleared': async () => {
    await open()
    await ask(Q)
    assert.equal((await look()).toast, null)
    await answerCard('ok')
    const s = await look()
    assert.equal(s.posts.length, 2)
    assert.equal(s.posts[1].message, Q)
    assert.deepEqual([s.words, s.stash, s.cards], ['', '', 0])
    assert.equal(s.asked.filter(q => q === Q).length, 1)
  },
  '2 the mainland model: same question, cleared the same way': async () => {
    await open()
    await ask(Q)
    await answerCard('ok', 1)
    const s = await look()
    assert.equal(s.posts.length, 2)
    assert.deepEqual([s.words, s.stash, s.cards], ['', '', 0])
  },
  '2 words typed since stay': async () => {
    await open({ empty: true })
    await ask(Q)
    await page.evaluate(() => window.type('另外一个问题'))
    await answerCard('ok')
    const s = await look()
    assert.equal(s.posts.at(-1).message, Q)
    assert.equal(s.words, '另外一个问题')
    assert.equal(s.stash, '')
  },
  '2 a file added since stays, and is not sent along': async () => {
    await open()
    await ask(Q)
    await page.evaluate(() => window.chat.addFile({ id: '12', name: '附件清单.xlsx', fileType: 'xlsx' }))
    await rest()
    await answerCard('ok')
    const s = await look()
    assert.deepEqual(s.posts.at(-1).contextItems, [])
    assert.deepEqual(s.files, ['12'])
  },
  '2 the files of the question go out again, however often it is stopped': async () => {
    await open({ empty: true })
    await page.evaluate(() => window.chat.addFile({ id: '12', name: '附件清单.xlsx', fileType: 'xlsx' }))
    await rest()
    await ask(Q)
    await answerCard('consent')
    await answerCard('ok')
    const s = await look()
    assert.equal(s.posts.length, 3)
    for (const post of s.posts) assert.deepEqual(post.contextItems.map(i => i.id), ['12'])
    assert.deepEqual(s.files, ['12'], 'files stay for the next question, as after any send')
    assert.equal(s.words, '')
  },
  '2 not accepted after agreeing: still kept, and a later retry clears it': async () => {
    await open()
    await ask(Q)
    await answerCard('consent')
    let s = await look()
    assert.deepEqual([s.words, s.stash, s.cards], [Q, Q, 1])
    await answerCard('ok')
    s = await look()
    assert.deepEqual([s.words, s.stash, s.cards], ['', '', 0])
  },
  '2 asking the same thing again later is a new question': async () => {
    await open()
    await ask(Q)
    await answerCard('ok')
    await page.evaluate(() => { window.chatState.isStreaming = false })
    await ask(Q)
    const s = await look()
    assert.equal(s.posts.length, 3)
    assert.notEqual(s.posts[2].clientRequestId, s.posts[1].clientRequestId)
  },
  '2 the user starts another chat instead: their words come along': async () => {
    await open({ empty: true })
    await ask(Q)
    await page.evaluate(() => window.chat.startNewChat())
    await rest()
    assert.equal((await look()).words, Q)
    await ask()
    await page.evaluate(() => window.chat.loadMessages('another', [{ id: 'u', role: 'USER', content: '旧问题' }, { id: 'a', role: 'ASSISTANT', content: '<final>旧回答</final>' }]))
    await rest()
    assert.equal((await look()).words, Q)
  },
  '2 a ready-made question is not the words of the user: it stays behind': async () => {
    await open({ empty: true })
    await page.evaluate(() => { window.chat.sendQuickPrompt('示例问题') })
    await rest()
    assert.equal((await look()).cards, 1)
    await page.evaluate(() => window.chat.startNewChat())
    await rest()
    const s = await look()
    assert.deepEqual([s.words, s.stash], ['', ''])
  },
  '3 another document in front: the card stays, and works again back on the first one': async () => {
    await open()
    await setTab(DOC_A)
    await ask(Q)
    await setTab(DOC_B)
    await answerCard('ok')
    let s = await look()
    assert.equal(s.posts.length, 1)
    assert.equal(s.cards, 1)
    assert.equal(s.words, Q)
    await setTab(DOC_A)
    await answerCard('ok')
    s = await look()
    assert.equal(s.posts.length, 2)
    assert.equal(s.posts[1].activeContext.id, '11')
    assert.deepEqual([s.words, s.cards], ['', 0])
  },
  '3 stopped while answering: a failed rollback keeps the card, two clicks send once': async () => {
    await open()
    await page.evaluate(() => { window.answer = 'ok' })
    await ask(Q)
    await page.evaluate(() => {
      const last = window.chatState.bubbles.at(-1)
      last.consentRequired = true; last.isStreaming = false; window.chatState.isStreaming = false
      const request = window.uni.request
      window.uni.request = (options) => {
        if (!String(options.url).includes('/api/agent/history/rollback')) return request(options)
        if (window.rollbackFails) return options.success?.({ statusCode: 500, data: { code: 500, message: 'locked' } })
        setTimeout(() => request(options), 60)
      }
      window.rollbackFails = true
    })
    await answerCard('ok')
    let s = await look()
    assert.deepEqual([s.posts.length, s.cards], [1, 1])
    await page.evaluate(() => { window.rollbackFails = false; window.chatState.retryAfterConsent(window.chatState.bubbles.length - 1) })
    await page.evaluate(() => window.chatState.retryAfterConsent(window.chatState.bubbles.length - 1))
    await rest()
    s = await look()
    assert.equal(s.posts.length, 2)
    assert.equal(await page.evaluate(() => window.rollbackCalls.length), 1)
  },
  '4 the question keeps its identity through every resend, and a rollback is reported': async () => {
    await open({ empty: true })
    await page.evaluate(() => { window.chatFixtureProps.onMenuState = () => { window.menuStates++ }; window.chat.sendQuickPrompt('示例问题') })
    await rest()
    const asked = await page.evaluate(() => window.chat.lastAsked())
    assert.equal(asked.text, '示例问题')
    const state = () => page.evaluate(id => [window.chat.turnState(id), window.chat.lastAsked()?.id === id], asked.id)
    assert.deepEqual(await state(), ['waiting', true])
    await answerCard('ok')
    assert.deepEqual(await state(), ['running', true])
    // Stopped again while answering: this resend gets a new request number
    await page.evaluate(() => { const last = window.chatState.bubbles.at(-1); last.consentRequired = true; last.isStreaming = false; window.chatState.isStreaming = false; window.chatState.agentRunStatus = 'ERROR' })
    await answerCard('ok')
    const { posts } = await look()
    assert.notEqual(posts.at(-1).clientRequestId, posts[0].clientRequestId)
    assert.deepEqual(await state(), ['running', true])
    await page.evaluate(() => { const last = window.chatState.bubbles.at(-1); last.status = 'finished'; last.isStreaming = false; window.chatState.isStreaming = false })
    await rest()
    assert.deepEqual(await state(), ['finished', true])
    await page.evaluate(() => { window.menuStates = 0; window.chatState.openRollbackDialog(window.chatState.bubbles.at(-2), window.chatState.bubbles.length - 2); return window.chatState.confirmRollback() })
    await rest()
    assert.equal((await state())[0], 'gone')
    assert.ok(await page.evaluate(() => window.menuStates) > 0, 'the workbench hears about it')
  },
}

let failed = 0
try {
  await page.setViewport({ width: 420, height: 860 })
  for (const [name, run] of Object.entries(cases)) {
    try { await run(); console.log('ok   ', name) } catch (e) { failed++; console.log('FAIL ', name, '\n      ', String(e.message).split('\n').slice(0, 12).join('\n       ')) }
  }
  if (errors.length) { failed++; console.log('FAIL  page errors', errors) }
} finally {
  await browser.close()
  await server.close()
}
console.log(failed ? `${failed} FAILED` : 'PASS: cross-border consent card')
process.exit(failed ? 1 : 0)
