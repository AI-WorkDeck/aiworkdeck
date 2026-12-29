// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Opens the real feedback-console HTML in headless Chrome against synthetic local HTTP fixtures.
import test from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const acorn = require('acorn')
const puppeteer = require('puppeteer-core')

const here = dirname(fileURLToPath(import.meta.url))
const repoRoot = resolve(here, '../../..')
const consoleHtmlPath = resolve(repoRoot, 'backend/src/main/resources/static/feedback-console/index.html')

function findChrome() {
  const candidates = [
    process.env.PUPPETEER_EXECUTABLE_PATH,
    process.env.CHROME,
    '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    '/usr/bin/google-chrome',
    '/usr/bin/google-chrome-stable',
    '/usr/bin/chromium-browser',
    '/usr/bin/chromium',
  ].filter(Boolean)
  return candidates.find((p) => existsSync(p)) || null
}

function createSyntheticConsoleServer() {
  const html = readFileSync(consoleHtmlPath, 'utf8')
  const tickets = new Map([
    [101, {
      id: 101,
      userId: 42,
      username: 'synthetic_user_a',
      projectId: null,
      kind: 'BUG',
      text: '系统自动转人工复核的合成记录（general_risk）',
      voiceTranscript: null,
      page: 'mobile-assistant',
      appVersion: '0.99.1',
      platform: 'mobile-assistant-safety',
      status: 'NEW',
      triageVerdict: 'UNCLEAR',
      triageJson: JSON.stringify({
        summary: '合成系统复核摘要',
        reason: '内容安全自动转人工复核',
        severity: 'HIGH',
      }),
      prUrl: null,
      lastError: null,
      attempts: 0,
      createdAt: '2026-11-15T08:30:00',
      handledAt: null,
      resolvedAt: null,
      resolvedBy: null,
      reporterResponse: null,
      responsePublishedAt: null,
      version: 0,
      aiContentReport: true,
      priorityReview: true,
      reviewOverdue: true,
      contextJson: JSON.stringify({
        client: {
          type: 'ai-content-report',
          platform: 'mobile-assistant-safety',
          conversationId: 'conv-synthetic-101',
        },
      }),
      attachments: [],
      handlingEvents: [],
    }],
    [102, {
      id: 102,
      userId: 43,
      username: 'synthetic_user_b',
      projectId: null,
      kind: 'BUG',
      text: '用户主动提交的合成 AI 内容举报',
      voiceTranscript: null,
      page: 'mobile-assistant',
      appVersion: '0.99.1',
      platform: 'ios',
      status: 'NEW',
      triageVerdict: null,
      triageJson: null,
      prUrl: null,
      lastError: null,
      attempts: 0,
      createdAt: '2026-12-28T09:00:00',
      handledAt: null,
      resolvedAt: null,
      resolvedBy: null,
      reporterResponse: null,
      responsePublishedAt: null,
      version: 0,
      aiContentReport: true,
      priorityReview: false,
      reviewOverdue: false,
      contextJson: JSON.stringify({
        client: {
          type: 'ai-content-report',
          platform: 'ios',
          conversationId: 'conv-synthetic-102',
        },
      }),
      attachments: [],
      handlingEvents: [],
    }],
  ])

  const resolutionRequests = []
  let nextEventId = 1

  const server = createServer(async (req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1')
    const json = (status, body) => {
      res.statusCode = status
      res.setHeader('Content-Type', 'application/json; charset=utf-8')
      res.end(JSON.stringify(body))
    }

    if (url.pathname === '/feedback-console' || url.pathname === '/feedback-console/' || url.pathname === '/feedback-console/index.html') {
      res.statusCode = 200
      res.setHeader('Content-Type', 'text/html; charset=utf-8')
      res.end(html)
      return
    }
    if (url.pathname === '/favicon.ico') {
      res.statusCode = 204
      res.end()
      return
    }

    if (url.pathname.startsWith('/api/feedback')) {
      if (req.headers['x-session-id'] !== 'synthetic-admin-session') {
        json(401, { code: 4010, message: '请先登录', data: {} })
        return
      }
      if (req.method === 'GET' && url.pathname === '/api/feedback') {
        json(200, { code: 0, message: 'OK', data: { items: [...tickets.values()] } })
        return
      }
      const detailMatch = /^\/api\/feedback\/(\d+)$/.exec(url.pathname)
      if (req.method === 'GET' && detailMatch) {
        const ticket = tickets.get(Number(detailMatch[1]))
        if (!ticket) {
          json(200, { code: 1, message: '反馈不存在', data: {} })
          return
        }
        json(200, { code: 0, message: 'OK', data: ticket })
        return
      }
      const resolveMatch = /^\/api\/feedback\/(\d+)\/ai-report-resolution$/.exec(url.pathname)
      if (req.method === 'POST' && resolveMatch) {
        const id = Number(resolveMatch[1])
        const ticket = tickets.get(id)
        if (!ticket) {
          json(404, { code: 1, message: '反馈不存在', data: {} })
          return
        }
        let raw = ''
        for await (const chunk of req) raw += chunk
        const body = JSON.parse(raw || '{}')
        resolutionRequests.push({ id, body })

        if (ticket.status === 'RESOLVED') {
          json(409, { code: 1, message: '该举报已结案，不能重复处置', data: {} })
          return
        }
        if (body.expectedVersion !== ticket.version) {
          json(409, { code: 1, message: '记录已被其他人更新，请重新加载后再提交', data: {} })
          return
        }
        if (body.eventType === 'RESOLVED' && (!body.conclusion || !body.actionTaken)) {
          json(400, { code: 1, message: '结案必须填写人工核验结论和实际措施', data: {} })
          return
        }

        const now = '2026-12-29T10:30:00'
        ticket.handlingEvents.push({
          id: nextEventId++,
          eventType: body.eventType,
          conclusion: body.conclusion || null,
          actionTaken: body.actionTaken || null,
          handlerName: 'admin',
          occurredAt: now,
          evidenceRef: body.evidenceRef || null,
          reporterResponse: body.reporterResponse || null,
        })
        if (body.reporterResponse) {
          ticket.reporterResponse = body.reporterResponse
          ticket.responsePublishedAt = now
        }
        if (body.eventType === 'RESOLVED') {
          ticket.status = 'RESOLVED'
          ticket.resolvedAt = now
          ticket.resolvedBy = 'admin'
          ticket.priorityReview = false
          ticket.reviewOverdue = false
        }
        ticket.version += 1
        json(200, {
          code: 0,
          message: 'OK',
          data: { id: ticket.id, status: ticket.status, version: ticket.version },
        })
        return
      }
    }

    res.statusCode = 404
    res.end('Not found')
  })

  return { server, tickets, resolutionRequests }
}

