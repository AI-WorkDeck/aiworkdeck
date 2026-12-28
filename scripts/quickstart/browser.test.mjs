// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'

const source = fs.readFileSync(new URL('./browser.mjs', import.meta.url), 'utf8')
const implementation = source.slice(source.indexOf('export async function openDemo'), source.indexOf('\nif (process.argv[1]'))
  .replace('export ', '').replace("createRequire(new URL('../../frontend/package.json', import.meta.url))", 'createRequire()')

function fixture(failure = '') {
  let options, closed = false, authenticated = false, navigated = false
  const document = { body: { get innerText() {
    // The workbench file list collapses at the headless browser's default narrow width.
    return options.defaultViewport?.width >= 1200 ? '01-购销合同 02-补充协议 03-签收单 04-沟通记录' : ''
  } } }
  const fail = stage => { if (failure === stage) throw Error('synthetic-secret-must-not-escape') }
  const page = {
    evaluateOnNewDocument: async (fn, origin, session) => { fail('session-setup'); authenticated = origin === 'http://localhost:5173' && session.sessionId === 'synthetic-session' },
    goto: async () => { fail('navigation'); navigated = true },
    waitForFunction: async (fn, config) => {
      fail('rendered-demo'); assert.equal(config.timeout, 120000)
      assert.equal(fn(), true, 'all four seeded documents must actually render')
    }
  }
  const browser = { pages: async () => [page], close: async () => { closed = true } }
  const open = new Function('browserPath', 'createRequire', 'path', 'stateDir', 'protectDirectory', 'readSession', 'document',
    implementation + '; return openDemo')(() => '/synthetic/browser', () => () => ({ launch: async value => { options = value; fail('browser-launch'); return browser } }), path, '/owned/state', async () => {}, async () => ({ sessionId: 'synthetic-session', user: {} }), document)
  return { open, result: () => ({ options, closed, authenticated, navigated }) }
}

test('automatic entry uses a desktop viewport, private pipe, sandbox defaults and rendered seeded documents', async () => {
  const f = fixture()
  await f.open('http://localhost:5173/#/pages/project-overview/project-overview?id=1', { headless: true })
  const { options, closed, authenticated, navigated } = f.result()
  assert.equal(options.pipe, true); assert.equal(options.headless, true)
  assert.deepEqual(options.args, ['--window-size=1440,1000', '--use-mock-keychain', '--password-store=basic'])
  assert.equal(options.userDataDir, '/owned/state/browser')
  assert.equal(authenticated && navigated, true); assert.equal(closed, false)
})

test('failure reports only a fixed stage and closes only the owned browser', async () => {
  for (const stage of ['browser-launch', 'session-setup', 'navigation', 'rendered-demo']) {
    const f = fixture(stage)
    await assert.rejects(f.open('http://localhost:5173/'), error => error.message === stage)
    assert.equal(f.result().closed, stage !== 'browser-launch')
  }
})
