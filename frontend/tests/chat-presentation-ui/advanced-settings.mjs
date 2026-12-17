// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real ChatInterface settings disclosures; synthetic identity, conversations and HTTP only.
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
const server = await createServer({ configFile: false, root: fixture, plugins: [vue()], resolve: { alias: { '@': `${root}src` }, dedupe: ['vue'] }, server: { host: '127.0.0.1', port: 0, fs: { allow: [root] } } })
await server.listen()
const browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const page = await browser.newPage()
await page.evaluateOnNewDocument(() => { window.checkbaDesktop = {} })
const errors = []
page.on('pageerror', e => errors.push(e.message))
const visible = selector => page.$eval(selector, el => el.checkVisibility())
try {
  for (const lang of ['zh-CN', 'en-US']) {
    for (const theme of ['light', 'dark']) {
      for (const empty of [true, false]) {
        await page.setViewport({ width: 350, height: 900, deviceScaleFactor: 2 })
        await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/?lang=${lang}`)
        await page.waitForFunction(() => window.ready)
        await page.addStyleTag({ content: `${tokens}\nhtml,body,#app{margin:0;height:100%;font-family:system-ui;}*{box-sizing:border-box;}view,scroll-view{display:block;}text{display:inline;}#app{height:100dvh;}` })
        await page.evaluate(({ theme, empty }) => {
          document.documentElement.dataset.theme = theme
          if (empty) window.chat.loadMessages('synthetic-empty', [])
        }, { theme, empty })
        // dev-board#2460：工作方式、模型、编辑规则、高级设置都在右上角「⋯」里，默认收起
        await page.waitForSelector('.chat-more-btn')
        assert.equal(await page.$('.chat-more-menu'), null)
        for (const selector of ['.suggestion-toggle', '.decision-assist-summary']) assert.equal(await page.$(selector), null, `${selector} 不常驻`)
        for (const key of ['Enter', 'Space']) {
          await page.focus('.chat-more-btn')
          await page.keyboard.press(key)
          await page.waitForSelector('.chat-more-menu')
          await page.keyboard.press('Escape')
          await page.waitForFunction(() => !document.querySelector('.chat-more-menu'))
        }
        // Esc from inside the menu puts focus back on the ⋯ button
        await page.click('.chat-more-btn')
        await page.waitForSelector('.chat-more-menu')
        assert.equal(await page.$eval('.chat-more-menu', el => el.getAttribute('role')), 'dialog')
        await page.focus('.more-rules')
        await page.keyboard.press('Escape')
        await page.waitForFunction(() => !document.querySelector('.chat-more-menu'))
        assert.equal(await page.evaluate(() => document.activeElement && document.activeElement.classList.contains('chat-more-btn')), true, 'focus returns to ⋯')
        if (empty) assert.equal(await page.$eval('[data-home-task="review"]', el => el.getAttribute('role')), null, 'home tasks stay buttons')
        await page.click('.chat-more-btn')
        await page.waitForSelector('.chat-more-menu')
        const before = await page.$eval('.decision-assist-switch', el => el.getAttribute('aria-checked'))
        for (const selector of ['[data-more-mode="PLAN"]', '[data-more-mode="ASK"]', '.more-model-btn', '.more-rules', '.decision-assist-summary']) assert.equal(await visible(selector), true, selector)
        if (await page.$('.suggestion-toggle')) {
          const suggestionBefore = await page.$eval('.suggestion-toggle', el => el.getAttribute('aria-pressed'))
          await page.click('.suggestion-toggle')
          assert.notEqual(await page.$eval('.suggestion-toggle', el => el.getAttribute('aria-pressed')), suggestionBefore)
          await page.click('.suggestion-toggle')
        }
        await page.click('.decision-assist-summary')
        assert.equal(await visible('.decision-assist-switch'), true)
        assert.equal(await page.$eval('.decision-assist-switch', el => el.getAttribute('aria-checked')), before, 'opening settings never enables Jev')
        await page.click('.decision-assist-summary')
        for (const width of [320, 350, 420]) {
          await page.setViewport({ width, height: 900, deviceScaleFactor: 2 })
          assert.ok(await page.evaluate(() => {
            const shell = document.querySelector('.chat-interface').getBoundingClientRect()
            const menu = document.querySelector('.chat-more-menu').getBoundingClientRect()
            return menu.left >= shell.left - 1 && menu.right <= shell.right + 1
          }), `${lang} ${theme} ${empty} ${width}: menu stays inside the panel`)
          assert.ok(await page.$eval('.chat-more-menu', el => el.scrollWidth <= el.clientWidth + 1), `${lang} ${theme} ${empty} ${width}`)
        }
        await page.screenshot({ path: `/tmp/awd-more-${lang}-${theme}-${empty ? 'empty' : 'conversation'}-open.png` })
        assert.equal((await page.$eval('.more-rules', el => el.textContent)).trim(), lang === 'zh-CN' ? '编辑审查规则…' : 'Edit review rules…')
        await page.click('.more-rules')
        await page.waitForSelector('.bw-editor-dialog')
        assert.equal(await page.$('.chat-more-menu'), null, 'menu closes when rules open')
        assert.ok(await page.$('.fixture-workflow-tab .bw-editor-dialog'), 'rules open in the workspace host')
        assert.equal(await page.$('.chat-interface .bw-editor-dialog'), null, 'editor is outside the narrow chat')
        for (const width of [320, 600, 1000]) {
          await page.setViewport({ width, height: 900, deviceScaleFactor: 2 })
          assert.ok(await page.$eval('.bw-editor-dialog', el => el.scrollWidth <= el.clientWidth + 1), `workflow width ${width}`)
          assert.ok(await page.$eval('.bw-editor-main', el => el.scrollWidth <= el.clientWidth + 1), `workflow form width ${width}`)
        }
      }
    }
  }
  assert.deepEqual(errors, [])
  console.log('PASS: more menu default closed, Enter/Space/Esc, mode/model/rules/settings reachable, Jev consent unchanged, edit rules, empty/conversation layouts, bilingual themes, 320/350/420px')
} finally { await browser.close(); await server.close() }
