// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real ChatInterface and send pipeline; synthetic identity, materials and HTTP only.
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
const server = await createServer({ configFile: false, root: fixture, plugins: [vue()], resolve: { alias: { '@': `${root}src` }, dedupe: ['vue'] }, server: { host: '127.0.0.1', port: 5197, strictPort: true, fs: { allow: [root] } } })
await server.listen()
const browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const page = await browser.newPage()
const errors = []
page.on('pageerror', e => errors.push(e.message))
const switchSelector = '.decision-assist-switch'
const summarySelector = '.decision-assist-summary'
// 开关在右上角「⋯」菜单里（dev-board#2460）：读状态前先打开菜单
const openMenu = async () => {
  if (!await page.$('.chat-more-menu')) { await page.click('.chat-more-btn'); await page.waitForSelector('.chat-more-menu') }
}
const state = async () => { await openMenu(); return page.$eval(switchSelector, el => el.getAttribute('aria-checked')) }
const expanded = async () => { await openMenu(); return page.$eval('.decision-assist', el => el.open) }
const switchVisible = async () => { await openMenu(); return page.$eval(switchSelector, el => el.checkVisibility()) }
const expandControl = async () => {
  await openMenu()
  const before = await state()
  if (!await expanded()) await page.click(summarySelector)
  assert.equal(await expanded(), true)
  assert.equal(await switchVisible(), true)
  assert.equal(await state(), before, 'expanding the explanation must not change consent')
}
const open = async (query = '') => {
  await page.goto(`http://127.0.0.1:5197/${query}`)
  await page.waitForFunction(() => window.ready)
  await page.addStyleTag({ content: `${tokens}\nhtml,body,#app {margin:0;height:100%;font-family:system-ui;} *{box-sizing:border-box;} view,scroll-view{display:block;} text{display:inline;} #app{height:100dvh;}` })
}
const submit = (text, mode = 'steer') => page.evaluate(async ({ text, mode }) => {
  document.querySelector('.chat-input-rich').textContent = text
  await window.chatState.handleSubmit(mode)
  return window.chatPosts.at(-1)
}, { text, mode })
try {
  await page.setViewport({ width: 350, height: 860 })
  await open()
  assert.equal(await state(), 'false')
  assert.equal(await expanded(), false, 'Jev explanation is collapsed by default')
  assert.equal(await switchVisible(), false, 'the opt-in switch is hidden until expanded')
  assert.match(await page.$eval(summarySelector, el => el.textContent), /了解并使用智能决策辅助（实验）.*已关闭/)
  assert.equal((await submit('默认关闭的合成问题')).decisionAssistEnabled, false)
  await expandControl()
  await page.click(summarySelector)
  assert.equal(await expanded(), false)
  assert.equal(await state(), 'false', 'collapsing the explanation must not enable consent')
  await expandControl()
  await page.click(switchSelector)
  assert.equal(await state(), 'true')
  await page.click(summarySelector)
  assert.equal(await expanded(), false)
  assert.equal(await switchVisible(), false)
  assert.equal(await state(), 'true', 'collapsing the explanation must not disable consent')
  assert.equal(await page.$eval('.decision-assist-summary-state', el => el.checkVisibility()), true)
  assert.match(await page.$eval('.decision-assist-summary-state', el => el.textContent), /已开启/)
  for (const key of ['Enter', 'Space']) {
    await page.focus(summarySelector)
    await page.keyboard.press(key)
    assert.equal(await expanded(), true, `${key} expands the native disclosure`)
    assert.equal(await switchVisible(), true)
    assert.equal(await state(), 'true')
    await page.keyboard.press(key)
    assert.equal(await expanded(), false, `${key} collapses the native disclosure`)
    assert.equal(await switchVisible(), false)
    assert.equal(await state(), 'true', `${key} disclosure activation preserves consent`)
  }
  await expandControl()
  assert.match(await page.$eval('.decision-assist-hint', el => el.textContent), /费用.*稍慢/)
  assert.equal(await page.$eval('.decision-assist-details', el => el.open), false)
  await page.click('.decision-assist-details > summary')
  assert.match(await page.$eval('.decision-assist-details', el => el.textContent), /本次输入.*工具类目.*工具名.*OpenRouter.*TypeSafe Jev/)
  assert.match(await page.$eval('.decision-assist-details', el => el.textContent), /附件、历史会话或文档正文.*粘贴/)
  assert.match(await page.$eval('.decision-assist-details', el => el.textContent), /2.5 秒.*原流程/)
  await page.click('.decision-assist-details > summary')
  await page.focus(switchSelector)
  await page.keyboard.press('Space')
  assert.equal(await state(), 'false', 'Space toggles the actual switch')
  await page.keyboard.press('Enter')
  assert.equal(await state(), 'true', 'Enter toggles the actual switch')
  for (const mode of ['steer', 'queue']) {
    const payload = await submit(`合成${mode}问题`, mode)
    assert.equal(payload.decisionAssistEnabled, true)
    assert.equal(payload.submissionMode, mode)
  }
  // Regeneration must carry the current setting through its rollback request.
  await open()
  await submit('重新生成的合成问题')
  // A real submission records its context snapshot; historical fixture rows do not.
  // Finish the synthetic reply because this fixture does not emit SSE bubble_end.
  await page.evaluate(() => {
    const reply = window.chatState.bubbles.filter(b => b.role === 'ASSISTANT').at(-1)
    reply.content = '<final>合成回答。</final>'
    reply.isStreaming = false
    window.chatState.isStreaming = false
  })
  await page.click('.message-row.assistant:last-child .msg-regen-btn')
  await page.waitForSelector('[data-rollback-confirm]')
  const beforeRegenerate = await page.evaluate(() => window.chatPosts.length)
  await page.$eval('[data-rollback-confirm]', el => el.dispatchEvent(new CustomEvent('tap', { bubbles: true })))
  await page.waitForFunction(n => window.chatPosts.length > n, {}, beforeRegenerate)
  assert.equal(await page.evaluate(() => window.chatPosts.at(-1).decisionAssistEnabled), true)
  // Persist and restore only the signed-in user's choice.
  await open()
  assert.equal(await state(), 'true')
  assert.equal(await expanded(), false, 'persisted opt-in does not automatically expand the explanation')
  assert.match(await page.$eval('.decision-assist-summary-state', el => el.textContent), /已开启/)
  await page.evaluate(() => { uni.setStorageSync('checkba_user', { id: 1002 }); window.dispatchEvent(new Event('focus')) })
  assert.equal(await state(), 'false')
  assert.equal((await submit('另一用户的合成问题')).decisionAssistEnabled, false)
  await page.evaluate(() => { uni.setStorageSync('checkba_user', { id: 1001 }); window.dispatchEvent(new Event('focus')) })
  assert.equal(await state(), 'true')
  // Empty conversations keep Jev inside the closed 「⋯」 menu; the switch needs the menu and expansion.
  await page.keyboard.press('Escape')
  await page.evaluate(() => window.chat.loadMessages('synthetic-empty', []))
  await page.waitForFunction(() => !document.querySelector('.chat-more-menu'))
  assert.equal(await page.$(summarySelector), null, 'Jev stays inside the closed settings menu')
  assert.equal(await expanded(), false)
  assert.equal(await switchVisible(), false)
  await expandControl()
  // Freeze the user's setting before awaiting the active-document flush.
  await page.evaluate(() => {
    window.chatFixtureProps.activeTab = { id: 13, name: '合成材料.docx', fileType: 'docx' }
    window.chatFixtureProps.flushActiveDocument = () => new Promise(resolve => { window.finishDecisionFlush = resolve })
  })
  await page.waitForFunction(() => window.chatState.activeDocChip)
  await page.evaluate(() => {
    document.querySelector('.chat-input-rich').textContent = '发送期间切换开关'
    window.pendingDecisionSend = window.chatState.handleSubmit('steer')
  })
  await page.waitForFunction(() => window.finishDecisionFlush)
  await page.click(switchSelector)
  assert.equal(await state(), 'false')
  await page.evaluate(async () => { window.finishDecisionFlush(true); await window.pendingDecisionSend })
  assert.equal(await page.evaluate(() => window.chatPosts.at(-1).decisionAssistEnabled), true, 'in-flight send keeps its opt-in snapshot')
  assert.equal((await page.evaluate(async () => {
    window.chatFixtureProps.flushActiveDocument = null
    await Promise.resolve()
    document.querySelector('.chat-input-rich').textContent = '下一条保持关闭'
    await window.chatState.handleSubmit('queue')
    return window.chatPosts.at(-1)
  })).decisionAssistEnabled, false)
  // Sending the first message remounts the composer with advanced settings closed.
  await expandControl()
  // A new identity during that same await can never inherit the previous identity's opt-in.
  await page.click(switchSelector)
  await page.evaluate(() => {
    window.finishDecisionFlush = null
    window.chatFixtureProps.flushActiveDocument = () => new Promise(resolve => { window.finishDecisionFlush = resolve })
  })
  await page.evaluate(() => {
    document.querySelector('.chat-input-rich').textContent = '发送期间切换用户'
    window.pendingDecisionSend = window.chatState.handleSubmit('steer')
  })
  await page.waitForFunction(() => window.finishDecisionFlush)
  await page.evaluate(async () => { uni.setStorageSync('checkba_user', { id: 1002 }); window.finishDecisionFlush(true); await window.pendingDecisionSend })
  assert.equal(await page.evaluate(() => window.chatPosts.at(-1).decisionAssistEnabled), false)
  // Narrow English and Chinese controls must remain visible without horizontal overflow.
  for (const lang of ['zh-CN', 'en-US']) {
    await open(`?lang=${lang}`)
    assert.equal(await expanded(), false)
    await expandControl()
    for (const width of [320, 350, 420]) {
      await page.setViewport({ width, height: 860 })
      assert.ok(await page.$eval('.decision-assist', el => el.scrollWidth <= el.clientWidth + 1), `${lang} at ${width}px`)
    }
    await page.screenshot({ path: `/tmp/awd-decision-assist-${lang}-off.png` })
    await page.click(switchSelector)
    await page.screenshot({ path: `/tmp/awd-decision-assist-${lang}-on.png` })
    await page.click('.decision-assist-details > summary')
    assert.ok(await page.$eval('.decision-assist', el => el.scrollWidth <= el.clientWidth + 1))
    await page.screenshot({ path: `/tmp/awd-decision-assist-${lang}-details.png` })
    await page.click('.decision-assist-details > summary')
    await page.click(switchSelector)
  }
  // Desktop local-mode (dev-board#877): no checkba_user, identity comes from /api/auth/me.
  await page.evaluate(() => uni.removeStorageSync('checkba_user'))
  await open('?localUser=1003')
  assert.equal(await state(), 'false')
  await expandControl()
  await page.click(switchSelector)
  assert.equal(await state(), 'true', 'the switch must visibly flip in local-mode')
  await page.waitForFunction(() => Object.entries(window.fixtureStorage).some(([k, v]) => k.startsWith('awd_decision_assist:') && k.endsWith(':1003') && v === true))
  assert.equal((await submit('本机免登的合成问题')).decisionAssistEnabled, true)
  await open('?localUser=1003')
  await openMenu()
  await page.waitForFunction(() => document.querySelector('.decision-assist-switch').getAttribute('aria-checked') === 'true')
  assert.equal(await page.evaluate(() => window.fixtureStorage.checkba_user), undefined, 'the real user is never written into checkba_user')
  await open('?localUser=1004')
  assert.equal(await state(), 'false', 'another local identity does not inherit consent')
  await page.evaluate(() => uni.setStorageSync('checkba_user', { id: 1001 }))
  await open('?provider=local')
  await page.waitForFunction(() => window.chatState.isLocalOnlyProvider)
  await expandControl()
  assert.match(await page.$eval('.decision-assist-hint', el => el.textContent), /本地模型.*不外发内容/)
  await page.click(switchSelector)
  assert.match(await page.$eval('.decision-assist-hint', el => el.textContent), /本地模型.*不外发内容/)
  assert.deepEqual(errors, [])
  console.log('PASS: default collapse, consent-preserving mouse/keyboard disclosure, visible collapsed opt-in state, switch keyboard, per-user persistence, POST opt-in, queue/steer, frozen consent and identity changes, bilingual narrow layout')
} finally {
  await browser.close()
  await server.close()
}
