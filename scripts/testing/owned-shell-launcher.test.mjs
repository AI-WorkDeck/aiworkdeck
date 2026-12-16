// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import vm from 'node:vm'
import { tokenPublication } from '../../frontend/tests/_lib/owned-shell.mjs'

test('external-link wrapper publishes the private driver credential and selects its snapshot before main loads', () => {
  const source = fs.readFileSync(new URL('../../frontend/tests/desktop-e2e/external-link-navigation.mjs', import.meta.url), 'utf8')
  const template = source.slice(source.indexOf('fs.writeFileSync(wrapper, `') + 'fs.writeFileSync(wrapper, '.length, source.indexOf('\nconst log ='))
  const wrapper = new Function('root', 'run', 'opened', 'prefsFile', 'path', 'tokenPublication', 'return ' + template.slice(0, template.lastIndexOf(')')))(
    '/synthetic/repo', '/synthetic/run', '/synthetic/opened', '/synthetic/prefs', path, tokenPublication)
  const backend = { createBackendDescriptor: () => ({ commands: () => [{ args: ['/synthetic/repo/backend/target/backend-0.0.1-SNAPSHOT.jar'] }] }) }
  let published = false, mainLoaded = false
  const fakeFs = { writeFileSync(file, value, options) { assert.equal(options.mode, 0o600); assert.equal(value === 'synthetic-secret', true); published = true } }
  function BrowserWindow() {}
  const app = { on() {} }
  vm.runInNewContext(wrapper, { process: { platform: 'linux' }, require(name) {
    if (name === 'electron') return { app, shell: {}, BrowserWindow }
    if (name === 'fs') return fakeFs
    if (name === 'path') return path
    if (name.endsWith('/backend-service.js')) return backend
    if (name.endsWith('/backend-access-token.js')) return { LAUNCH_TOKEN: 'synthetic-secret' }
    if (name.endsWith('/main/main.js')) {
      assert.equal(published, true)
      assert.equal(backend.createBackendDescriptor().commands({ projectRoot: '/synthetic/repo' })[0].args[0], '/synthetic/run/backend.jar')
      mainLoaded = true; return {}
    }
    throw Error('Unexpected fixture import')
  } })
  assert.equal(mainLoaded, true)
})
