// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// AI PPT result in the chat. Real ChatInterface + SSE parser + BackgroundTaskIndicator; all API requests are
// synthetic. A failed run says at once that nothing was made (the "starting" note no longer reads as
// generating, the minimized ring does not show 100%); a run that made only some slides lists the missing pages
// and offers "regenerate only the missing pages", whose 4xx reason stays in the bubble.
// PPT_SHOTS_ONLY=1 only takes the screenshots (used to capture the old behaviour from a master checkout).
import assert from 'node:assert/strict'
import { readFileSync, mkdirSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import puppeteer from 'puppeteer-core'
const root = fileURLToPath(new URL('../../', import.meta.url))
const fixture = fileURLToPath(new URL('./', import.meta.url))
const output = process.env.AWD_SHOTS || '/tmp/awd-ppt-result-ui'
const prefix = process.env.PPT_SHOT_PREFIX || 'after'
const shotsOnly = process.env.PPT_SHOTS_ONLY === '1'
mkdirSync(output, { recursive: true })
const source = readFileSync(`${root}src/App.vue`, 'utf8')
const tokens = source.slice(source.indexOf("html,\nhtml[data-theme='light']"), source.indexOf('</style>', source.indexOf("html,\nhtml[data-theme='light']")))
const server = await createServer({ configFile: false, root: fixture, plugins: [vue()], resolve: { alias: { '@': `${root}src` }, dedupe: ['vue'] }, server: { host: '127.0.0.1', port: 5243, strictPort: true, fs: { allow: [root, fileURLToPath(new URL('../../node_modules', import.meta.url))] } } })
await server.listen()
const browser = await puppeteer.launch({
  executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  headless: true, args: ['--use-mock-keychain', '--password-store=basic'],
})
const page = await browser.newPage(), errors = []
page.on('pageerror', error => errors.push(error.message))
const send = (event, data) => page.evaluate(({ event, data }) => window.sseController.enqueue(new TextEncoder().encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`)), { event, data })
const sleep = (ms) => new Promise(resolve => setTimeout(resolve, ms))
const lastText = () => page.evaluate(() => [...document.querySelectorAll('.assistant-root-wrapper')].slice(-2).map(e => e.textContent).join('\n'))

const startPpt = async () => {
  await page.evaluate(async () => {
    await window.loadFixture('single')
    window.chatState.pptConfigData = { topic: '股权收购尽调汇报', projectId: '1', fileName: '尽调汇报.pptx' }
    window.chatState.pptExportEditable = false
    await window.chatState.confirmPptGeneration()
  })
  await page.waitForFunction(() => window.sseController)
  return page.evaluate(() => window.chatState.currentConversationId)
}
const runTask = async (conversationId, taskId, success) => {
  await send('background_task_start', { taskId, taskType: 'PPTX_GENERATE', conversationId, estimatedDurationSec: 120 })
  await send('task_progress', { taskId, progress: 60, message: '正在生成第 3 页', stage: 'images' })
  await sleep(150)
  // minimize the indicator while it runs: the failure must still be visible
  await page.click('.minimize-btn').catch(() => {})
  await send('background_task_complete', { taskId, success, error: success ? null : 'images failed' })
}
const base = (conversationId, taskId) => ({ conversationId, taskId, projectId: 1, exportEditable: false, retryOf: false })

try {
  await page.setViewport({ width: 460, height: 900 })
  await page.goto('http://127.0.0.1:5243/')
  await page.waitForFunction(() => window.ready)
  await page.addStyleTag({ content: `${tokens}\nhtml,body,#app{margin:0;height:100%;font-family:system-ui}*{box-sizing:border-box}view,scroll-view{display:block}text{display:inline}#app{height:100dvh}` })
  await page.evaluate(() => {
    const request = uni.request
    uni.request = options => {
      if (options.url.includes('/api/agent/ppt/generate')) { options.success({ statusCode: 200, data: { status: 'ok' } }); return {} }
      if (options.url.includes('/api/agent/ppt/retry-missing')) {
        window.retryBodies = [...(window.retryBodies || []), options.data]
        setTimeout(() => options.success({ statusCode: 409, data: { status: 'error', message: '这份文件正在被修改，请稍后再试' } }), 300)
        return {}
      }
      return request(options)
    }
  })

  // 1. Failed: images could not be made
  let cid = await startPpt()
  await runTask(cid, 'task-fail', false)
  await send('ppt_generation_result', { ...base(cid, 'task-fail'), status: 'failed', code: 'IMAGES_FAILED', plannedPages: 5, slideCount: null, missingPages: [], fileId: null, fileName: null })
  await sleep(400)
  await page.screenshot({ path: `${output}/${prefix}-failed.png` })
  if (!shotsOnly) {
    const text = await lastText()
    assert.ok(!/开始生成|进度条/.test(text), 'starting note rewritten: ' + text)
    assert.match(text, /PPT 没有生成出来/)
    assert.match(text, /没有返回任何一页/)
    assert.match(text, /不带图片/)
    assert.equal(await page.$('.minimized-circle'), null, 'indicator expanded on failure')
  }
  await page.evaluate(() => Object.keys(window.chatState.backgroundTasks).forEach(k => delete window.chatState.backgroundTasks[k]))

  // 2. Partial: 2 of 5 slides made; retry button; 4xx reason stays in the bubble
  cid = await startPpt()
  await runTask(cid, 'task-partial', true)
  await send('ppt_generation_result', { ...base(cid, 'task-partial'), status: 'partial', code: 'IMAGES_FAILED', plannedPages: 5, slideCount: 2, missingPages: [1, 2, 5], fileId: 123, fileName: '尽调汇报.pptx' })
  await sleep(400)
  await page.screenshot({ path: `${output}/${prefix}-partial.png` })
  if (!shotsOnly) {
    const text = await lastText()
    assert.match(text, /5 页里有 3 页没做出来：第 1、2、5 页/)
    assert.match(text, /现在共 2 页/)
    await page.evaluate(() => { window.confirmBodies = []; uni.showModal = (o) => { window.confirmBodies.push(o.content); o.success({ confirm: true }) } })
    await page.click('.ppt-retry-link')
    await page.waitForFunction(() => document.querySelector('.ppt-retry-link')?.classList.contains('is-running'))
    assert.match(await page.evaluate(() => window.confirmBodies[0]), /另存|新文件/)
    await page.screenshot({ path: `${output}/${prefix}-partial-retrying.png` })
    await page.waitForSelector('.ppt-retry-error')
    assert.deepEqual(await page.evaluate(() => JSON.parse(JSON.stringify(window.retryBodies[0]))), { conversationId: cid, projectId: 1, fileId: 123, exportEditable: false, language: 'zh' })
    assert.match(await page.$eval('.ppt-retry-error', e => e.textContent), /这份文件正在被修改/)
    await page.screenshot({ path: `${output}/${prefix}-partial-retry-error.png` })
  }
  await page.evaluate(() => Object.keys(window.chatState.backgroundTasks).forEach(k => delete window.chatState.backgroundTasks[k]))

  // 2b. Success: a "created" line with the file name; clicking it asks to open that file
  cid = await startPpt()
  await runTask(cid, 'task-ok', true)
  await send('ppt_generation_result', { ...base(cid, 'task-ok'), status: 'succeeded', code: null, plannedPages: 6, slideCount: 6, missingPages: [], fileId: 321, fileName: '尽调汇报.pptx' })
  await sleep(400)
  await page.screenshot({ path: `${output}/${prefix}-succeeded.png` })
  if (!shotsOnly) {
    assert.match(await lastText(), /PPT 已生成，共 6 页/)
    assert.match(await page.$eval('.ppt-file-row', e => e.textContent), /已创建：\s*尽调汇报\.pptx/)
    await page.evaluate(() => { window.openedFiles = []; window.autoOpenFiles = false })
    await page.click('.ppt-file-link')
    assert.deepEqual(await page.evaluate(() => JSON.parse(JSON.stringify(window.openedFiles))), [{ name: '尽调汇报.pptx', fileId: 321 }])
  }
  await page.evaluate(() => Object.keys(window.chatState.backgroundTasks).forEach(k => delete window.chatState.backgroundTasks[k]))

  // 3. Failed before any background task (AI PPT not set up)
  cid = await startPpt()
  await send('ppt_generation_result', { ...base(cid, null), status: 'failed', code: 'NOT_CONFIGURED', plannedPages: null, slideCount: null, missingPages: [], fileId: null, fileName: null })
  await sleep(400)
  await page.screenshot({ path: `${output}/${prefix}-not-configured.png` })
  if (!shotsOnly) assert.match(await lastText(), /设置/)

  // 4. Same in English
  await page.goto('http://127.0.0.1:5243/?lang=en-US')
  await page.waitForFunction(() => window.ready)
  await page.addStyleTag({ content: `${tokens}\nhtml,body,#app{margin:0;height:100%;font-family:system-ui}*{box-sizing:border-box}view,scroll-view{display:block}text{display:inline}#app{height:100dvh}` })
  await page.evaluate(() => {
    const request = uni.request
    uni.request = options => options.url.includes('/api/agent/ppt/generate') ? (options.success({ statusCode: 200, data: { status: 'ok' } }), {}) : request(options)
  })
  cid = await startPpt()
  await runTask(cid, 'task-en', true)
  await send('ppt_generation_result', { ...base(cid, 'task-en'), status: 'partial', code: 'IMAGES_BUSY', plannedPages: 5, slideCount: 2, missingPages: [1, 2, 5], fileId: 123, fileName: 'deck.pptx' })
  await sleep(400)
  await page.screenshot({ path: `${output}/${prefix}-partial-en.png` })
  if (!shotsOnly) assert.match(await lastText(), /3 of 5 slides could not be made/)

  assert.deepEqual(errors, [])
  console.log(`ppt-result UI: ${shotsOnly ? 'screenshots taken' : 'all checks passed'} -> ${output}`)
} finally {
  await browser.close()
  await server.close()
}
