#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real saved-version journey. Requires an isolated local backend; no AI or cloud account.
// COMPARISON_BASE/BACKEND/OUT, PUPPETEER_EXECUTABLE_PATH; COMPARISON_FIXTURE=ordinary|pbm-prefix.
// Optional COMPARISON_CANVAS uses the real desktop canvas server, not a mocked iframe.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import puppeteer from 'puppeteer-core'
import { fetch, authenticatePage } from '../../../scripts/testing/local-backend.mjs'

const base = process.env.COMPARISON_BASE
const backend = process.env.COMPARISON_BACKEND
const out = process.env.COMPARISON_OUT
if (!base || !backend || !out) throw new Error('COMPARISON_BASE, COMPARISON_BACKEND and COMPARISON_OUT are required')
const fixture = process.env.COMPARISON_FIXTURE || 'pbm-prefix'
assert.ok(['ordinary', 'pbm-prefix'].includes(fixture))
const prefix = fixture === 'ordinary' ? 'Ordinary synthetic baseline' : 'P1 synthetic baseline'
const texts = [`${prefix}\nalpha original\nend\n`, `${prefix}\nalpha changed\nnew synthetic line\nend\n`]
fs.mkdirSync(out, { recursive: true })
const report = { passed: false, fixture, responses: [] }
const browser = await puppeteer.launch({ executablePath: process.env.PUPPETEER_EXECUTABLE_PATH, headless: true, defaultViewport: { width: 1440, height: 1000 } })
const page = await browser.newPage()
const api = async (route, body) => {
  const response = await fetch(backend + route, { method: body ? 'POST' : 'GET', headers: { 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined })
  assert.equal(response.status, 200, route)
  const result = await response.json()
  if (result.code !== undefined) assert.equal(result.code, 0, route)
  return result
}
async function click(selector) {
  report.step = selector
  const element = await page.waitForSelector(selector, { visible: true, timeout: 30000 })
  await element.click()
}
async function clickText(text) {
  report.step = text
  const handle = await page.waitForFunction(expected => [...document.querySelectorAll('button,uni-view,uni-text,div')].find(el => el.textContent.trim() === expected && el.getClientRects().length && ![...el.children].some(child => child.textContent.trim() === expected)), { timeout: 30000 }, text)
  await handle.asElement().click()
}
async function saveVersion(title) {
  await clickText('保存版本…')
  const input = await page.waitForSelector('.session-bar .awd-dialog .uni-input-input', { visible: true })
  await input.type(title)
  await input.press('Tab')
  await click('.session-bar .awd-dialog .awd-btn-primary')
  await page.waitForFunction(expected => [...document.querySelectorAll('.timeline-node .node-title')].some(el => el.innerText.trim() === expected), { timeout: 30000 }, title)
}
try {
  await authenticatePage(page, base, url => ['127.0.0.1', 'localhost'].includes(new URL(url).hostname) || url.startsWith('data:') || url.startsWith('blob:'))
  await page.evaluateOnNewDocument((apiBaseUrl, canvasUrl) => {
    window.checkbaDesktop = { apiBaseUrl, shell: { openExternal: async () => {} }, menu: { onAction: () => {} } }
    if (canvasUrl) window.checkbaDesktop.zetaoffice = { getEditor: async () => ({ monacoUrl: canvasUrl }) }
    localStorage.setItem('app_language', 'zh-CN')
    localStorage.setItem('awd_layout_default', 'ide'); localStorage.setItem('awd_firm_nudged', '1') // 全新存储会默认进「事务所」布局；这套走的是工作台，按用过的人起步
  }, backend, process.env.COMPARISON_CANVAS)
  page.on('response', async response => {
    if (!response.url().includes('/file-text?') || response.request().method() !== 'GET') return
    const body = await response.json().catch(() => null)
    report.responses.push({ status: response.status(), body })
  })
  const project = await api('/api/projects', { name: 'Comparison synthetic journey ' + Date.now(), projectType: 'BLANK' })
  const projectId = project.id || project.data?.id
  assert.ok(projectId)
  report.projectId = projectId
  await api(`/api/projects/${projectId}/version/enable`, {})
  const file = await api(`/api/projects/${projectId}/files/file`, { parentId: null, name: 'comparison.txt', fileType: 'txt', fileSize: texts[0].length })
  const fileId = file.id || file.data?.id
  assert.ok(fileId)
  const upload = async text => {
    const body = new FormData()
    body.append('file', new Blob([text]), 'comparison.txt')
    const response = await fetch(`${backend}/api/files/${fileId}/upload`, { method: 'POST', body })
    assert.equal(response.status, 200)
    assert.equal((await response.json()).code, 0)
  }
  await upload(texts[0])
  await page.goto(base + '/#/pages/project-overview/project-overview?id=' + projectId, { waitUntil: 'networkidle2', timeout: 60000 })
  await clickText('确定') // First-run work-recording notice, through its normal UI.
  await click('.version-entry')
  await saveVersion('Comparison baseline saved')
  await upload(texts[1])
  // Refresh the workbench panel after uploading the second file content.
  await page.reload({ waitUntil: 'networkidle2' })
  await click('.version-entry')
  await saveVersion('Comparison changed saved')
  await clickText('Comparison changed saved')
  await clickText('和上一版对比')
  await page.waitForSelector('.doc-diff-viewer', { visible: true })
  await page.waitForFunction(() => {
    const viewer = document.querySelector('.doc-diff-viewer')
    return !viewer.querySelector('.loading-overlay')
  }, { timeout: 30000 })
  report.error = await page.$eval('.doc-diff-viewer', el => el.querySelector('.error-text')?.textContent || null)
  const canvas = process.env.COMPARISON_CANVAS ? page.frames().find(frame => frame.url() === process.env.COMPARISON_CANVAS) : page.mainFrame()
  assert.ok(canvas, 'Comparison canvas exists')
  report.models = await canvas.evaluate(() => window.monaco?.editor.getModels().map(model => model.getValue()) || [])
  assert.equal(report.error, null)
  await canvas.waitForFunction(expected => {
    const rendered = (document.querySelector('.monaco-diff-editor')?.innerText || '').replaceAll('\u00a0', ' ')
    return rendered.includes(expected[0].split('\n')[1]) && rendered.includes(expected[1].split('\n')[1])
  }, { timeout: 15000 }, texts)
  await page.waitForFunction(() => /^1\s*\/\s*[1-9]\d*$/.test(document.querySelector('.doc-diff-viewer .diff-count')?.textContent.trim()), { timeout: 15000 })
  const count = await page.$eval('.doc-diff-viewer .diff-count', el => el.textContent.trim())
  assert.match(count, /^1\s*\/\s*[1-9]\d*$/)
  report.count = count
  for (const text of texts) assert.ok(report.models.some(value => value.trim() === text.trim()), 'Both full saved contents must reach Monaco')
  assert.equal(report.responses.length, 2, 'Both version-content requests completed')
  for (const response of report.responses) {
    assert.equal(response.status, 200)
    assert.equal(response.body.code, 0)
    assert.ok(response.body.data.text.trim())
  }
  report.passed = true
} catch (error) {
  report.failure = error.message
  process.exitCode = 1
} finally {
  await page.screenshot({ path: path.join(out, 'comparison.png') }).catch(() => {})
  fs.writeFileSync(path.join(out, 'report.json'), JSON.stringify(report, null, 2) + '\n')
  await browser.close()
}
console.log(JSON.stringify(report))
