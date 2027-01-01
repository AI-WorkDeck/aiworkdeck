// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = path => readFileSync(new URL(path, import.meta.url), 'utf8')
const body = read('../../src/services/pluginDocsApi.js')
  .replace(/^import .*$/gm, '').replace(/^export /gm, '') + '\nreturn createTabularShare'

async function share({ base, page, reply = { sharePath: '/share/tabular/tok' } }) {
  const before = Object.getOwnPropertyDescriptor(globalThis, 'location')
  Object.defineProperty(globalThis, 'location', { value: page && { origin: page }, configurable: true })
  try {
    return await new Function('api', 'getApiBaseUrl', body)({ request: async () => ({ code: 0, data: reply }) }, () => base)('tabular-review', 5, 't1', {})
  } finally {
    if (before) Object.defineProperty(globalThis, 'location', before)
    else delete globalThis.location
  }
}

test('a shared table gets a full link when the page and its API share an origin', async () => {
  assert.equal((await share({ base: '', page: 'https://office.example' })).shareUrl, 'https://office.example/share/tabular/tok')
  assert.equal((await share({ base: 'https://api.example/', page: 'https://office.example' })).shareUrl, 'https://api.example/share/tabular/tok')
  assert.equal((await share({ base: '', page: 'https://office.example', reply: { sharePath: '/share/tabular/tok', shareUrl: 'https://public.example/share/tabular/tok' } })).shareUrl, 'https://public.example/share/tabular/tok')
})

test('an address only this computer can open is not offered as a link', async () => {
  for (const at of [{ base: '', page: 'http://localhost:5173' }, { base: 'http://127.0.0.1:5269', page: 'https://office.example' }, { base: '', page: undefined }, { base: '', page: 'null' }]) {
    assert.equal((await share(at)).shareUrl, undefined)
  }
})

test('both nginx templates hand the shared page and its files to the backend', () => {
  for (const path of ['../../../deploy/web/nginx.conf.example', '../../../deploy/self-host/nginx-app.conf.tmpl']) {
    const api = read(path).match(/location \/api\/ \{\s*proxy_pass ([^;]+);/)[1]
    const [, pattern, target] = read(path).match(/location ~ (\S*tabular\S*) \{\s*proxy_pass ([^;]+);/)
    assert.equal(target, api)
    for (const url of ['/share/tabular/tok', '/tabular-share/share.js']) assert.match(url, new RegExp(pattern))
    assert.doesNotMatch('/share/other', new RegExp(pattern))
  }
})
