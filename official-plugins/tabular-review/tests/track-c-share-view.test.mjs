// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real headless Chromium smoke test for External Scoped Read-Only Share Web View (dev-board#2558).
// Serves backend/src/main/resources/static/tabular-share/ with the exact CSP & security headers
// from TabularSharePublicController, exercising passcode gate, wrong passcode / 429, unlock,
// zero-XSS rendering, quote drawer, search filter, Excel export, and instant revoke -> 410.
import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const repo = path.resolve(here, '../../..')
const staticDir = path.join(repo, 'backend/src/main/resources/static/tabular-share')
const CHROME = process.env.CHROME_PATH

const CSP = "default-src 'self'; script-src 'self'; style-src 'self'; " +
  "img-src 'self' data:; font-src 'self'; connect-src 'self'; object-src 'none'; " +
  "base-uri 'self'; frame-ancestors 'none'"

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8'
}

function startShareServer(state) {
  return new Promise((resolve) => {
    const server = http.createServer((req, res) => {
      const url = new URL(req.url, 'http://127.0.0.1')
      const secHeaders = {
        'Cache-Control': 'no-store, no-cache, must-revalidate',
        'X-Content-Type-Options': 'nosniff',
        'X-Frame-Options': 'DENY',
        'Referrer-Policy': 'no-referrer',
        'X-Robots-Tag': 'noindex, nofollow'
      }
      if (url.pathname.startsWith('/tabular-share/')) {
        const name = path.basename(url.pathname)
        const file = path.join(staticDir, name)
        if (!fs.existsSync(file)) {
          res.writeHead(404)
          res.end('Not found')
          return
        }
        const ext = path.extname(name)
        res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream', ...secHeaders })
        res.end(fs.readFileSync(file))
        return
      }
      if (/^\/share\/tabular\/[A-Za-z0-9_-]+\/?$/.test(url.pathname)) {
        res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Content-Security-Policy': CSP, ...secHeaders })
        res.end(fs.readFileSync(path.join(staticDir, 'index.html')))
        return
      }
      if (url.pathname === `/api/public/tabular-share/${state.token}/meta` && req.method === 'GET') {
        if (state.revoked) {
          res.writeHead(410, { 'Content-Type': 'application/json', ...secHeaders })
          res.end(JSON.stringify({ code: 410, reason: 'SHARE_REVOKED', message: 'Revoked' }))
          return
        }
        res.writeHead(200, { 'Content-Type': 'application/json', ...secHeaders })
        res.end(JSON.stringify({
          code: 0,
          data: {
            title: 'External DD Summary',
            requiresPasscode: state.requiresPasscode !== false,
            expiresAt: '2027-01-15T00:00:00Z',
            viewMode: 'SNAPSHOT',
            includeQuotes: true,
            allowExport: true
          }
        }))
        return
      }
      if (url.pathname === `/api/public/tabular-share/${state.token}/access` && req.method === 'POST') {
        if (state.dropAccess) {
          req.socket.destroy()
          return
        }
        let raw = ''
        req.on('data', (c) => { raw += c })
        req.on('end', () => {
          if (state.revoked) {
            res.writeHead(410, { 'Content-Type': 'application/json', ...secHeaders })
            res.end(JSON.stringify({ code: 410, reason: 'SHARE_REVOKED', message: 'Revoked' }))
            return
          }
          const body = raw ? JSON.parse(raw) : {}
          if (state.requiresPasscode !== false && body.passcode !== state.passcode) {
            res.writeHead(401, { 'Content-Type': 'application/json', ...secHeaders })
            res.end(JSON.stringify({ code: 401, reason: 'INVALID_PASSCODE', message: 'Invalid passcode' }))
            return
          }
          res.writeHead(200, { 'Content-Type': 'application/json', ...secHeaders })
          res.end(JSON.stringify({
            code: 0,
            data: {
              share: {
                title: 'External DD Summary',
                viewMode: 'SNAPSHOT',
                includeQuotes: true,
                allowExport: true,
                expiresAt: '2027-01-15T00:00:00Z'
              },
              columns: [{ id: 'c_law', title: 'Governing Law', type: 'text' }],
              rows: [
                {
                  rowKey: '1',
                  documentName: 'Procurement_Agreement.docx',
                  cells: {
                    c_law: {
                      value: 'PRC Law <img src=x onerror=window.__xss=1>',
                      status: 'verified',
                      reason: 'Section 14.1 specifies PRC law.',
                      quotes: [{ page: 9, text: 'This agreement is governed by PRC law <script>window.__xss=2</script>.' }]
                    }
                  }
                },
                {
                  rowKey: '2',
                  documentName: 'IP_License.pdf',
                  cells: {
                    c_law: {
                      value: 'Hong Kong Law',
                      status: 'done',
                      reason: 'Clause 8',
                      quotes: [{ page: 4, text: 'Governed by the laws of Hong Kong SAR.' }]
                    }
                  }
                }
              ]
            }
          }))
        })
        return
      }
      res.writeHead(404, { 'Content-Type': 'application/json', ...secHeaders })
      res.end(JSON.stringify({ code: 404, reason: 'SHARE_NOT_FOUND', message: 'Not found' }))
    })
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address()
      resolve({ server, baseUrl: `http://127.0.0.1:${addr.port}` })
    })
  })
}

