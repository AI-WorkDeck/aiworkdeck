// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#853：模型下拉的价格显示，真 ChatInterface + 真 ModelSelectorDropdown，合成 /api/ai/models 响应。
//
// 两种口径各走一遍：平台通道实付价（CNY）与厂商美元标价；空态（向下展开）与对话中（向上展开）
// 两处下拉都要打开看。截图落在 AWD_SHOTS（默认 /tmp）。无头运行。
import assert from 'node:assert/strict'
import { readFileSync, mkdirSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import puppeteer from 'puppeteer-core'

const root = fileURLToPath(new URL('../../', import.meta.url))
const fixture = fileURLToPath(new URL('./', import.meta.url))
const source = readFileSync(`${root}src/App.vue`, 'utf8')
const tokens = source.slice(source.indexOf("html,\nhtml[data-theme='light']"), source.indexOf('</style>', source.indexOf("html,\nhtml[data-theme='light']")))
const shots = process.env.AWD_SHOTS || '/tmp'
mkdirSync(shots, { recursive: true })

// 合成目录：形状照 AiModelCatalogController 的响应。价格为固定测试样本（美元 / 百万 tokens），
// 档位按后端同一规则（0.8×输入 + 0.2×输出，阈值 0.3 / 1.0 / 3.0）算好——这里只是夹具，判据在后端
const CATALOG = [
  ['deepseek/deepseek-v4-flash', 'DeepSeek V4 Flash', 'DeepSeek', 'GLOBAL', false, 0.08596, 0.17192, false],
  ['deepseek/deepseek-v4-pro', 'DeepSeek V4 Pro', 'DeepSeek', 'GLOBAL', false, 0.711312, 1.422624, false],
  ['z-ai/glm-5.2', 'GLM-5.2', '智谱', 'GLOBAL', false, 1.19, 3.74, false],
  ['moonshotai/kimi-k2.6', 'Kimi K2.6', '月之暗面', 'GLOBAL', true, 0.95, 4.0, false],
  ['moonshotai/kimi-k3', 'Kimi K3', '月之暗面', 'GLOBAL', true, 3.0, 15.0, false],
  ['moonshotai/kimi-k3.1-pro', 'Kimi K3.1 Pro', '月之暗面', 'GLOBAL', true, 2.0, 10.0, false],
  ['qwen/qwen3.8-max-0902', '通义千问 3.8 Max', '阿里云', 'GLOBAL', true, 2.0, 6.0, false],
  ['qwen/qwen3.7-flash', '通义千问 3.7 Flash', '阿里云', 'GLOBAL', true, 0.03, 0.13, true],
  ['bytedance-seed/seed-2.0-lite', '豆包 Seed 2.0 Lite', '字节跳动', 'GLOBAL', true, 0.25, 2.0, true],
  ['minimax/minimax-m3', 'MiniMax M3', 'MiniMax', 'GLOBAL', true, 0.3, 1.2, false],
  ['anthropic/claude-sonnet-5', 'Claude Sonnet 5', 'Anthropic', 'INTERNATIONAL', true, 2.0, 10.0, false],
  ['anthropic/claude-haiku-4.5', 'Claude Haiku 4.5', 'Anthropic', 'INTERNATIONAL', true, 1.0, 5.0, false],
  ['google/gemini-3.6-flash', 'Gemini 3.6 Flash', 'Google', 'INTERNATIONAL', true, 0.75, 3.75, false],
  ['openai/gpt-5.6-terra', 'GPT-5.6 Terra', 'OpenAI', 'INTERNATIONAL', true, 2.0, 12.0, true],
  ['x-ai/grok-4.5', 'Grok 4.5', 'xAI', 'INTERNATIONAL', true, 2.0, 6.0, true],
]
const level = (i, o) => { const b = 0.8 * i + 0.2 * o; return 1 + [0.3, 1.0, 3.0].filter(t => b >= t).length }
const round6 = v => Math.round(v * 1e6) / 1e6
const catalog = (priceDisplay, region = 'INTERNATIONAL') => ({
  networkRegion: region,
  networkRegionMode: 'auto',
  networkRegionBasis: region === 'GLOBAL' ? '系统地区为中国大陆（合成）' : '系统地区不在中国大陆（合成）',
  defaultModel: 'deepseek/deepseek-v4-flash',
  priceDisplay,
  models: CATALOG.filter(r => region === 'INTERNATIONAL' || r[3] === 'GLOBAL').map(([id, name, vendor, reg, vision, inP, outP, tiered]) => ({
    id, name, vendor, region: reg, contextLength: 1000000, vision, inputPricePerM: inP, outputPricePerM: outP, tiered,
    displayInputPerM: round6(inP * priceDisplay.factor), displayOutputPerM: round6(outP * priceDisplay.factor),
    priceLevel: level(inP, outP),
    aliases: id === 'qwen/qwen3.8-max-0902' ? ['qwen/qwen3.8-max'] : [],
  })),
})
const CHARGED_CNY = { basis: 'charged', channel: 'platform', currency: 'CNY', factor: 8.096, exchangeRate: 6.7468, marginMultiplier: 1.2, currencyBasis: 'reported', rateSource: 'live', rateUpdatedAt: '2026-09-23T02:00:00Z' }
const CHARGED_USD = { basis: 'charged', channel: 'platform', currency: 'USD', factor: 1.2, exchangeRate: 1, marginMultiplier: 1.2, currencyBasis: 'reported', rateSource: 'live', rateUpdatedAt: '2026-10-29T00:00:00Z' }
const LIST_PLATFORM = { basis: 'list', channel: 'platform', currency: 'USD', factor: 1, exchangeRate: null, marginMultiplier: null, currencyBasis: null, rateSource: null, rateUpdatedAt: null }

const server = await createServer({ configFile: false, root: fixture, plugins: [vue()], resolve: { alias: { '@': `${root}src` }, dedupe: ['vue'] }, server: { host: '127.0.0.1', port: 5203, strictPort: true, fs: { allow: [root, fileURLToPath(new URL('../../node_modules', import.meta.url))] } } })
await server.listen()
const browser = await puppeteer.launch({ executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const page = await browser.newPage()
const errors = []
page.on('pageerror', e => errors.push(e.message))
page.on('console', m => { if (m.type() === 'warn' && /Vue warn/.test(m.text()) && /ModelSelector/.test(m.text())) errors.push(m.text()) })

// dev-board#2460：模型选择收进右上角「⋯」菜单。旧测试里「点模型选择器」= 开/关下拉（打开时刷新目录），
// 这里用同样语义：下拉开着就关菜单；否则重新打开菜单（触发刷新）再展开模型列表。
const closeMenu = async () => {
  await page.click('.chat-more-btn')
  await page.waitForFunction(() => !document.querySelector('.chat-more-menu'))
}
const toggleModels = async () => {
  if (await page.$('.model-dropdown')) return closeMenu()
  if (await page.$('.chat-more-menu')) await closeMenu()
  await page.click('.chat-more-btn')
  await page.waitForSelector('.more-model-btn')
  await page.click('.more-model-btn')
}
const open = async (body, { lang = 'zh-CN', width = 420, empty = false } = {}) => {
  await page.setViewport({ width, height: 860, deviceScaleFactor: 2 })
  await page.evaluateOnNewDocument(b => { window.__modelsFixture = b }, body)
  await page.goto(`http://127.0.0.1:5203/?lang=${lang}`)
  await page.waitForFunction(() => window.ready)
  await page.addStyleTag({ content: `${tokens}\nhtml,body,#app {margin:0;height:100%;font-family: -apple-system,BlinkMacSystemFont,'PingFang SC','Segoe UI',sans-serif;} *{box-sizing:border-box;} view,scroll-view{display:block;} text{display:inline;} #app{height:100dvh;}` })
  await page.waitForFunction(() => window.chatState.modelGroups.length > 0)
  if (empty) await page.evaluate(() => window.chat.loadMessages('synthetic-empty', []))
  // 与旧测试直接置 showModelDropdown 同口径：直接打开菜单，不额外触发一次目录刷新
  await page.evaluate(() => { window.chatState.showMoreMenu = true })
  await page.waitForSelector('.more-model-btn')
  await page.click('.more-model-btn')
  await page.waitForSelector('.model-dropdown .model-option')
}
const rows = () => page.$$eval('.model-dropdown .model-option', els => els.map(el => ({
  name: el.querySelector('.model-option-name').textContent.trim(),
  nums: [...el.querySelectorAll('.model-price-num')].map(n => n.textContent.trim()),
  level: [...el.querySelector('.model-option-price').classList].find(c => c.startsWith('lv-')),
  cells: el.querySelectorAll('.model-level-cell.on').length,
  title: el.querySelector('.model-option-price').getAttribute('title'),
  color: getComputedStyle(el.querySelector('.model-option-price')).color,
  weight: getComputedStyle(el.querySelector('.model-option-price')).fontWeight,
  numRight: el.querySelector('.model-price-num').getBoundingClientRect().right,
  sepLeft: el.querySelector('.model-price-sep').getBoundingClientRect().left,
  nameSize: getComputedStyle(el.querySelector('.model-option-name')).fontSize,
  height: el.getBoundingClientRect().height,
})))
const footnote = () => page.$$eval('.model-footnote-line', els => els.map(e => e.textContent.trim()))
// 截图只截下拉本身（它与输入卡是一体的，截整页的话大半是对话历史）
const shot = async (name) => {
  const el = await page.$('.model-dropdown')
  await page.$eval('.model-dropdown', d => { d.scrollTop = 0 })
  await el.screenshot({ path: `${shots}/${name}-top.png` })
  await page.$eval('.model-dropdown', d => { d.scrollTop = d.scrollHeight })
  await el.screenshot({ path: `${shots}/${name}-bottom.png` })
  await page.$eval('.model-dropdown', d => { d.scrollTop = 0 })
}

try {
  // #1111: actual panel width, with long model name and token usage competing for space.
  for (const lang of ['zh-CN', 'en-US']) {
    for (const empty of [false, true]) {
      for (const width of [240, 280, 321, 340, 360, 420]) {
        await open(catalog(CHARGED_CNY), { width, lang, empty })
        await page.evaluate(() => {
          window.chatState.showMoreMenu = false
          window.chatState.currentModelName = 'DeepSeek V4 Flash'
          window.chatState.tokenUsage.totalTokens = 75553
          window.chatState.fileChanges = [{ fileId: 11, fileName: '合成协议.docx', changeType: 'MODIFIED' }]
        })
        await page.waitForFunction(() => !document.querySelector('.model-dropdown'))
        assert.equal(await page.$eval('.chat-interface', el => el.getBoundingClientRect().width), width, 'fixture uses the actual CSS panel width')
        const issues = await page.evaluate(() => {
          const issues = []
          const panel = document.querySelector('.chat-interface').getBoundingClientRect()
          const controls = [...document.querySelectorAll('.input-footer .mode-chip, .input-footer .skill-selector, .input-footer .file-add-btn, .input-footer .send-btn, .status-btn, .chat-more-btn')]
          for (const el of controls) {
            const r = el.getBoundingClientRect()
            if (r.width < 20 || r.left < panel.left || r.right > panel.right || r.bottom > innerHeight) issues.push(`${el.className}: clipped or unusable`)
          }
          for (const el of document.querySelectorAll('.status-btn-label, [data-mode-chip-label]')) {
            const range = document.createRange()
            range.selectNodeContents(el)
            if (range.getClientRects().length !== 1) issues.push(`${el.textContent}: wraps across lines`)
          }
          for (let i = 0; i < controls.length; i++) for (let j = i + 1; j < controls.length; j++) {
            const a = controls[i].getBoundingClientRect(), b = controls[j].getBoundingClientRect()
            if (a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom) issues.push('controls overlap')
          }
          return issues
        })
        await page.screenshot({ path: `${shots}/k1111-footer-${width}-${lang}-${empty ? 'empty' : 'chat'}.png` })
        assert.deepEqual(issues, [], `${width}px ${lang} ${empty ? 'empty' : 'chat'} footer layout`)
        await page.$eval('.skill-selector', el => el.dispatchEvent(new CustomEvent('tap', { bubbles: true })))
        await page.waitForSelector('.skill-dropdown')
        assert.ok(await page.$eval('.skill-dropdown', el => {
          const rect = el.getBoundingClientRect()
          const panel = document.querySelector('.chat-interface').getBoundingClientRect()
          return rect.left >= panel.left && rect.right <= panel.right && el.scrollWidth <= el.clientWidth + 1
        }), `${width}px: skill menu remains inside the panel`)
        await page.$eval('.skill-selector', el => el.dispatchEvent(new CustomEvent('tap', { bubbles: true })))
        // 「⋯」菜单在窄栏里也完整留在面板内，模型列表可选
        await toggleModels()
        await page.waitForSelector('.model-dropdown .model-option')
        assert.ok(await page.$eval('.chat-more-menu', el => {
          const rect = el.getBoundingClientRect()
          const panel = document.querySelector('.chat-interface').getBoundingClientRect()
          return rect.left >= panel.left - 1 && rect.right <= panel.right + 1 && el.scrollWidth <= el.clientWidth + 1
        }), `${width}px: settings menu remains inside the panel`)
        await page.$eval('.model-dropdown .model-option', el => el.dispatchEvent(new CustomEvent('tap', { bubbles: true })))
        await page.waitForFunction(() => !document.querySelector('.model-dropdown'))
        await page.evaluate(() => { window.chatState.showMoreMenu = false })
        await page.$eval('.chat-input-rich', el => { el.textContent = '合成布局测试'; el.dispatchEvent(new Event('input', { bubbles: true })) })
        await page.click('.send-btn')
        await page.waitForFunction(() => window.chatPosts.some(p => p.message === '合成布局测试'))
      }
    }
  }
  console.log('PASS: footer geometry and settings-menu/model/send and skill-menu bounds at 240/280/321/340/360/420px, zh/en, empty/chat')
  // ---- 1. 平台通道实付价，人民币，对话中（向上展开）----
  await open(catalog(CHARGED_CNY))
  assert.ok(await page.$('.chat-more-menu .model-dropdown.down'), '模型列表在「⋯」菜单里向下展开')
  let r = await rows()
  const k3 = r.find(x => x.name === 'Kimi K3')
  assert.deepEqual(k3.nums, ['¥24.3', '¥121'], 'Kimi K3：3×8.096=24.29、15×8.096=121.4')
  assert.equal(k3.level, 'lv-4'); assert.equal(k3.cells, 4)
  assert.match(k3.title, /旗舰/)
  const flash = r.find(x => x.name === 'DeepSeek V4 Flash')
  assert.deepEqual(flash.nums, ['¥0.70', '¥1.4'])
  assert.equal(flash.level, 'lv-1')
  assert.ok(r.every(x => x.nums.every(n => n.startsWith('¥'))), '实付价口径下全部是人民币')
  // 「/」对齐成一列、模型名字号不变
  const sepLefts = new Set(r.map(x => Math.round(x.sepLeft)))
  assert.equal(sepLefts.size, 1, `「/」没有对齐：${[...sepLefts]}`)
  assert.ok(r.every(x => x.nameSize === '13px'))
  // 档位的颜色/字重确实有层级：四档四种组合
  const styles = new Set(r.map(x => `${x.level}|${x.color}|${x.weight}`))
  assert.equal(new Set(r.map(x => x.level)).size, 4)
  assert.equal(styles.size, 4, `四档应恰好四种样式：${[...styles]}`)
  let fn = await footnote()
  assert.ok(fn[0].includes('元 / 百万 tokens') && fn[0].includes('前为输入'), fn[0])
  assert.match(fn[1], /实付价 = 厂商美元标价 × 汇率 6\.75 × 平台系数 1\.20（即时汇率，更新于 2026-09-2[23]）/)
  assert.doesNotMatch(fn[1], /汇率 8\./, '乘积不许冒充汇率')
  assert.match(fn[2], /经济.*标准.*高端.*旗舰/)
  assert.match(fn[3], /网络判定/)
  const overflow = await page.$eval('.model-dropdown', el => {
    const box = el.getBoundingClientRect()
    const lim = box.left + el.clientLeft + el.clientWidth + 1
    const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT)
    const texts = []
    while (walker.nextNode()) { const r = document.createRange(); r.selectNodeContents(walker.currentNode); const rr = r.getBoundingClientRect(); if (rr.right > lim) texts.push(walker.currentNode.textContent.slice(0, 30) + ' ' + Math.round(rr.right)) }
    return { texts: texts.slice(0, 6), sw: el.scrollWidth, cw: el.clientWidth, bw: Math.round(box.width), wide: [...el.querySelectorAll('*')].filter(c => c.getBoundingClientRect().right > box.left + el.clientLeft + el.clientWidth + 1).slice(0, 8).map(c => c.className + ' ' + Math.round(c.getBoundingClientRect().right) + '/' + Math.round(box.right)) }
  })
  assert.ok(overflow.sw <= overflow.cw + 1, '420px 下不应横向溢出 ' + JSON.stringify(overflow))
  await shot('charged-cny-up-420')

  // 窄面板（AI 面板最窄 240px 对应的输入卡约 300px 视口）
  await open(catalog(CHARGED_CNY), { width: 300 })
  assert.ok(await page.$eval('.model-dropdown', el => el.scrollWidth <= el.clientWidth + 1), '窄面板横向溢出')
  r = await rows()
  assert.ok(r.every(x => x.nums.every(n => n !== '-')))
  await shot('charged-cny-up-300')

  // ---- 2. 厂商美元标价（平台通道但没取到汇率），新对话空态（向下展开）----
  await open(catalog(LIST_PLATFORM, 'GLOBAL'), { empty: true })
  assert.ok(await page.$('.chat-more-menu .model-dropdown.down'), '空态同样在「⋯」菜单里向下展开')
  r = await rows()
  assert.equal(r.length, 10, '境内清单 10 条')
  assert.deepEqual(r.find(x => x.name === 'Kimi K3').nums, ['$3.0', '$15.0'])
  assert.deepEqual(r.find(x => x.name === '通义千问 3.7 Flash').nums, ['$0.030', '$0.13'])
  assert.equal(new Set(r.map(x => x.level)).size, 4, '境内清单四档都要有')
  fn = await footnote()
  assert.ok(fn[0].includes('美元 / 百万 tokens'), fn[0])
  assert.match(fn[1], /厂商美元标价，实际按 Credits 扣费/)
  await shot('list-usd-down-420')

  // ---- 3. 英文 ----
  await open(catalog(CHARGED_CNY), { lang: 'en-US' })
  fn = await footnote()
  assert.match(fn[0], /CNY per 1M tokens/)
  assert.match(fn[1], /Charged price = vendor USD list price × exchange rate 6\.75 × platform multiplier 1\.20 \(live rate, updated/)
  await shot('charged-cny-up-420-en')

  // 置顶「智能模式（Auto）」入口渲染
  const autoOpt = await page.$eval('.model-dropdown .model-auto-option', el => ({
    name: el.querySelector('.model-auto-name')?.textContent.trim(),
    badge: el.querySelector('.model-auto-badge')?.textContent.trim(),
    desc: el.querySelector('.model-auto-desc')?.textContent.trim(),
  }))
  assert.equal(autoOpt.name, 'Auto-select model (recommended)')
  assert.equal(autoOpt.badge, 'Recommended')
  assert.ok(autoOpt.desc.length > 10)

  // 选中一个模型仍然走 ChatInterface.selectModel（持久化 + 关闭下拉）
  await page.evaluate(() => {
    const el = [...document.querySelectorAll('.model-dropdown .model-option')].find(e => e.textContent.includes('Kimi K3'))
    el.dispatchEvent(new CustomEvent('tap', { bubbles: true }))
  })
  await page.waitForFunction(() => window.chatState.currentModelId === 'moonshotai/kimi-k3' && !document.querySelector('.model-dropdown'))
  assert.equal(await page.evaluate(() => window.fixtureStorage.ai_selected_model), 'moonshotai/kimi-k3')

  // 重新打开下拉并切回智能模式（Auto）
  await toggleModels()
  await page.waitForSelector('.model-dropdown .model-auto-option')
  await page.evaluate(() => {
    const el = document.querySelector('.model-dropdown .model-auto-option')
    el.dispatchEvent(new CustomEvent('tap', { bubbles: true }))
  })
  await page.waitForFunction(() => window.chatState.currentModelId === 'auto' && !document.querySelector('.model-dropdown'))
  assert.equal(await page.evaluate(() => window.fixtureStorage.ai_selected_model), 'auto')
  assert.equal(await page.evaluate(() => window.chatState.currentModelName), 'Auto-select model (recommended)')

  // A provider-renamed model retains the user's selection through backend-supplied aliases.
  await page.evaluate(() => {
    sessionStorage.setItem('chat-fixture-storage', JSON.stringify({
      checkba_user: { id: 1001 }, checkba_session_id: 'synthetic-session',
      ai_selected_model: 'qwen/qwen3.8-max',
    }))
  })
  await open(catalog(CHARGED_USD), { lang: 'en-US' })
  assert.equal(await page.evaluate(() => window.chatState.currentModelId), 'qwen/qwen3.8-max-0902')
  assert.equal(await page.evaluate(() => window.fixtureStorage.ai_selected_model), 'qwen/qwen3.8-max-0902')
  assert.equal(await page.evaluate(() => window.chatState.currentModelVision), true)
  assert.equal(await page.evaluate(() => window.lastToast), undefined, 'known alias does not warn or switch to the unrelated default')
  console.log('PASS: saved Qwen alias restores and persists the canonical model with vision')

  // International fresh-install regression: charged USD must not change vision capability.
  for (const lang of ['en-US', 'zh-CN']) {
    for (const empty of [false, true]) {
      await page.evaluate(() => sessionStorage.clear())
      const intl = catalog(CHARGED_USD)
      intl.models.forEach(m => { m.priceBasis = 'reference' })   // the site's platform catalogue sends it, dev-board#2835
      await open(intl, { lang, empty })
      assert.equal(await page.evaluate(() => window.chatState.currentModelId), 'auto', 'fresh profile starts in Auto')
      assert.ok(await page.$('.chat-more-menu .model-dropdown.down'))
      const capabilityRows = await page.$$eval('.model-dropdown .model-option', els => els.map(el => ({
        name: el.querySelector('.model-option-name').textContent.trim(),
        noVision: Boolean(el.querySelector('.model-novision-tag')),
        prices: [...el.querySelectorAll('.model-price-num')].map(n => n.textContent.trim()),
      })))
      for (const name of ['Kimi K3', 'Kimi K3.1 Pro']) {
        assert.equal(capabilityRows.find(row => row.name === name)?.noVision, false, `${lang} ${name}: no false no-image badge`)
      }
      assert.equal(capabilityRows.find(row => row.name === 'DeepSeek V4 Flash')?.noVision, true)
      assert.ok(capabilityRows.every(row => row.prices.every(price => price.startsWith('$'))))
      assert.deepEqual(capabilityRows.find(row => row.name === 'Kimi K3.1 Pro').prices, ['$2.4', '$12.0'])
      const notes = await footnote()
      assert.match(notes[0], lang === 'en-US' ? /USD per 1M tokens/ : /美元 \/ 百万 tokens/)
      assert.match(notes[1], lang === 'en-US' ? /^Prices include our 20% fee\. / : /^价格已包含平台加收的 20%。/)
      await shot(`charged-usd-${lang}-${empty ? 'empty' : 'chat'}`)
      for (const [name, id, vision] of [
        ['Kimi K3', 'moonshotai/kimi-k3', true],
        ['Kimi K3.1 Pro', 'moonshotai/kimi-k3.1-pro', true],
        ['DeepSeek V4 Flash', 'deepseek/deepseek-v4-flash', false],
      ]) {
        if (!await page.$('.model-dropdown')) {
          await toggleModels()
          await page.waitForSelector('.model-dropdown .model-option')
        }
        await page.evaluate(name => {
          const option = [...document.querySelectorAll('.model-dropdown .model-option')]
            .find(el => el.querySelector('.model-option-name').textContent.trim() === name)
          option.dispatchEvent(new CustomEvent('tap', { bubbles: true }))
        }, name)
        await page.waitForFunction(id => window.chatState.currentModelId === id && !document.querySelector('.model-dropdown'), {}, id)
        assert.equal(await page.evaluate(() => window.chatState.currentModelVision), vision, `${lang} ${empty ? 'empty' : 'chat'} ${name}: attachment capability`)
        assert.equal(await page.evaluate(() => window.fixtureStorage.ai_selected_model), id)
      }
    }
  }
  console.log('PASS: international charged USD, zh/en, empty/chat, K3 and K3.1 image support and text-only distinction')

  // Retained scratch chat: a local-provider snapshot must refresh without remounting.
  const refreshHooks = await page.evaluateOnNewDocument(() => {
    const listeners = new Map()
    let uniInstance
    window.refreshRequests = []
    window.heldRefreshResponses = []
    window.refreshProvider = 'OLLAMA'
    Object.defineProperty(window, 'uni', {
      configurable: true,
      get: () => uniInstance,
      set(value) {
        uniInstance = value
        value.$on = (name, fn) => {
          if (!listeners.has(name)) listeners.set(name, new Set())
          listeners.get(name).add(fn)
        }
        value.$off = (name, fn) => listeners.get(name)?.delete(fn)
        value.$emit = (name, payload) => listeners.get(name)?.forEach(fn => fn(payload))
        const request = value.request
        value.request = options => {
          const kind = String(options.url).includes('/api/ai/models') ? 'models'
            : String(options.url).includes('/api/ai/config') ? 'config' : null
          if (!kind) return request(options)
          window.refreshRequests.push(kind)
          const data = structuredClone(kind === 'models' ? window.__modelsFixture : { activeProvider: window.refreshProvider })
          const reply = () => options.success?.({ statusCode: 200, data })
          if (window.holdRefreshResponses) window.heldRefreshResponses.push(reply)
          else reply()
        }
      },
    })
  })
  const localCatalog = catalog(LIST_PLATFORM)
  localCatalog.models.forEach(model => { model.vision = false })
  await open(localCatalog, { lang: 'en-US', empty: true })
  await page.evaluate(() => {
    window.retainedChat = window.chat
    const option = [...document.querySelectorAll('.model-option')].find(el => el.querySelector('.model-option-name').textContent.trim() === 'Kimi K3')
    option.dispatchEvent(new CustomEvent('tap', { bubbles: true }))
  })
  assert.equal(await page.evaluate(() => window.chatState.currentModelVision), false)
  assert.deepEqual(await page.evaluate(() => window.chatState.availableModes.map(mode => mode.id)), ['ASK'])
  await page.evaluate(body => { window.__modelsFixture = body; window.refreshProvider = 'AWD_CLOUD' }, catalog(CHARGED_USD))
  await toggleModels()
  await page.waitForFunction(() => window.chatState.currentModelVision === true && window.chatState.availableModes.length === 3, { timeout: 5000 })
  assert.equal(await page.evaluate(() => window.chat === window.retainedChat), true)
  assert.equal(await page.evaluate(() => window.chatState.currentModelId), 'moonshotai/kimi-k3')
  assert.equal(await page.evaluate(() => window.chatState.modelPriceDisplay.basis), 'charged')
  assert.equal(await page.evaluate(() => window.chatState.modelPriceDisplay.currency), 'USD')
  assert.equal(await page.$$eval('.model-option', els => els.find(el => el.querySelector('.model-option-name').textContent.trim() === 'Kimi K3').querySelector('.model-novision-tag') !== null), false)
  // Hold an obsolete local response, change the account, then dismiss while a fresh request is queued.
  await toggleModels()
  await page.evaluate(body => { window.__modelsFixture = body; window.refreshProvider = 'OLLAMA'; window.holdRefreshResponses = true }, localCatalog)
  await toggleModels()
  await page.waitForFunction(() => window.heldRefreshResponses.length === 2)
  await toggleModels()
  await toggleModels()
  assert.equal(await page.evaluate(() => window.heldRefreshResponses.length), 2, 'repeated opens share the in-flight request pair')
  await page.evaluate(body => {
    window.__modelsFixture = body
    window.refreshProvider = 'AWD_CLOUD'
    uni.$emit('awd:account-changed', { connected: true })
    uni.$emit('awd:ai-config-changed')
    const option = [...document.querySelectorAll('.model-option')].find(el => el.querySelector('.model-option-name').textContent.trim() === 'Kimi K3.1 Pro')
    option.dispatchEvent(new CustomEvent('tap', { bubbles: true }))
    window.heldRefreshResponses.splice(0).forEach(reply => reply())
  }, catalog(CHARGED_CNY))
  await page.waitForFunction(() => window.heldRefreshResponses.length === 2)
  assert.equal(await page.evaluate(() => window.chatState.currentModelVision), true, 'invalidated local response cannot overwrite current capability')
  assert.equal(await page.evaluate(() => window.chatState.availableModes.length), 3, 'invalidated local config cannot force Ask-only')
  await page.evaluate(() => window.heldRefreshResponses.splice(0).forEach(reply => reply()))
  await page.waitForFunction(() => window.chatState.modelPriceDisplay.currency === 'CNY')
  assert.equal(await page.evaluate(() => window.chatState.currentModelId), 'moonshotai/kimi-k3.1-pro', 'selection made during refresh is preserved')
  assert.equal(await page.evaluate(() => window.chatState.currentModelVision), true)
  assert.equal(await page.$('.model-dropdown'), null, 'late refresh must not reopen a dismissed picker')
  assert.equal(await page.evaluate(() => window.refreshRequests.length), 8, 'mount, open, obsolete pair, one queued fresh pair')
  await page.removeScriptToEvaluateOnNewDocument(refreshHooks.identifier)
  console.log('PASS: retained local-to-platform refresh, current prices/provider, event coalescing, stale-response rejection and dismissal')

  assert.deepEqual(errors, [])
  console.log(`PASS: charged CNY / list USD, both placements, alignment, 4 tiers, footnote, en-US, select. Shots in ${shots}`)
} finally {
  await browser.close()
  await server.close()
}