async function closeBrowserSafely(browser) {
  if (!browser) return
  const pid = browser.process()?.pid
  try {
    await Promise.race([
      browser.close(),
      new Promise((resolveTimeout) => setTimeout(resolveTimeout, 3000).unref()),
    ])
  } catch { /* fallback to kill below */ }
  if (pid) {
    try { process.kill(pid, 'SIGKILL') } catch { /* already exited */ }
  }
}

test('feedback-console opens overdue priority system review ticket, shows handling form, resolves it, and keeps user reports working', { timeout: 30000 }, async (t) => {
  const executablePath = findChrome()
  assert.ok(executablePath, 'Chrome/Chromium executable is required to run the feedback-console browser test')

  const { server, resolutionRequests } = createSyntheticConsoleServer()
  server.unref()
  const baseTmp = process.env.AWD_TEST_TMPDIR || tmpdir()
  const userDataDir = mkdtempSync(join(baseTmp, 'awd-fb-console-'))
  let browser = null
  let browserPid = null
  let cleaned = false

  const closeAllNow = async () => {
    if (cleaned) return
    cleaned = true
    process.removeListener('exit', emergencyCleanup)
    const activeBrowser = browser
    const activePid = browserPid || activeBrowser?.process()?.pid || null
    browser = null
    browserPid = null
    if (activeBrowser) {
      await closeBrowserSafely(activeBrowser)
    } else if (activePid) {
      try { process.kill(activePid, 'SIGKILL') } catch { /* already exited */ }
    }
    try { server.closeAllConnections() } catch { /* ignore */ }
    await Promise.race([
      new Promise((resolveClose) => server.close(resolveClose)),
      new Promise((resolveTimeout) => setTimeout(resolveTimeout, 2000).unref()),
    ])
    try { rmSync(userDataDir, { recursive: true, force: true }) } catch { /* ignore */ }
  }

  const emergencyCleanup = () => {
    const activePid = browserPid || browser?.process()?.pid || null
    if (activePid) {
      try { process.kill(activePid, 'SIGKILL') } catch { /* already exited */ }
    }
    try { server.closeAllConnections() } catch { /* ignore */ }
    try { server.close() } catch { /* ignore */ }
    try { rmSync(userDataDir, { recursive: true, force: true }) } catch { /* ignore */ }
  }
  process.once('exit', emergencyCleanup)
  t.signal.addEventListener('abort', () => { emergencyCleanup() }, { once: true })
  t.after(closeAllNow)

  try {
    await new Promise((resolveListen, rejectListen) => {
      server.once('error', rejectListen)
      server.listen(0, '127.0.0.1', resolveListen)
    })
    const origin = `http://127.0.0.1:${server.address().port}`

    browser = await puppeteer.launch({
      executablePath,
      headless: true,
      userDataDir,
      timeout: 15000,
      args: ['--no-sandbox', '--use-mock-keychain', '--password-store=basic'],
      defaultViewport: { width: 1100, height: 900 },
    })
    browserPid = browser.process()?.pid || null
    if (t.signal.aborted) throw new Error('test aborted during browser launch')

    const page = await browser.newPage()
    page.setDefaultTimeout(8000)
    page.setDefaultNavigationTimeout(8000)
    const pageErrors = []
    page.on('pageerror', (err) => pageErrors.push(err.message))
    await page.evaluateOnNewDocument(() => {
      localStorage.setItem('checkba_session_id', 'synthetic-admin-session')
      localStorage.setItem('awd_feedback_console_lang', 'zh')
    })

    // 1. Open list view and verify system review marks render in the table
    await page.goto(`${origin}/feedback-console/`, { waitUntil: 'domcontentloaded' })
    await page.waitForSelector('#view-list:not(.hidden) tr.row')
    const firstRowText = await page.$eval('#list-body tr.row:first-child', (el) => el.textContent)
    assert.match(firstRowText, /需优先复核/)
    assert.match(firstRowText, /已超过 30 天/)

    // 2. Click into the system review ticket (?fb=101)
    await Promise.all([
      page.waitForNavigation({ waitUntil: 'domcontentloaded' }),
      page.click('#list-body tr.row:first-child'),
    ])
    await page.waitForSelector('#view-detail:not(.hidden)')
    await page.waitForFunction(
      () => (document.getElementById('detail-error')?.textContent || '').trim().length > 0
        || (document.getElementById('d-meta')?.textContent || '').trim().length > 0,
      { polling: 100 }
    )

    const detailError = await page.$eval('#detail-error', (el) => el.textContent.trim())
    assert.equal(detailError, '', `detail view should not fail with error: ${detailError}`)
    assert.deepEqual(pageErrors, [])

    const metaBefore = await page.$eval('#d-meta', (el) => el.textContent)
    assert.match(metaBefore, /需优先复核/)
    assert.match(metaBefore, /已超过 30 天/)

    const triageHidden = await page.$eval('#d-triage-wrap', (el) => el.classList.contains('hidden'))
    assert.equal(triageHidden, false, 'triage section should be visible')
    const triageText = await page.$eval('#d-triage', (el) => el.textContent)
    assert.match(triageText, /复述：合成系统复核摘要/)
    assert.match(triageText, /依据：内容安全自动转人工复核/)
    assert.match(triageText, /严重度：HIGH/)

    const formState = await page.evaluate(() => ({
      sectionHidden: document.getElementById('d-ai-handling').classList.contains('hidden'),
      formHidden: document.getElementById('ai-form').classList.contains('hidden'),
      closedHidden: document.getElementById('ai-closed').classList.contains('hidden'),
      resolveDisabled: document.getElementById('btn-ai-resolve').disabled,
    }))
    assert.deepEqual(formState, {
      sectionHidden: false,
      formHidden: false,
      closedHidden: true,
      resolveDisabled: false,
    })

    // 3. Fill and resolve the system review ticket
    await page.type('#ai-conclusion', '人工复核完成：经核查属合成测试样例，确认无真实违规')
    await page.type('#ai-action', '记录核验结论并解除待复核状态')
    await page.type('#ai-evidence', 'SYNTH-REV-101')
    await page.type('#ai-response', '复核已完成，感谢反馈。')
    await page.click('#btn-ai-resolve')
    await page.waitForFunction(
      () => (document.getElementById('ai-handling-status')?.textContent || '').includes('已结案'),
      { polling: 100, timeout: 5000 }
    )

    const resolvedState = await page.evaluate(() => ({
      meta: document.getElementById('d-meta').textContent,
      formHidden: document.getElementById('ai-form').classList.contains('hidden'),
      closedHidden: document.getElementById('ai-closed').classList.contains('hidden'),
      history: document.getElementById('ai-history').textContent,
    }))
    assert.match(resolvedState.meta, /已人工结案/)
    assert.doesNotMatch(resolvedState.meta, /需优先复核/)
    assert.doesNotMatch(resolvedState.meta, /已超过 30 天/)
    assert.equal(resolvedState.formHidden, true)
    assert.equal(resolvedState.closedHidden, false)
    assert.match(resolvedState.history, /人工结案/)
    assert.match(resolvedState.history, /SYNTH-REV-101/)
    assert.equal(resolutionRequests.length, 1)
    assert.equal(resolutionRequests[0].id, 101)
    assert.equal(resolutionRequests[0].body.eventType, 'RESOLVED')
    assert.equal(resolutionRequests[0].body.expectedVersion, 0)

    // Verify switching console language works cleanly
    await page.click('#btn-lang')
    const historyEn = await page.$eval('#ai-history', (el) => el.textContent)
    assert.match(historyEn, /Resolved by reviewer/)
    await page.click('#btn-lang')

    // 4. Open normal user-submitted AI content report (?fb=102) and verify progress + resolve
    await page.goto(`${origin}/feedback-console/?fb=102`, { waitUntil: 'domcontentloaded' })
    await page.waitForSelector('#view-detail:not(.hidden)')
    await page.waitForFunction(
      () => (document.getElementById('detail-error')?.textContent || '').trim().length > 0
        || (document.getElementById('d-meta')?.textContent || '').trim().length > 0,
      { polling: 100 }
    )
    assert.equal(await page.$eval('#detail-error', (el) => el.textContent.trim()), '')
    const userMeta = await page.$eval('#d-meta', (el) => el.textContent)
    assert.doesNotMatch(userMeta, /需优先复核/)
    assert.doesNotMatch(userMeta, /已超过 30 天/)
    assert.equal(await page.$eval('#d-ai-handling', (el) => el.classList.contains('hidden')), false)
    assert.equal(await page.$eval('#ai-form', (el) => el.classList.contains('hidden')), false)

    await page.type('#ai-conclusion', '已受理用户举报并核对上下文')
    await page.click('#btn-ai-progress')
    await page.waitForFunction(
      () => (document.getElementById('ai-handling-status')?.textContent || '').includes('核查进展已保存'),
      { polling: 100, timeout: 5000 }
    )
    assert.equal(await page.$eval('#ai-form', (el) => el.classList.contains('hidden')), false)
    assert.match(await page.$eval('#ai-history', (el) => el.textContent), /核查进展/)

    await page.type('#ai-conclusion', '已核实用户举报并完成处理')
    await page.type('#ai-action', '下线异常合成内容并记录复核日志')
    await page.click('#btn-ai-resolve')
    await page.waitForFunction(
      () => (document.getElementById('ai-handling-status')?.textContent || '').includes('已结案'),
      { polling: 100, timeout: 5000 }
    )
    assert.equal(await page.$eval('#ai-form', (el) => el.classList.contains('hidden')), true)
    assert.equal(await page.$eval('#ai-closed', (el) => el.classList.contains('hidden')), false)
    assert.match(await page.$eval('#d-meta', (el) => el.textContent), /已人工结案/)
    const userHistory = await page.$eval('#ai-history', (el) => el.textContent)
    assert.match(userHistory, /核查进展/)
    assert.match(userHistory, /人工结案/)
    assert.deepEqual(pageErrors, [])
  } finally {
    await closeAllNow()
  }
})

