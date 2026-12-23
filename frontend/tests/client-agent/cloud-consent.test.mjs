// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2650: cloud functions ask once, at first use; a "no" stops them and offers the consent again.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync } from 'node:fs'
import { source, options, instance } from './harness.mjs'

const code = source('services/cloudAiConsent.js').replace(/^import .*$/gm, '').replace(/^export /gm, '')
const { requireCloudConsent } = new Function('t', 'uni', code + '\nreturn { requireCloudConsent }')(k => k, { $emit() {} })
const run = (state, reply, opening) => {
  let asked = 0
  return requireCloudConsent({ opening, read: async () => ({ state }), ask: async () => { asked++; return reply } })
    .then(() => ({ ok: true, asked }), e => ({ ok: false, asked, message: e.message }))
}

test('no question when the model stays in the mainland or the person agreed', async () => {
  assert.deepEqual(await run('ok'), { ok: true, asked: 0 })
})

test('first use asks; only a clear yes lets it go on', async () => {
  assert.deepEqual(await run('ask', true), { ok: true, asked: 1 })
  for (const reply of [false, undefined]) assert.deepEqual(await run('ask', reply), { ok: false, asked: 1, message: 'cloudConsent.needed' })
})

test('after a no: using it offers the consent again, only opening it does not pop up', async () => {
  assert.deepEqual(await run('blocked', true), { ok: true, asked: 1 })
  assert.equal((await run('blocked', true, true)).asked, 0)
  assert.equal((await run('blocked', true, true)).ok, false)
})

test('an unknown state does not stop the function; the server still decides', async () => {
  await requireCloudConsent({ read: async () => { throw new Error('offline') }, ask: () => assert.fail('asked') })
})

test('the assistant in a conversation asks from the plugin and from the message centre', () => {
  assert.match(source('services/api.js'), /if \(action === 'agentReply'\) \{[\s\S]{0,80}await requireCloudConsent\(\)\s+if \(account !== getCloudAccountGeneration\(\)\) throw/)
  assert.match(source('services/messageCenter.js'), /if \(action === 'im' && params\.action === 'agentReply'\) await requireCloudConsent\(\)/)
})

test('the card stores the answer, and a failed save is not an answer', async () => {
  const calls = [], answered = []
  let fail = true
  const vm = instance(options('components/account/CloudAiConsentCard.vue', { cloudConsent: async m => { calls.push(m); if (fail) throw new Error('x') } }),
    { $emit: (name, value) => answered.push(value) })
  await vm.save(true)
  assert.equal(vm.failed, true); assert.deepEqual(answered, [])
  fail = false
  await vm.save(true); await vm.save(false)
  assert.deepEqual(calls, ['POST', 'POST', 'DELETE']); assert.deepEqual(answered, [true, false]); assert.equal(vm.failed, false)
})

test('both answers look the same', () => {
  const card = source('components/account/CloudAiConsentCard.vue')
  assert.equal(card.match(/type="button" class="cloud-consent-btn"/g).length, 2)
  assert.doesNotMatch(card, /primary/)
})

test('the place named in the text is the name of the settings page, in every language', async () => {
  const root = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(root, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(locales.length, 20)
  for (const l of locales) {
    const page = (await import(new URL(`${l}/admin.js`, root))).default.navTelemetry
    assert.ok((await import(new URL(`${l}/cloudConsent.js`, root))).default.once.includes(page), l)
  }
})

test('a question that waits for the consent is not sent for the next account', async () => {
  let who = 'a', sent = 0, release
  const code = source('services/messageCenter.js').replace(/^import .*$/gm, '').replace(/^export /gm, '')
  const { messageCenterRequest } = new Function('api', 'getApiBaseUrl', 'getCloudAccountGeneration', 'getSessionId', 'requireCloudConsent',
    code + '\nreturn { messageCenterRequest }')({ request: async () => { sent++; return { code: 0, data: 'ok' } } }, () => '', () => who, () => '', () => new Promise(r => { release = r }))
  const waiting = messageCenterRequest('im', { action: 'agentReply', params: {} })
  who = 'b'; release()
  await assert.rejects(waiting, e => e.stale === true)
  assert.equal(sent, 0)
  assert.equal(await messageCenterRequest('im', { action: 'list' }), 'ok')
})
