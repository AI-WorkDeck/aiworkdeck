// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// continue-eval.mjs against a local stub provider (no network, no paid calls): an aborted run keeps its drafts and
// spend, and a finite --max-usd never treats a missing usage.cost as free (#2364 review).
import test from 'node:test'
import assert from 'node:assert/strict'
import http from 'node:http'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawn } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const SCRIPT = fileURLToPath(new URL('./continue-eval.mjs', import.meta.url))
const DRAFT = '本合同各方应按照约定履行合同义务。甲方应当及时提交验收材料，乙方应当如实提供相关记录。合同履行期间应注意保管书面证据，各方争议应依照约定程序解决。'

// reply(call) -> { status } | { cost } (cost undefined = field omitted)
async function run(reply, args) {
  let calls = 0
  const server = http.createServer((req, res) => {
    let body = ''
    req.on('data', (c) => (body += c))
    req.on('end', () => {
      const r = reply(++calls)
      if (r.status) { res.writeHead(r.status); return res.end() }
      const first = JSON.parse(body).messages.length === 1
      const usage = { prompt_tokens: 10, completion_tokens: 10, ...('cost' in r ? { cost: r.cost } : {}) }
      res.writeHead(200, { 'content-type': 'application/json' })
      res.end(JSON.stringify({ choices: [{ message: { content: first ? DRAFT : '后续安排应当由双方另行协商确认并记录。' } }], usage }))
    })
  })
  await new Promise((r) => server.listen(0, '127.0.0.1', r))
  const out = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'continue-eval-')), 'drafts.json')
  const env = { ...process.env, DASHSCOPE_API_KEY: 'stub', BAILIAN_BASE_URL: `http://127.0.0.1:${server.address().port}` }
  const child = spawn(process.execPath, [SCRIPT, '--out', out, ...args], { env, stdio: ['ignore', 'pipe', 'pipe'] })
  let log = ''
  child.stdout.on('data', (d) => (log += d)); child.stderr.on('data', (d) => (log += d))
  const code = await new Promise((r) => child.on('close', r))
  server.close()
  return { code, calls, log, saved: fs.existsSync(out) ? JSON.parse(fs.readFileSync(out, 'utf8')) : null }
}

test('an HTTP error mid-run keeps the completed drafts and spend, verdict ABORTED', async () => {
  const r = await run((n) => (n === 5 ? { status: 503 } : { cost: 0.001 }), ['--n', '12', '--max-usd', '0.10'])
  assert.equal(r.code, 1, r.log)
  assert.equal(r.saved.complete, false)
  assert.match(r.saved.error, /HTTP 503/)
  assert.equal(r.saved.drafts.length, 2)
  assert.equal(r.saved.summary.verdict, 'ABORTED')
  assert.equal(r.saved.spend.calls, 4)
  assert.ok(Math.abs(r.saved.spend.usd - 0.004) < 1e-9)
})

test('reaching --max-usd stops the run with the drafts so far kept; no call after the limit is reached', async () => {
  const r = await run(() => ({ cost: 0.05 }), ['--n', '12', '--max-usd', '0.10'])
  assert.equal(r.code, 1, r.log)
  assert.equal(r.calls, 2, 'the second call reaches 0.10; no third call')
  assert.equal(r.saved.summary.verdict, 'ABORTED')
  assert.match(r.saved.error, /reached --max-usd/)
  assert.equal(r.saved.drafts.length, 1, 'the draft whose continuation reached the limit is kept')
  assert.ok(Math.abs(r.saved.spend.usd - 0.1) < 1e-9)
})

test('with a finite --max-usd, a reply without usage.cost stops the run instead of counting as free', async () => {
  const r = await run(() => ({}), ['--n', '12', '--max-usd', '0.10'])
  assert.equal(r.code, 1, r.log)
  assert.equal(r.calls, 1, 'no further call once spend is unknown')
  assert.equal(r.saved.summary.verdict, 'ABORTED')
  assert.match(r.saved.error, /usage\.cost/)
  assert.equal(r.saved.spend.unknownCostCalls, 1)
})

test('without --max-usd, missing costs are counted as unknown, not hidden, and a complete run is saved', async () => {
  const r = await run(() => ({}), ['--n', '2'])
  assert.equal(r.code, 0, r.log)
  assert.equal(r.saved.complete, true)
  assert.equal(r.saved.summary.verdict, 'PASS')
  assert.equal(r.saved.drafts.length, 2)
  assert.equal(r.saved.spend.unknownCostCalls, 4)
  assert.match(r.log, /4 calls without a reported cost/)
})