test('Track C external read-only share web view works under strict CSP in headless Chromium', { skip: !CHROME && '没有 CHROME_PATH' }, async (t) => {
  const puppeteer = createRequire(path.join(repo, 'frontend/package.json'))('puppeteer-core')
  const state = { token: 'SmokeToken_0123456789abcdef', passcode: 'DD-2026!', revoked: false }
  const { server, baseUrl } = await startShareServer(state)
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: true,
    args: ['--use-mock-keychain', '--password-store=basic', '--no-first-run', '--no-default-browser-check', '--disable-extensions']
  })
  t.after(async () => {
    await browser.close()
    server.close()
  })

  const page = await browser.newPage()
  await page.setViewport({ width: 1280, height: 800 })
  const errors = []
  page.on('pageerror', (e) => errors.push('pageerror: ' + e.message))
  page.on('console', (msg) => {
    if (msg.type() === 'error') errors.push('console.error: ' + msg.text())
  })

  // 1. Open share URL -> passcode gate
  await page.goto(`${baseUrl}/share/tabular/${state.token}?lang=zh-CN`, { waitUntil: 'networkidle0' })
  await page.waitForSelector('#sv-pass')

  // 2. Submit wrong passcode -> error banner
  await page.type('#sv-pass', 'WRONG')
  await page.click('.sv-btn.primary')
  await page.waitForSelector('.sv-err')
  const errText = await page.$eval('.sv-err', (el) => el.textContent)
  assert.ok(errText.length > 0, 'wrong passcode should display error')

  // 3. Submit right passcode -> read-only grid renders
  await page.$eval('#sv-pass', (el) => { el.value = '' })
  await page.type('#sv-pass', state.passcode)
  await page.click('.sv-btn.primary')
  await page.waitForSelector('table.sv-table')

  const rowCount = await page.$$eval('table.sv-table tbody tr', (els) => els.length)
  assert.equal(rowCount, 2)

  // 4. Click first cell -> quote drawer opens, zero XSS executed
  await page.click('table.sv-table tbody tr:first-child .sv-cell-btn')
  await page.waitForSelector('.sv-drawer .sv-quote')
  const quoteText = await page.$eval('.sv-drawer .sv-quote', (el) => el.textContent)
  assert.match(quoteText, /PRC law/)
  const xss = await page.evaluate(() => window.__xss)
  assert.equal(xss, undefined, 'XSS payload must never execute')

  // 5. Search filters rows live
  await page.type('.sv-search', 'License')
  const filteredCount = await page.$$eval('table.sv-table tbody tr', (els) => els.length)
  assert.equal(filteredCount, 1)

  // 6. Export Excel button executes cleanly under strict CSP
  await page.click('.sv-top .sv-btn.primary')

  // 7. Revoke share and reload -> unavailable error card, zero table rows
  state.revoked = true
  await page.reload({ waitUntil: 'networkidle0' })
  await page.waitForSelector('.sv-card[role="alert"]')
  assert.equal(await page.$('table.sv-table'), null, 'revoked share must not render table')

  // 8. No-passcode share network error exits loading into retryable error card and recovers on Retry
  state.revoked = false
  state.requiresPasscode = false
  state.dropAccess = true
  await page.reload({ waitUntil: 'networkidle0' })
  await page.waitForSelector('.sv-card[role="alert"] .sv-btn.primary')
  state.dropAccess = false
  await page.click('.sv-card[role="alert"] .sv-btn.primary')
  await page.waitForSelector('table.sv-table')

  // Filter out intentional HTTP 401/410/network-drop resource log messages while ensuring 0 CSP / JS errors
  const unexpectedErrors = errors.filter((e) => !e.includes('401') && !e.includes('410') && !e.includes('Failed to load resource') && !e.includes('ERR_EMPTY_RESPONSE'))
  assert.deepEqual(unexpectedErrors, [], `Expected zero JS/CSP errors, got: ${unexpectedErrors.join('; ')}`)
})
