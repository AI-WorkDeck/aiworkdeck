// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Opens the page of every hand-written panel the way its package holds it (web/ and the SDK, in an older app also
// awd-brand.js) and reads the screen: no token, and no other product's name.
import test from 'node:test'
import assert from 'node:assert/strict'
import { cpSync, existsSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { JSDOM, VirtualConsole } from 'jsdom'
import { panelBrand } from '../../src/config/brand.js'
import { BUSINESS_PLUGINS } from '../../scripts/business-plugin-stamp.mjs'

const ROOT = fileURLToPath(new URL('../../../', import.meta.url))
const PLUGINS = join(ROOT, 'official-plugins')
const HAND_WRITTEN = readdirSync(PLUGINS).filter((d) => existsSync(join(PLUGINS, d, 'web/index.html')) && !BUSINESS_PLUGINS.includes(d))
const TITLED = ['project-im', 'lawfirm-management', 'dpia-workbench', 'tencent-meeting']

/** What a user can read on the page: title, text, and the attributes that are shown or read out. */
function screen(document) {
  const texts = [document.title]
  for (const el of document.querySelectorAll('body, body *')) {
    if (/^(SCRIPT|STYLE)$/.test(el.tagName)) continue
    for (const n of el.childNodes) if (n.nodeType === 3) texts.push(n.data)
    for (const a of ['placeholder', 'aria-label', 'title', 'alt']) if (el.hasAttribute(a)) texts.push(el.getAttribute(a))
  }
  return texts.map((t) => t.trim()).filter(Boolean)
}

async function open(id, language, { brand, packaged, projectId }) {
  const dir = mkdtempSync(join(tmpdir(), 'awd-panel-'))
  let dom
  try {
    cpSync(join(PLUGINS, id, 'web'), dir, { recursive: true })
    cpSync(join(ROOT, 'sdk/plugin-sdk/awd-plugin-sdk.js'), join(dir, 'awd-plugin-sdk.js'))
    let html = readFileSync(join(dir, 'index.html'), 'utf8')
    if (packaged) {
      writeFileSync(join(dir, 'awd-brand.js'), `window.AWD_PACKAGED_BRAND = ${JSON.stringify(packaged)}`)
      html = html.replace(/<script\b/, '<script src="awd-brand.js"></script><script')
    }
    const app = { posted: 0 }
    app.postMessage = (message) => {
      app.posted++
      if (message?.type === 'call') setTimeout(() => dom.window.dispatchEvent(new dom.window.MessageEvent('message', { source: app, data: { awd: 1, type: 'result', seq: message.seq, ...(message.method === 'context.get' ? { ok: true, result: context } : { ok: false, error: { code: 'unavailable', message: 'x' } }) } })))
    }
    const context = { pluginId: id, projectId, language, theme: 'light', themeTokens: {}, ...(brand ? { brand } : {}) }
    dom = new JSDOM(html, {
      url: pathToFileURL(join(dir, 'index.html')).href, runScripts: 'dangerously', resources: 'usable', pretendToBeVisual: true, virtualConsole: new VirtualConsole(),
      beforeParse(window) {
        Object.defineProperty(window, 'parent', { value: app, configurable: true })
        window.matchMedia ??= () => ({ matches: false, addEventListener() {}, removeEventListener() {} })
      },
    })
    await new Promise((done) => dom.window.addEventListener('load', done))
    dom.window.dispatchEvent(new dom.window.MessageEvent('message', { source: app, data: { awd: 1, type: 'init', context } }))
    for (let i = 0; i < 60; i++) { await new Promise((done) => setTimeout(done, 100)); if (i > 1 && screen(dom.window.document).length > 1) break }
    return { texts: screen(dom.window.document), title: dom.window.document.title, context: dom.window.awd?.context }
  } finally { dom?.window.close(); rmSync(dir, { recursive: true, force: true }) }
}

const acme = (language) => { const texts = { ...panelBrand(language).texts, brand: 'Acme Desk', 'brand.short': 'Acme' }; return { id: 'acme', name: 'Acme Desk', shortName: 'Acme', mark: '', texts } }

for (const id of HAND_WRITTEN) {
  test(`${id}: no token and no other name on the page, in this app and in an older one`, async () => {
    await Promise.all(['zh-CN', 'en-US', 'tr-TR'].flatMap((language) => [1, null].flatMap((projectId) => [{ brand: acme(language) }, { packaged: { [language]: acme(language).texts } }].map(async (app) => {
      const { texts, title, context } = await open(id, language, { ...app, projectId })
      const at = `${id} ${language} ${app.packaged ? 'older app' : 'this app'}`
      if (!id.startsWith('theme-')) assert.equal(context?.language, language, `${at}: opened`)
      assert.ok(texts.length > 1, at)
      assert.deepEqual(texts.filter((t) => /\[\[|AI WorkDeck/.test(t)), [], at)
      if (TITLED.includes(id)) assert.match(title, /Acme Desk/, at)
    }))))
  })
}
