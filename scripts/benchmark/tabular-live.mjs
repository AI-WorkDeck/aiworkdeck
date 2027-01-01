// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Explicitly authorized live benchmark. Credentials are read only from their registered location.
import { fetch, backendEnv, servicesOffEnv } from '../testing/local-backend.mjs'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import { createHash } from 'node:crypto'
import { spawn, execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

assert.equal(process.env.TABULAR_ALLOW_REAL, '1', 'Live AI benchmark requires explicit authorization')
const repo = fileURLToPath(new URL('../../', import.meta.url))
const out = path.resolve(process.env.TABULAR_BENCHMARK_OUT)
const runtime = path.join(out, 'runtime')
assert.ok(!fs.existsSync(runtime), 'Use a fresh isolated runtime; do not overwrite a previous run')
fs.mkdirSync(runtime, { mode: 0o700 })
const credentials = Object.fromEntries(fs.readFileSync(process.env.TABULAR_QA_CREDENTIALS, 'utf8').split(/\r?\n/)
  .filter(line => /^[A-Z_]+=/.test(line)).map(line => { const i = line.indexOf('='); return [line.slice(0, i), line.slice(i + 1).replace(/^(['"])(.*)\1$/, '$2')] }))
assert.equal(credentials.QA_INTL_EMAIL, 'qa-intl-1@qa-in.workdeck.ai')
assert.equal(credentials.QA_INTL_SITE, 'intl')
const accountBaseUrl = 'https://www.workdeck.ai'
const jar = path.resolve(process.env.TABULAR_BENCHMARK_JAR)
const manifest = JSON.parse(fs.readFileSync(path.join(out, 'fixtures-manifest.json')))
assert.equal(manifest.length, 500)
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))
const reservation = http.createServer()
await new Promise(resolve => reservation.listen(0, '127.0.0.1', resolve))
const port = reservation.address().port
await new Promise(resolve => reservation.close(resolve))
const base = `http://127.0.0.1:${port}`
let child, runId, prefix, completed = false
const metrics = { sourceCommit: execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repo, encoding: 'utf8' }).trim(),
  dirtySource: true, jarSha256: createHash('sha256').update(fs.readFileSync(jar)).digest('hex'), account: 'qa-intl-1', realModel: true, startedAt: new Date().toISOString(), pollIntervalMs: 1000, samples: [] }
const write = (name, data) => fs.writeFileSync(path.join(out, name), JSON.stringify(data, null, 2) + '\n', { mode: 0o600 })
async function api(endpoint, body) {
  const response = await fetch(base + endpoint, { method: body === undefined ? 'GET' : 'POST', headers: { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body) })
  assert.ok(response.ok, `${endpoint}: HTTP ${response.status}`)
  const value = await response.json()
  assert.ok(value.code == null || value.code === 0 || value.code === 200, `${endpoint}: business code ${value.code}, reason ${value.reason || 'unspecified'}`)
  return value.data ?? value
}
function flatten(items) { return items.flatMap(item => item.children ? [item, ...flatten(item.children)] : [item]) }
function rss() { try { return Number(execFileSync('ps', ['-p', String(child.pid), '-o', 'rss='], { encoding: 'utf8' }).trim()) * 1024 } catch { return null } }
function usage(data) { const p = data.platform || {}; return Object.fromEntries(['available', 'quotaAvailable', 'balanceCents', 'creditsCents', 'limitUsd', 'usageUsd', 'remainingUsd'].map(k => [k, p[k] ?? null])) }
function wallet(data) { return { balanceCents: data.balanceCents, currency: data.currency || data.walletCurrency || null, connected: data.connected } }
try {
  const log = fs.openSync(path.join(out, 'internal/live-backend.log'), 'w', 0o600)
  child = spawn(path.join(process.env.JAVA_HOME, 'bin/java'), ['-Xmx3g', '-Duser.home=' + runtime, '-jar', jar, '--server.port=' + port], {
    cwd: runtime, env: { ...process.env, ...backendEnv(port, [], servicesOffEnv), SPRING_PROFILES_ACTIVE: 'desktop', AI_ACCOUNT_BASE_URL: accountBaseUrl, AI_ACCOUNT_DEFAULT_SITE: 'intl',
      AI_SKILLS_BUILTIN_DIR: path.join(repo, 'backend/skills'), AI_PLUGINS_BUNDLED_DIR: path.join(repo, 'official-plugins'),
      AWD_APP_VERSION: JSON.parse(fs.readFileSync(path.join(repo, 'desktop/package.json'))).version,
      SPRING_DATASOURCE_URL: `jdbc:h2:file:${runtime}/db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE;OPTIMIZE_REUSE_RESULTS=FALSE;DB_CLOSE_ON_EXIT=FALSE`,
      SPRING_JPA_SHOW_SQL: 'false', AI_AUTO_TAGGING_ENABLED: 'false', MOBILE_RELAY_ENABLED: 'false' }, stdio: ['ignore', log, log] })
  fs.closeSync(log)
  let ready = false
  for (let i = 0; i < 180; i++) { if (child.exitCode != null) throw Error('Backend exited before ready'); try { await api('/api/auth/me'); ready = true; break } catch {} await sleep(1000) }
  assert.ok(ready, 'Backend did not become ready')
  await api('/api/account/login', { account: credentials.QA_INTL_EMAIL, password: credentials.QA_INTL_PASSWORD })
  delete credentials.QA_INTL_PASSWORD
  const ai = await api('/api/ai/config')
  metrics.ai = { activeProvider: ai.activeProvider, platformAiAvailable: ai.platformAiAvailable }
  metrics.walletBefore = wallet(await api('/api/account/balance?fresh=true'))
  metrics.usageBefore = usage(await api('/api/account/usage'))
  assert.ok(Number.isFinite(Number(metrics.walletBefore.balanceCents)), 'Wallet baseline is required')
  write('progress.json', { stage: 'signed_in', walletBefore: metrics.walletBefore })
  await api('/api/plugins/tabular-review/enable', {})
  const project = await api('/api/projects/open-local', { localRoot: path.join(out, 'files'), name: 'Fictional M&A 500-file benchmark' })
  const projectId = project.projectId
  const listed = await api(`/api/projects/${projectId}/files?tree=true`)
  const names = new Set(manifest.map(f => f.name))
  const files = flatten(Array.isArray(listed) ? listed : listed.files).filter(f => names.has(f.name))
  assert.equal(files.length, 500, 'All 500 fixture files must be indexed')
  const columns = [{ id: 'control', title: '控制权变更', prompt: 'Does a change of control require prior written consent? Answer only from this document.', type: 'yesno' },
    { id: 'law', title: '适用法律', prompt: 'Which governing law is expressly stated? Give only the jurisdiction, briefly.', type: 'text' }]
  prefix = `/api/plugins/tabular-review/projects/${projectId}`
  const table = (await api(prefix + '/docs', { name: '500 fictional contracts', kind: 'tabular-review.table' })).doc
  const entries = { meta: { schema: 1 }, view: {} }
  columns.forEach((c, i) => { entries['col:' + c.id] = { ...c, order: i } })
  files.forEach((f, i) => { entries['row:' + f.id] = { fileId: String(f.id), pathAtAdd: f.name, order: i } })
  const keys = Object.keys(entries)
  for (let i = 0; i < keys.length; i += 500) await api(prefix + '/docs/' + table.id + '/patch', { set: Object.fromEntries(keys.slice(i, i + 500).map(k => [k, entries[k]])) })
  metrics.projectId = projectId; metrics.tableId = table.id; metrics.files = files.map(f => ({ id: String(f.id), name: f.name }))
  const start = performance.now()
  const started = await api(prefix + '/extract/runs', { tableId: table.id, files: files.map(f => String(f.id)), columns, language: 'en-US' })
  runId = started.runId
  assert.ok(runId, 'Missing run ID')
  metrics.runId = runId
  const firstRunning = new Map(), done = new Map()
  for (;;) {
    const state = await api(prefix + '/extract/runs/' + runId)
    const elapsed = (performance.now() - start) / 1000
    if (state.run.status === 'awaiting_confirmation') {
      assert.equal(state.run.estimate.currency, 'USD')
      assert.ok(Number(state.run.estimate.cents) <= Number(process.env.TABULAR_MAX_CENTS || 80), 'Estimate exceeds authorized benchmark budget')
      metrics.estimate = state.run.estimate
      await api(prefix + '/extract/runs/' + runId + '/confirm', {})
    }
    for (const file of state.files || []) {
      if (file.status === 'running' && !firstRunning.has(file.fileId)) firstRunning.set(file.fileId, elapsed)
      if (['done', 'failed'].includes(file.status) && !done.has(file.fileId)) done.set(file.fileId, { elapsed, serviceSeconds: firstRunning.has(file.fileId) ? elapsed - firstRunning.get(file.fileId) : null, ...file })
    }
    if (metrics.firstCellSeconds == null && state.run.counts.cellsDone > 0) metrics.firstCellSeconds = elapsed
    metrics.samples.push({ seconds: elapsed, counts: state.run.counts, status: state.run.status, rssBytes: rss() })
    metrics.latest = state
    write('progress.json', { elapsed, run: state.run, completedFiles: done.size })
    if (['done', 'partial', 'failed', 'cancelled'].includes(state.run.status)) {
      metrics.totalWallSeconds = elapsed; metrics.fileCompletions = [...done.entries()].map(([id, value]) => ({ id, ...value })); completed = true; break
    }
    assert.ok(elapsed < 7200, 'Benchmark exceeded two hours')
    await sleep(1000)
  }
  // Settlement is asynchronous. Capture a delayed snapshot without issuing more AI calls.
  await sleep(15000)
  metrics.walletAfter = wallet(await api('/api/account/balance?fresh=true'))
  metrics.usageAfter = usage(await api('/api/account/usage'))
  metrics.walletDeltaCents = Number(metrics.walletBefore.balanceCents) - Number(metrics.walletAfter.balanceCents)
  metrics.latest = await api(prefix + '/extract/runs/' + runId)
  const results = []; let seq
  do {
    const page = await api(prefix + '/extract/tables/' + metrics.tableId + '/cells?limit=1000' + (seq == null ? '' : '&sinceSeq=' + seq))
    results.push(...page.cells); seq = page.next
  } while (seq != null)
  metrics.notifications = await api(prefix + '/tabular/notifications')
  metrics.resultCells = results.length
  metrics.answerCells = results.filter(c => c.basis === 'clause' || c.basis === 'silent').length
  write('results.json', results)
  write('metrics.json', metrics)
  console.log(JSON.stringify({ completed: true, status: metrics.latest.run.status, cells: metrics.resultCells, counts: metrics.latest.run.counts, seconds: metrics.totalWallSeconds, walletDeltaCents: metrics.walletDeltaCents }))
} catch (error) {
  metrics.error = error.message
  write('metrics.json', metrics)
  console.error(error.message)
  process.exitCode = 1
} finally {
  if (child && child.exitCode == null) {
    if (runId && !completed) { try { await api(prefix + '/extract/runs/' + runId + '/cancel', {}) } catch {} }
    try { await api('/api/account/disconnect', {}) } catch {}
    child.kill('SIGTERM')
    await Promise.race([new Promise(resolve => child.once('exit', resolve)), sleep(15000)])
    if (child.exitCode == null) child.kill('SIGKILL')
  }
}
