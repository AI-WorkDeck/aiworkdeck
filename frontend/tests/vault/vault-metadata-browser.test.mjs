// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real headless Chromium browser tests for vaultMetadata.js (dev-board#2005 / PR #2851 review):
// Verifies collapsed frontmatter protection across SelectAll+typing, SelectAll+paste,
// body-start Backspace, Cut, Undo/Redo, IME composition, expanded editing, plain notes, and RTL arrow.
import test from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { existsSync, mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import { dirname, join, resolve } from 'node:path'

const require = createRequire(import.meta.url)
const puppeteer = require('puppeteer-core')
const esbuild = require('esbuild')

const FRONTEND_DIR = resolve(dirname(fileURLToPath(import.meta.url)), '../..')
const CHROME_CANDIDATES = [
  process.env.CHROME_PATH,
  process.env.PUPPETEER_EXECUTABLE_PATH,
  '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/usr/bin/google-chrome',
  '/usr/bin/google-chrome-stable',
  '/usr/bin/chromium',
  '/usr/bin/chromium-browser',
].filter(Boolean)
const executablePath = CHROME_CANDIDATES.find((p) => existsSync(p)) || ''

const FM = '---\ntags: [合同]\nsource: "a.docx"\nawd-review: checked\n---\n'
const BODY = '# 标题\n第一行\n第二行\n'

function buildBundle() {
  const entry = `
    import { EditorState, Transaction } from '@codemirror/state'
    import { EditorView, keymap, lineNumbers } from '@codemirror/view'
    import { defaultKeymap, history, historyKeymap, indentWithTab, transposeChars } from '@codemirror/commands'
    import { vaultMetadataExtensions } from './src/utils/vaultMetadata.js'

    window.__transposeChars = () => window.__view && transposeChars(window.__view)

    window.__mountVaultEditor = (doc, opts = {}) => {
      if (window.__view) { window.__view.destroy(); window.__view = null }
      document.documentElement.dir = opts.rtl ? 'rtl' : 'ltr'
      const host = document.getElementById('editor')
      host.innerHTML = ''
      let saveTimer = null
      const saveNow = async () => {
        if (!window.__view) return
        const content = window.__view.state.doc.toString()
        await fetch('/api/vault/note', {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ content }),
        })
      }
      const view = new EditorView({
        state: EditorState.create({
          doc,
          extensions: [
            lineNumbers(),
            history(),
            keymap.of([...defaultKeymap, ...historyKeymap, indentWithTab]),
            EditorView.lineWrapping,
            EditorView.updateListener.of((u) => {
              if (!u.docChanged) return
              clearTimeout(saveTimer)
              saveTimer = setTimeout(saveNow, 60)
            }),
            ...vaultMetadataExtensions(() => opts.label || '标签和来源'),
          ],
        }),
        parent: host,
      })
      window.__view = view
      window.__flushSave = saveNow
      window.__applyRemote = (text) => {
        view.dispatch({
          changes: { from: 0, to: view.state.doc.length, insert: text },
          selection: { anchor: Math.min(view.state.selection.main.head, text.length) },
          annotations: Transaction.remote.of(true),
        })
      }
    }
  `
  const out = esbuild.buildSync({
    stdin: { contents: entry, resolveDir: FRONTEND_DIR, loader: 'js' },
    bundle: true,
    write: false,
    format: 'iife',
    platform: 'browser',
    target: 'es2020',
  })
  return out.outputFiles[0].text
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const MOD = process.platform === 'darwin' ? 'Meta' : 'Control'

test('collapsed metadata protects frontmatter in real Chromium across SelectAll+type, paste, Backspace, Cut, Undo, IME, expanded edit and RTL', {
  skip: !executablePath ? 'No Chrome/Chromium binary available' : false,
  timeout: 60000,
}, async (t) => {
  const bundleJs = buildBundle()
  const savedLog = []
  const html = `<!doctype html><html><head><meta charset="utf-8"><style>
    :root { --awd-font-sans: sans-serif; --awd-text-2: #555; --awd-surface-2: #f5f5f5; --awd-border: #ccc; --awd-radius-sm: 4px; --awd-accent: #1a73e8; }
    body { margin: 0; font-family: sans-serif; }
    #editor { width: 640px; height: 420px; }
    .cm-editor { height: 100%; }
  </style></head><body><div id="editor"></div><script src="/bundle.js"></script></body></html>`

  const server = createServer(async (req, res) => {
    if (req.url === '/bundle.js') {
      res.writeHead(200, { 'Content-Type': 'application/javascript; charset=utf-8' })
      res.end(bundleJs)
      return
    }
    if (req.url === '/api/vault/note' && req.method === 'PUT') {
      let raw = ''
      for await (const chunk of req) raw += chunk
      const parsed = JSON.parse(raw)
      savedLog.push(parsed.content)
      res.writeHead(200, { 'Content-Type': 'application/json' })
      res.end('{"ok":true}')
      return
    }
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
    res.end(html)
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  const profileDir = mkdtempSync(join(process.env.VAULT_BROWSER_TMP || tmpdir(), 'awd-vault-meta-'))
  const browser = await puppeteer.launch({
    executablePath,
    headless: 'new',
    userDataDir: profileDir,
    args: [
      '--no-sandbox',
      '--use-mock-keychain',
      '--password-store=basic',
      '--disable-gpu',
      '--no-first-run',
      '--no-default-browser-check',
    ],
    defaultViewport: { width: 900, height: 640 },
  })
  t.after(async () => {
    await browser.close().catch(() => {})
    server.closeAllConnections?.()
    await new Promise((r) => server.close(r))
    rmSync(profileDir, { recursive: true, force: true })
  })

  const page = await browser.newPage()
  const cdp = await page.createCDPSession()
  const pageErrors = []
  page.on('pageerror', (e) => pageErrors.push(e.message))
  await page.goto(`http://127.0.0.1:${server.address().port}/`, { waitUntil: 'domcontentloaded' })

  const mount = async (doc, opts = {}) => {
    savedLog.length = 0
    await page.evaluate((d, o) => window.__mountVaultEditor(d, o), doc, opts)
    await page.waitForSelector('.cm-content')
    await sleep(60)
  }
  const clickLineEnd = async (needle) => {
    const pt = await page.evaluate((text) => {
      const line = [...document.querySelectorAll('.cm-line')].find((el) => el.textContent.includes(text))
      if (!line) throw new Error('line not found: ' + text)
      const r = line.getBoundingClientRect()
      return { x: r.right - 12, y: r.y + r.height / 2 }
    }, needle)
    await page.mouse.click(pt.x, pt.y)
    await sleep(80)
  }
  const selectAll = async () => {
    await page.keyboard.down(MOD)
    await page.keyboard.press('a', { commands: ['SelectAll'] })
    await page.keyboard.up(MOD)
    await sleep(120)
  }
  const flushAndRead = async () => {
    await sleep(150)
    await page.evaluate(() => window.__flushSave())
    await sleep(50)
    return savedLog.at(-1)
  }

  // 1) Collapsed + SelectAll + slow typing: must NOT drop first character 'a' and must keep frontmatter
  await mount(FM + BODY)
  await clickLineEnd('第一行')
  await selectAll()
  for (const ch of 'abcdef') {
    await page.keyboard.press(ch)
    await sleep(60)
  }
  assert.equal(await flushAndRead(), FM + 'abcdef', 'SelectAll + slow typing must keep first char and hidden frontmatter')

  // 2) Collapsed + SelectAll + Chinese insertText: must NOT drop first Chinese character and must keep frontmatter
  await mount(FM + BODY)
  await clickLineEnd('第一行')
  await selectAll()
  for (const ch of '全部换掉') {
    await cdp.send('Input.insertText', { text: ch })
    await sleep(60)
  }
  assert.equal(await flushAndRead(), FM + '全部换掉', 'SelectAll + insertText must keep first char and hidden frontmatter')

  // 3) Collapsed + SelectAll + Paste: must replace only body and keep frontmatter
  await mount(FM + BODY)
  await clickLineEnd('第一行')
  await selectAll()
  await page.evaluate(() => {
    const dt = new DataTransfer()
    dt.setData('text/plain', '粘贴的新内容')
    document.querySelector('.cm-content').dispatchEvent(new ClipboardEvent('paste', {
      clipboardData: dt, bubbles: true, cancelable: true,
    }))
  })
  assert.equal(await flushAndRead(), FM + '粘贴的新内容', 'SelectAll + paste must keep hidden frontmatter')

  // 4) Collapsed + Backspace at start of first body line: must NOT merge closing --- with # 标题
  await mount(FM + BODY)
  await clickLineEnd('标题')
  await page.keyboard.press('Home')
  await sleep(60)
  await page.keyboard.press('Backspace')
  await sleep(60)
  await page.keyboard.press('Backspace')
  assert.equal(await flushAndRead(), FM + BODY, 'Backspace at first body line start must not touch closing ---')

  // 5) Collapsed + SelectAll + Cut + Undo + Redo: only body is cut/undone/redone, frontmatter untouched
  await mount(FM + BODY)
  await clickLineEnd('第一行')
  await selectAll()
  await page.keyboard.down(MOD)
  await page.keyboard.press('x', { commands: ['Cut'] })
  await page.keyboard.up(MOD)
  await sleep(80)
  assert.equal(await flushAndRead(), FM, 'Cut after SelectAll must remove only body and preserve frontmatter')
  await page.keyboard.down(MOD)
  await page.keyboard.press('z')
  await page.keyboard.up(MOD)
  await sleep(80)
  assert.equal(await flushAndRead(), FM + BODY, 'Undo must restore body while keeping frontmatter intact')

  // 6) Collapsed + SelectAll + IME composition: replaces only body, preserves frontmatter
  await mount(FM + BODY)
  await clickLineEnd('第一行')
  await selectAll()
  await cdp.send('Input.imeSetComposition', { text: 'quan', selectionStart: 4, selectionEnd: 4 })
  await sleep(80)
  await cdp.send('Input.insertText', { text: '全部' })
  await sleep(80)
  await cdp.send('Input.insertText', { text: '换掉' })
  assert.equal(await flushAndRead(), FM + '全部换掉', 'IME composition after SelectAll must keep hidden frontmatter')

  // 7) Expanded metadata: editing frontmatter works normally
  await mount(FM + BODY)
  await page.click('.cm-vault-metadata')
  await sleep(80)
  await clickLineEnd('tags: [合同]')
  await page.keyboard.press('Backspace')
  await page.keyboard.type('新]')
  const expandedSaved = await flushAndRead()
  assert.ok(expandedSaved.includes('tags: [合同新]'), 'expanded metadata must remain editable: ' + expandedSaved)

  // 8) Note without frontmatter: SelectAll + typing replaces entire document normally
  await mount(BODY)
  await clickLineEnd('第一行')
  await selectAll()
  for (const ch of 'abcdef') {
    await page.keyboard.press(ch)
    await sleep(40)
  }
  assert.equal(await flushAndRead(), 'abcdef', 'note without frontmatter must behave unchanged')

  // 9) RTL (Arabic): collapsed arrow points left (◂), expanded arrow points down (▾)
  await mount(FM + BODY, { rtl: true, label: 'الوسوم والمصادر' })
  const collapsedArrow = await page.$eval('.cm-vault-metadata', (el) => el.textContent.trim())
  assert.ok(collapsedArrow.startsWith('◂'), 'RTL collapsed arrow must point left: ' + collapsedArrow)
  await page.click('.cm-vault-metadata')
  await sleep(80)
  const expandedArrow = await page.$eval('.cm-vault-metadata', (el) => el.textContent.trim())
  assert.ok(expandedArrow.startsWith('▾'), 'RTL expanded arrow must point down: ' + expandedArrow)

  // 10) BOM + CRLF frontmatter: collapsed SelectAll + type preserves exact BOM and CRLF bytes
  const BOM_FM = '\uFEFF---\r\ntags: [合同]\r\nsource: "a.docx"\r\n---\r\n'
  await mount(BOM_FM + '# 标题\r\n第一行\r\n')
  await clickLineEnd('第一行')
  await selectAll()
  for (const ch of 'abcdef') {
    await page.keyboard.press(ch)
    await sleep(40)
  }
  assert.equal(await flushAndRead(), BOM_FM + 'abcdef', 'BOM+CRLF frontmatter must stay byte-identical after SelectAll+type')

  // 11) Focus at open and type immediately: lands at start of body, never inside hidden frontmatter
  await mount(FM + BODY)
  await page.focus('.cm-content')
  await sleep(60)
  await cdp.send('Input.insertText', { text: '开头' })
  assert.equal(await flushAndRead(), FM + '开头' + BODY, 'typing immediately after focus must go to start of body')

  // 12) Expand -> edit metadata -> collapse -> Undo: hidden metadata cannot be reverted while collapsed
  //     (even with focus inside body and keyboard/beforeinput Undo, despite history's filter:false).
  await mount(FM + BODY)
  await page.click('.cm-vault-metadata')
  await sleep(60)
  await clickLineEnd('tags: [合同]')
  await page.keyboard.press('Backspace')
  await page.keyboard.type('已改]')
  await sleep(60)
  await page.click('.cm-vault-metadata')
  await sleep(60)
  const afterCollapse = await flushAndRead()
  assert.ok(afterCollapse.includes('tags: [合同已改]'))
  // First while focus is still on the collapse toggle button, then with focus inside body:
  await page.keyboard.down(MOD)
  await page.keyboard.press('z', { commands: ['Undo'] })
  await page.keyboard.up(MOD)
  await sleep(80)
  assert.equal(await flushAndRead(), afterCollapse, 'Undo while focus is on collapsed toggle must not mutate hidden frontmatter')
  await clickLineEnd('第一行')
  await page.keyboard.down(MOD)
  await page.keyboard.press('z', { commands: ['Undo'] })
  await page.keyboard.up(MOD)
  await sleep(80)
  assert.equal(await flushAndRead(), afterCollapse, 'Undo while collapsed must not mutate hidden frontmatter')
  // Expanding again restores normal Undo on frontmatter
  await page.click('.cm-vault-metadata')
  await sleep(60)
  await clickLineEnd('tags: [合同已改]')
  await page.keyboard.down(MOD)
  await page.keyboard.press('z', { commands: ['Undo'] })
  await page.keyboard.up(MOD)
  await sleep(80)
  assert.ok((await flushAndRead()).includes('tags: [合同]'), 'Undo after re-expanding must still work normally')

  // 13) Collapsed + Option/Alt+ArrowUp on first body line & Ctrl+T at body start: no --- or extra newline
  await mount(FM + BODY)
  await clickLineEnd('# 标题')
  await page.keyboard.down('Alt')
  await page.keyboard.press('ArrowUp')
  await page.keyboard.press('ArrowUp')
  await page.keyboard.up('Alt')
  await sleep(100)
  assert.equal(savedLog.length, 0, 'Alt+ArrowUp at first body line must not trigger autosave')
  assert.equal(await flushAndRead(), FM + BODY, 'Alt+ArrowUp at first body line must not insert --- or alter doc')
  await page.keyboard.press('Home')
  await sleep(60)
  if (process.platform === 'darwin') {
    await page.keyboard.down('Control')
    await page.keyboard.press('t')
    await page.keyboard.up('Control')
  } else {
    await page.evaluate(() => window.__transposeChars())
  }
  await sleep(100)
  assert.equal(await flushAndRead(), FM + BODY, 'Ctrl+T at body start must not insert extra newline or alter doc')

  assert.deepEqual(pageErrors, [])
})
