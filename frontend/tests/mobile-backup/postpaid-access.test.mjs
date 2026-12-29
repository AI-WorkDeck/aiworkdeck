// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compile } from '@vue/compiler-ssr'
import * as Vue from 'vue'
import * as SSR from 'vue/server-renderer'
const source = readFileSync(new URL('../../src/components/MobileBackupConsent.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>')).replace(/^import .*$/gm, '').replace('export default', 'return')
const component = new Function(script)()
const template = source.slice(source.indexOf('<template>') + 10, source.indexOf('\n</template>'))
const compiled = compile(template, { mode: 'function' }).code
// v-awd-modal (utils/modalEscape.js) is registered by the app; this bare SSR render has none.
const VueNoDirective = { ...Vue, resolveDirective: (name) => (name === 'awd-modal' ? {} : Vue.resolveDirective(name)) }
const ssrRender = new Function('require', compiled)(id => id === 'vue' ? VueNoDirective : SSR)
async function render(state) {
  const app = Vue.createSSRApp({ ...component, ssrRender, data: () => ({ ...component.data(), open: true, state: { available: true, decided: true, enabled: false, ...state } }) })
  app.config.globalProperties.$t = (key, params) => key + (params ? JSON.stringify(params) : '')
  app.config.globalProperties.$i18n = { locale: 'en-US' }
  app.config.warnHandler = () => {}
  const context = {}
  const html = await SSR.renderToString(app, context)
  return html + (context.teleports?.body || '')
}
test('non-subscriber with write capability sees enable action', async () => {
  const html = await render({ subscriptionActive: false, cloudAccess: { canWrite: true } })
  assert.match(html, /mobileBackup\.enable</)
  assert.doesNotMatch(html, /mobileBackup\.accessRequired/)
})
test('subscriber blocked by billing cannot bypass authoritative capability', async () => {
  const html = await render({ subscriptionActive: true, cloudAccess: { canWrite: false } })
  assert.doesNotMatch(html, /mobileBackup\.enable</)
  assert.match(html, /mobileBackup\.manageBilling/)
})
test('legacy fallback preserves access; malformed new state never grants it', async () => {
  assert.match(await render({ subscriptionActive: true }), /mobileBackup\.enable</)
  assert.doesNotMatch(await render({ subscriptionActive: true, cloudAccess: {} }), /mobileBackup\.enable</)
})
test('overdue status displays money and deletion deadline', async () => {
  const html = await render({ enabled: true, cloudAccess: { canWrite: false }, billing: { accepted: true, cashCurrency: 'CNY', debtCents: 123, availableCreditCents: 0, cleanupAt: '2026-11-09T08:00:00Z' } })
  assert.match(html, /mobileBackup\.billingSummary/)
  assert.match(html, /1\.23/)
  assert.match(html, /mobileBackup\.cleanupDeadline/)
  assert.match(html, /mobileBackup\.disable</)
})
test('missing monetary values are not rendered as zero', () => {
  const vm = { state: { billing: { cashCurrency: 'USD' } } }
  assert.equal(component.methods.money.call(vm, undefined), '—')
  assert.equal(component.methods.money.call(vm, 100), '$1.00')
})
// dev-board#2240
test('full cloud space shows its own reason, not the generic pending text', async () => {
  const html = await render({ enabled: true, subscriptionActive: true, objectBackup: { state: 'quota_full', lastError: 'Your 3 GB cloud backup space is full.' } })
  assert.match(html, /mobileBackup\.storageFull/)
  assert.match(html, /Your 3 GB cloud backup space is full\./)
  assert.doesNotMatch(html, /mobileBackup\.objectPending/)
})
test('an ended plan, paused writes and unaccepted terms each get their own text', async () => {
  const on = { enabled: true }
  assert.match(await render({ ...on, subscriptionActive: false }), /mobileBackup\.planEnded/)
  assert.match(await render({ ...on, cloudAccess: { canWrite: false }, billing: { accepted: true } }), /mobileBackup\.writesPaused/)
  assert.match(await render({ ...on, cloudAccess: { canWrite: false } }), /mobileBackup\.accessRequired/)
  assert.match(await render({ ...on, subscriptionActive: false }), /mobileBackup\.paused/)
})
// dev-board#2265
test('after the plan ends the dialog says new backups stop and existing ones still open', async () => {
  const html = await render({ enabled: true, subscriptionActive: false, cloudAccess: { canUse: false, canWrite: false, canRead: true, reason: 'subscription' } })
  assert.match(html, /mobileBackup\.planEnded/)
  assert.match(html, /mobileBackup\.existingReadable/)
  assert.match(html, /mobileBackup\.disable</)
  const promise = /mobileBackup\.existingReadable/
  assert.doesNotMatch(await render({ enabled: true, cloudAccess: { canWrite: false, canRead: false }, billing: { accepted: true } }), promise)
  assert.doesNotMatch(await render({ enabled: true, cloudAccess: { canWrite: true, canRead: true } }), promise)
  assert.doesNotMatch(await render({ enabled: false, cloudAccess: { canWrite: false, canRead: true } }), promise)
})
test('only opening the dialog asks for an immediate retry; background checks do not', async () => {
  const asked = []
  const methods = new Function('getMobileBackupConsent', script)(async (o) => { asked.push(o); return { available: true, decided: true } }).methods
  const vm = { ...component.data(), ...methods, stopped: false }
  await methods.refresh.call(vm, { prompt: true }); clearTimeout(vm.timer)
  await methods.openDialog.call(vm); clearTimeout(vm.timer)
  assert.deepEqual(asked.map(o => !!o?.retry), [false, true])
  assert.equal(vm.open, true)
})
