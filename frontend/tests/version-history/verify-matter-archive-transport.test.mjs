// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../../src/services/api.js', import.meta.url), 'utf8')
const start = source.indexOf('export async function verifyMatterArchive(')
assert.ok(start >= 0, 'Missing API function: verifyMatterArchive')
const code = source.slice(start, source.indexOf('\n}\n', start) + 2).replace('export ', '')

test('verify archive sends multipart with session and language but no JSON Content-Type', async () => {
  const calls = []
  const fetch = async (url, options) => {
    calls.push({ url, ...options })
    return { ok: true, json: async () => ({ code: 0, data: { valid: true } }) }
  }
  const getAuthHeaders = () => ({ 'Content-Type': 'application/json', 'X-App-Language': 'en-US', 'X-Session-Id': 'test-session' })
  const verify = new Function('fetch', 'getApiBaseUrl', 'getAuthHeaders', 't', 'noteResponse', `${code}; return verifyMatterArchive`)(
    fetch, () => 'http://localhost:9696', getAuthHeaders, (k) => k, async () => null)

  assert.deepEqual(await verify(new Blob(['PK']), { projectId: 7 }), { valid: true })
  assert.equal(calls[0].url, 'http://localhost:9696/api/projects/7/archive/verify')
  const headers = new Headers(calls[0].headers)
  assert.equal(headers.get('content-type'), null)
  assert.equal(headers.get('x-session-id'), 'test-session')
  assert.equal(headers.get('x-app-language'), 'en-US')
  assert.ok(calls[0].body instanceof FormData)
  assert.equal(await calls[0].body.get('file').text(), 'PK')
})
