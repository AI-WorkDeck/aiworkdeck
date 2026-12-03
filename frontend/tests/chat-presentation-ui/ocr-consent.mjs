// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1901: AI reads under「扫描件识别：每次询问」ask in the chat. Real ChatInterface + SSE parser +
// card; all API requests are synthetic. Allow once / skip post the choice and re-send the original request
// once the stopped turn has ended; closing the card posts nothing and re-sends nothing.
import assert from 'node:assert/strict'
import { readFileSync, mkdirSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import puppeteer from 'puppeteer-core'
const root = fileURLToPath(new URL('../../', import.meta.url))
const fixture = fileURLToPath(new URL('./', import.meta.url))
const output = process.env.AWD_SHOTS || '/tmp/awd-ocr-consent-ui-1901'
mkdirSync(output, { recursive: true })
const source = readFileSync(`${root}src/App.vue`, 'utf8')
const tokens = source.slice(source.indexOf("html,\nhtml[data-theme='light']"), source.indexOf('</style>', source.indexOf("html,\nhtml[data-theme='light']")))
const server = await createServer({ configFile: false, root: fixture, plugins: [vue()], resolve: { alias: { '@': `${root}src` }, dedupe: ['vue'] }, server: { host: '127.0.0.1', port: 5238, strictPort: true, fs: { allow: [root] } } })
await server.listen()
const browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const page = await browser.newPage(), errors = [], blocked = []
page.on('pageerror', error => errors.push(error.message))
await page.setRequestInterception(true)
page.on('request', request => {
  if (/^https?:/.test(request.url()) && !request.url().startsWith('http://127.0.0.1:5238/')) { blocked.push(request.url()); request.abort() }
  else request.continue()
})
const send = (event, data) => page.evaluate(({ event, data }) => window.sseController.enqueue(new TextEncoder().encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`)), { event, data })
const files = Array.from({ length: 10 }, (_, i) => ({ id: 100 + i, name: `合成证据-${i + 1}.jpg` }))
const prompt = async (id) => {
  const conversationId = await page.evaluate(() => window.chatState.currentConversationId)
  await send('client_action', { action: 'ocr_consent_required', conversationId, decisionId: id, version: '2026-10-21', files,
    notice: '云端识别会将页面图片发送至阿里云 OCR，平台通道按页消耗 Credits。' })
  await page.waitForSelector('.ocr-consent')
}
const submit = (text) => page.evaluate(async (text) => {
  document.querySelector('.chat-input-rich').textContent = text
  await window.chatState.handleSubmit('steer')
}, text)
const sleep = (ms) => new Promise(resolve => setTimeout(resolve, ms))
try {
  await page.setViewport({ width: 440, height: 1000 })
  await page.goto('http://127.0.0.1:5238/')
  await page.waitForFunction(() => window.ready)
  await page.addStyleTag({ content: `${tokens}\nhtml,body,#app{margin:0;height:100%;font-family:system-ui}*{box-sizing:border-box}view,scroll-view{display:block}text{display:inline}#app{height:100dvh}` })
  await page.evaluate(() => {
    window.consentPosts = []
    const request = uni.request
    uni.request = options => {
      if (options.url.includes('/api/ocr/consent/choice')) {
        window.consentPosts.push(options.data); options.success({ statusCode: 200, data: { code: 0, data: { accepted: true } } }); return {}
      }
      return request(options)
    }
  })

  // 1. Card lists the files (8 shown + "and N more"), the notice and three choices
  await submit('对照卷宗核对起诉状')
  await page.waitForFunction(() => window.chatState.isStreaming)
  await prompt('consent-1')
  const shown = await page.$$eval('.ocr-consent-file', els => els.map(e => e.textContent))
  assert.equal(shown.length, 8)
  assert.equal(shown[0], '合成证据-1.jpg')
  assert.match(await page.$eval('.ocr-consent-more', e => e.textContent), /2/)
  assert.equal((await page.$$('.ocr-consent-actions button')).length, 3)
  await page.screenshot({ path: output + '/consent-light.png' })

  // 2. Allow once: posted at once; the original request is re-sent only after the stopped turn ends
  await page.click('.ocr-consent-actions button.primary')
  await page.waitForFunction(() => window.consentPosts.length === 1)
  assert.deepEqual(await page.evaluate(() => {
    const p = window.consentPosts[0]; return { choice: p.choice, decisionId: p.decisionId, version: p.version }
  }), { choice: 'once', decisionId: 'consent-1', version: '2026-10-21' })
  assert.equal(await page.evaluate(() => window.chatPosts.length), 1, 'no re-send while the original reply still streams')
  await send('bubble_end', { status: 'awaiting_input', reason: 'component_required' })
  await page.waitForFunction(() => window.chatPosts.length === 2)
  assert.equal(await page.evaluate(() => window.chatPosts.at(-1).message), '对照卷宗核对起诉状')
  assert.equal(await page.$('.ocr-consent'), null, 'card closes after the hand-off')

  // 3. Skip: same hand-off with choice=skip (the tool then reads without those files)
  await prompt('consent-2')
  await page.evaluate(() => { document.documentElement.dataset.theme = 'dark' })
  await page.screenshot({ path: output + '/consent-dark.png' })
  await page.click('.ocr-consent-actions button:nth-child(3)')
  await page.waitForFunction(() => window.consentPosts.length === 2)
  assert.equal(await page.evaluate(() => window.consentPosts[1].choice), 'skip')
  await send('bubble_end', { status: 'awaiting_input', reason: 'component_required' })
  await page.waitForFunction(() => window.chatPosts.length === 3)

  // 4. Close: nothing posted, nothing re-sent
  await prompt('consent-3')
  await page.click('.ocr-consent-x')
  await send('bubble_end', { status: 'awaiting_input', reason: 'component_required' })
  await sleep(600)
  assert.equal(await page.$('.ocr-consent'), null)
  assert.equal(await page.evaluate(() => window.consentPosts.length), 2)
  assert.equal(await page.evaluate(() => window.chatPosts.length), 3)

  assert.deepEqual(errors, [])
  assert.deepEqual(blocked, [])
  console.log('ocr consent card: all checks passed; screenshots in ' + output)
} finally {
  await browser.close()
  await server.close()
}