test('feedback-console inline script does not shadow outer bindings', () => {
  const html = readFileSync(consoleHtmlPath, 'utf8')
  const openTag = '<script>'
  const closeTag = '</script>'
  const startIdx = html.indexOf(openTag)
  const endIdx = startIdx === -1 ? -1 : html.indexOf(closeTag, startIdx + openTag.length)
  assert.ok(startIdx !== -1 && endIdx !== -1, 'inline script block must exist in feedback-console/index.html')
  const script = html.slice(startIdx + openTag.length, endIdx)
  const scriptStartLine = html.slice(0, startIdx + openTag.length).split('\n').length
  const ast = acorn.parse(script, { ecmaVersion: 2020, locations: true })

  const shadows = []
  function collectDecls(node, fnScope) {
    if (!node || typeof node !== 'object') return
    if (node.type === 'FunctionDeclaration') {
      if (node.id) fnScope.set(node.id.name, node.id.loc.start.line + scriptStartLine - 1)
      return
    }
    if (node.type === 'FunctionExpression' || node.type === 'ArrowFunctionExpression') return
    if (node.type === 'VariableDeclaration') {
      for (const d of node.declarations) {
        if (d.id.type === 'Identifier') {
          fnScope.set(d.id.name, d.id.loc.start.line + scriptStartLine - 1)
        }
      }
    }
    for (const key of Object.keys(node)) {
      if (key === 'loc' || key === 'start' || key === 'end') continue
      const val = node[key]
      if (Array.isArray(val)) val.forEach((child) => collectDecls(child, fnScope))
      else if (val && typeof val.type === 'string') collectDecls(val, fnScope)
    }
  }

  function walk(node, ancestors) {
    if (!node || typeof node !== 'object') return
    if (node.type === 'FunctionDeclaration' || node.type === 'FunctionExpression' || node.type === 'ArrowFunctionExpression') {
      const fnScope = new Map()
      const fnName = node.id ? node.id.name : '(anonymous)'
      for (const p of node.params) {
        if (p.type === 'Identifier') {
          fnScope.set(p.name, p.loc.start.line + scriptStartLine - 1)
        }
      }
      collectDecls(node.body, fnScope)
      for (const [name, line] of fnScope) {
        for (const anc of ancestors) {
          if (anc.decls.has(name)) {
            shadows.push(`${name} at line ${line} in ${fnName} shadows line ${anc.decls.get(name)} in ${anc.name}`)
            break
          }
        }
      }
      walk(node.body, [{ name: fnName, decls: fnScope }, ...ancestors])
      return
    }
    if (node.type === 'CatchClause' && node.param && node.param.type === 'Identifier') {
      const line = node.param.loc.start.line + scriptStartLine - 1
      for (const anc of ancestors) {
        if (anc.decls.has(node.param.name)) {
          shadows.push(`${node.param.name} at line ${line} in catch shadows line ${anc.decls.get(node.param.name)} in ${anc.name}`)
          break
        }
      }
    }
    for (const key of Object.keys(node)) {
      if (key === 'loc' || key === 'start' || key === 'end') continue
      const val = node[key]
      if (Array.isArray(val)) val.forEach((child) => walk(child, ancestors))
      else if (val && typeof val.type === 'string') walk(val, ancestors)
    }
  }

  walk(ast, [])
  assert.deepEqual(shadows, [], `unexpected identifier shadowing:\n${shadows.join('\n')}`)
})
