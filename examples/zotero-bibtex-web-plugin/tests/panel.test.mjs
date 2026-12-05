// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Panel smoke test: the real index.html + scripts in JSDOM, with a stub host bridge (no network,
// no real host). Checks: library discovery, search, formatting, insert through awd.doc.insertText,
// host language, and readable errors.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'

const require = createRequire(new URL('../../../frontend/package.json', import.meta.url))
const { JSDOM } = require('jsdom')
const read = (p) => readFileSync(new URL('../' + p, import.meta.url), 'utf8')
const html = read('web/index.html')
const scripts = ['web/l10n.js', 'web/i18n.js', 'web/citations.js', 'web/panel.js'].map(read)
const files = { 'refs/library.bib': read('tests/fixtures/library.bib'), 'zotero.json': read('tests/fixtures/library.csl.json') }
const settle = async () => { for (let i = 0; i < 10; i++) await new Promise((r) => setImmediate(r)) }

async function panel({ language = 'en-US', stored = {}, insert } = {}) {
  const dom = new JSDOM(html, { runScripts: 'outside-only', url: 'https://plugin.invalid/' })
  const storage = { ...stored }
  const inserted = []
  dom.window.awd = {
    ready: async () => ({ pluginId: 'zotero-bibtex-web-plugin', projectId: 1, language, theme: 'light' }),
    files: {
      list: async () => Object.keys(files).concat('brief.docx').map((path) => ({ path })),
      read: async (path) => ({ path, content: files[path], truncated: false })
    },
    storage: { get: async (k) => storage[k] ?? null, set: async (k, v) => { storage[k] = v } },
    doc: { insertText: async (text) => { if (insert) return insert(text); inserted.push(text) } },
    events: { on: () => () => {} }
  }
  for (const s of scripts) dom.window.eval(s)
  await settle()
  const $ = (id) => dom.window.document.getElementById(id)
  return {
    dom, $, storage, inserted,
    choose: async (path) => { $('library').value = path; $('library').dispatchEvent(new dom.window.Event('change')); await settle() },
    search: async (q) => { $('query').value = q; $('query').dispatchEvent(new dom.window.Event('input')); await settle() },
    style: async (s) => { $('style').value = s; $('style').dispatchEvent(new dom.window.Event('change')); await settle() },
    rows: () => [...$('results').querySelectorAll('li .cite')].map((el) => el.firstChild.textContent)
  }
}

test('lists only .bib/.json files, loads one, searches and inserts the formatted citation', async (t) => {
  const p = await panel()
  t.after(() => p.dom.window.close())
  assert.deepEqual([...p.$('library').options].map((o) => o.value), ['', 'refs/library.bib', 'zotero.json'])
  assert.equal(p.$('library').options[0].textContent, 'Choose a .bib or .json file')

  await p.choose('refs/library.bib')
  assert.equal(p.$('status').textContent, '3 entries loaded from refs/library.bib.')
  assert.equal(p.storage.library, 'refs/library.bib')

  await p.search('brandeis')
  assert.deepEqual(p.rows(), ['(Warren & Brandeis, 1890)'])
  assert.equal(p.$('count').textContent, '1 of 1 entries')

  await p.style('apa')
  assert.match(p.rows()[0], /^Warren, S\. D\., & Brandeis, L\. D\. \(1890\)\./)
  assert.equal(p.storage.style, 'apa')

  p.$('results').querySelector('button').click()
  await settle()
  assert.deepEqual(p.inserted, [p.rows()[0]])
  assert.equal(p.$('status').textContent, 'Citation inserted as a tracked change.')
})

test('remembers the last library and style; Chinese host gets Chinese UI', async (t) => {
  const p = await panel({ language: 'zh-CN', stored: { library: 'zotero.json', style: 'chicago' } })
  t.after(() => p.dom.window.close())
  assert.equal(p.dom.window.document.documentElement.lang, 'zh-CN')
  assert.equal(p.$('library').value, 'zotero.json')
  assert.equal(p.$('style').value, 'chicago')
  assert.equal(p.$('status').textContent, '已从 zotero.json 载入 2 条。')
  assert.equal(p.$('results').querySelector('button').textContent, '插入')
  await p.search('nobody')
  assert.equal(p.$('results').textContent, '没有匹配的条目。')
})

test('insert without an open Word document shows a readable hint', async (t) => {
  const p = await panel({ insert: () => Promise.reject(Object.assign(new Error('no doc'), { code: 'no_active_document' })) })
  t.after(() => p.dom.window.close())
  await p.choose('refs/library.bib')
  p.$('results').querySelector('button').click()
  await settle()
  assert.equal(p.$('status').textContent, 'Open a Word document first, then place the cursor where the citation goes.')
})

test('untrusted library text renders as text, not markup', async (t) => {
  files['evil.bib'] = '@misc{x, author = {<img src=x onerror=alert(1)>}, title = {<script>bad()</script>}, year = 2024}'
  const p = await panel()
  t.after(() => { p.dom.window.close(); delete files['evil.bib'] })
  await p.choose('evil.bib')
  await p.style('apa')
  assert.equal(p.$('results').querySelector('img'), null)
  assert.equal(p.$('results').querySelector('script'), null)
  assert.equal(p.rows().length, 1)
  assert.match(p.rows()[0], /\(2024\)\. <script>bad\(\)<\/script>\.$/)
})
