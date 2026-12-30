// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
const source = readFileSync(new URL('../../src/components/PluginPane.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>')).replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export\s+default/, 'return')
function harness() {
  const events = new Map(), posted = []
  const uni = { $on(name, callback) { events.set(name, callback) }, $off(name) { events.delete(name) } }
  const window = { addEventListener() {}, removeEventListener() {} }
  const options = new Function('uni', 'window', 'host', 'APP_THEME_EVENT', 'APP_LANGUAGE_EVENT', 'getAppLanguage', 'getResolvedTheme', 'collectThemeTokens', 'ACCOUNT_CHANGED_EVENT', 'subscribeTaskChanges', 'endPluginImDrag', body)(uni, window, {}, 'theme', 'language', () => 'ar-SA', () => 'dark', () => ({}), 'account', () => () => {}, () => {})
  const instance = { ...options.data(), projectId: 7, pluginId: 'litigation-visual', permissions: ['file_read'], isWebPlugin: true, $refs: { pluginFrame: { contentWindow: { postMessage: value => posted.push(value) } } } }
  for (const [key, fn] of Object.entries(options.methods)) instance[key] = fn.bind(instance)
  instance.initializeAuthorization = () => {}
  instance.verifyAuthorization = async () => true
  options.created.call(instance); options.mounted.call(instance)
  return { uni, instance, events, posted, destroy: () => options.beforeUnmount.call(instance) }
}
const flush = () => new Promise(resolve => setTimeout(resolve, 550))
test('drawio saves refresh the subscribed gallery only for this project; unmount removes listener', async t => {
  const h = harness(); t.after(h.destroy)
  await h.instance.handleCall('events.subscribe', { events: ['files.changed'] })
  h.events.get('awd:litviz-restyled')?.({ projectId: 7, folderId: 12, kind: 'save' })
  await flush()
  assert.deepEqual(h.posted, [{ awd: 1, type: 'event', event: 'files.changed', data: {} }])
  h.posted.length = 0
  h.events.get('awd:litviz-restyled')?.({ projectId: 8, kind: 'save' })
  h.events.get('awd:litviz-restyled')?.({ projectId: 7, failed: true })
  await flush(); assert.equal(h.posted.length, 0)
  h.destroy(); assert.equal(h.events.has('awd:litviz-restyled'), false)
})
test('first sidebar command waits for iframe subscription and is delivered once', async t => {
  const h = harness(); t.after(h.destroy)
  const command = { pluginId: 'litigation-visual', command: 'focus', id: 12 }
  h.events.get('awd:plugin-sidebar-command')(command)
  assert.equal(h.posted.length, 0)
  await h.instance.handleCall('events.subscribe', { events: ['sidebar.command'] })
  await new Promise(resolve => setTimeout(resolve, 10))
  assert.deepEqual(h.posted.map(message => message.data), [command])
  await h.instance.handleCall('events.subscribe', { events: ['sidebar.command'] })
  await new Promise(resolve => setTimeout(resolve, 10)); assert.equal(h.posted.length, 1)
})
test('queued file events do not escape revoked or replaced frames', async t => {
  const h = harness(); t.after(h.destroy)
  await h.instance.handleCall('events.subscribe', { events: ['files.changed'] })
  h.events.get('awd:litviz-restyled')?.({ projectId: 7, kind: 'save' })
  h.instance.verifyAuthorization = async () => false
  await flush(); assert.equal(h.posted.length, 0)
})
test('host recording stop reaches speech subscribers without meeting data and is removed on unmount', async t => {
  const h = harness(); t.after(h.destroy)
  const source = h.events.get('awd:meeting-recording-stopped')
  await h.instance.handleCall('events.subscribe', { events: ['speech.stopped'] })
  source?.({ id: 9, title: 'private meeting' })
  await new Promise(resolve => setImmediate(resolve)); assert.equal(h.posted.length, 0)
  h.instance.permissions.push('speech')
  await h.instance.handleCall('events.subscribe', { events: ['speech.stopped'] })
  source?.({ id: 9, title: 'private meeting' })
  await new Promise(resolve => setImmediate(resolve))
  assert.deepEqual(h.posted, [{ awd: 1, type: 'event', event: 'speech.stopped', data: {} }])
  h.destroy(); assert.equal(h.events.has('awd:meeting-recording-stopped'), false)
})

test('open plugin language changes use the theme channel and release the listener on unmount', () => {
  const h = harness()
  h.events.get('language')()
  assert.deepEqual(h.posted, [{ awd: 1, type: 'theme', theme: 'dark', tokens: {}, language: 'ar-SA' }])
  h.destroy()
  assert.equal(h.events.has('language'), false)
  assert.equal(h.events.has('theme'), false)
})

// dev-board#2863: the host's own cost question. On an own AI account it names who charges, never an amount.
test('extraction cost question: own account names who charges; own key and official keep their wording', async t => {
  const h = harness(); t.after(h.destroy)
  let asked
  h.uni.showModal = options => { asked = options; options.success({ confirm: true }) }
  h.instance.$t = (key, vars) => key + JSON.stringify(vars || {})
  const ask = async (channel, estimateCents) => {
    assert.equal(await h.instance.confirmPluginSpend({ cost: { channel, estimateCents, currency: 'CNY' }, estimate: { calls: 40, cents: estimateCents, currency: 'CNY' } }), true)
    return asked.content
  }
  assert.equal(await ask('own', null), 'pluginPlatform.extractSpendBodyOwn{"plugin":"litigation-visual","calls":40}')
  assert.match(await ask('byok', null), /^pluginPlatform\.extractSpendBodyNoAmount\{/)
  assert.match(await ask('platform', 120), /^pluginPlatform\.extractSpendBody\{.*"amount":"[^"]+"/)
})
