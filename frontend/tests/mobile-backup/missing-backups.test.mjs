// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * dev-board#3025: backups whose file is no longer on this computer are kept. The user is told how many there are,
 * sees which ones, and alone decides whether they leave the cloud.
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { errorText } from '../_lib/error-text.mjs'
const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom'), { parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement', 'localStorage']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')
const sfc = parse(readFileSync(new URL('../../src/components/MobileBackupConsent.vue', import.meta.url), 'utf8')).descriptor
const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
const tick = async () => { for (let i = 0; i < 3; i++) await new Promise((resolve) => setImmediate(resolve)); await Vue.nextTick() }
const files = [
  { projectKey: '42', id: '1', sha256: 'a', path: 'evidence/contract.pdf', projectName: 'Lease', size: 10 },
  { projectKey: '42', id: '2', sha256: 'b', path: 'notes.docx', projectName: 'Lease', size: 20 },
]
const on = { available: true, decided: true, enabled: true, subscriptionActive: true, accountScope: 'acct-a', consentVersion: 'v' }
const two = { ...on, missingBackups: 2, missingBackupsKey: '2-k' }

async function mount(t, initial, { list = async () => ({ accountScope: 'acct-a', files }), remove } = {}) {
  let state = initial
  const deletes = [], handlers = new Map()
  const uni = { $on(name, fn) { handlers.set(name, fn) }, $off() {} }
  const options = new Function('getMobileBackupConsent', 'setMobileBackupConsent', 'getMissingMobileBackups', 'deleteMissingMobileBackups',
    'ACCOUNT_CHANGED_EVENT', 'accountPageUrl', 'openExternalUrl', 'uni', 'OPEN_BACKUP_CONSENT_EVENT', 'errorText', script)(
    async () => ({ ...state }), async () => ({ decided: true }), list,
    async (body) => { deletes.push(body); return remove ? remove(body) : (state = on, { accountScope: 'acct-a', files: [] }) },
    'awd:account-changed', () => '', () => {}, uni, 'awd:open-backup-consent', errorText)
  const host = document.createElement('div'); document.body.append(host)
  let vm
  const app = Vue.createApp({ render: () => Vue.h({ ...options, template: sfc.template.content }, { ref: (v) => { vm = v } }) })
  app.config.globalProperties.$t = (key, params) => key + (params ? JSON.stringify(params) : '')
  app.config.globalProperties.$i18n = { locale: 'en-US' }
  app.config.warnHandler = () => {}
  app.config.compilerOptions.isCustomElement = (tag) => tag === 'view'
  app.mount(host)
  t.after(() => { app.unmount(); host.remove(); clearTimeout(vm?.timer) })
  await tick()
  const bar = () => host.querySelector('.backup-trigger').textContent
  const dialog = () => document.querySelector('.backup-dialog')?.textContent || ''
  const press = async (key) => {
    const button = [...document.querySelectorAll('.backup-dialog button')].find((b) => b.textContent.startsWith('workbench.mobileBackup.' + key))
    assert.ok(button, 'button ' + key); button.click(); await tick(); clearTimeout(vm.timer)
  }
  const open = async () => { host.querySelector('.backup-trigger').click(); await tick(); clearTimeout(vm.timer) }
  return { vm, deletes, bar, dialog, press, open, handlers, setState(next) { state = next }, async poll() { await vm.refresh(); await tick(); clearTimeout(vm.timer) } }
}
test.beforeEach(() => localStorage.clear())

test('the status bar says how many files are missing, without opening anything', async (t) => {
  const f = await mount(t, two)
  assert.match(f.bar(), /mobileBackup\.missingLabel\{"count":2\}/)
  assert.equal(f.vm.open, false)
})

test('nothing is said when no file is missing, backup is off, or an older service does not report it', async (t) => {
  for (const state of [on, { ...on, missingBackups: 0, missingBackupsKey: '' }, { ...two, enabled: false }]) {
    const f = await mount(t, state)
    await f.open()
    assert.doesNotMatch(f.bar() + f.dialog(), /mobileBackup\.missing/)
    f.vm.open = false; await tick()
  }
})

test('the reminder is there after the plan ended too', async (t) => {
  const f = await mount(t, { ...two, subscriptionActive: false, cloudAccess: { canWrite: false, canRead: true, reason: 'subscription' } })
  assert.match(f.bar(), /missingLabel/)
  await f.open()
  assert.match(f.dialog(), /mobileBackup\.missingNotice\{"count":2\}/)
})

test('keeping them quiets the reminder until the list changes, and removes nothing', async (t) => {
  const f = await mount(t, two)
  await f.open()
  await f.press('missingKeep')
  assert.doesNotMatch(f.bar(), /missingLabel/)
  await f.poll()
  assert.doesNotMatch(f.bar(), /missingLabel/)
  const again = await mount(t, two)
  assert.doesNotMatch(again.bar(), /missingLabel/, 'remembered after a restart')
  const other = await mount(t, { ...two, accountScope: 'acct-b' })
  assert.match(other.bar(), /missingLabel/, 'only for the account that chose it')
  f.setState({ ...two, missingBackups: 3, missingBackupsKey: '3-k' })
  await f.poll()
  assert.match(f.bar(), /missingLabel\{"count":3\}/)
  assert.equal(f.deletes.length, 0)
})

test('backups are removed only after the files were shown and the user confirmed', async (t) => {
  const f = await mount(t, two)
  await f.open()
  assert.doesNotMatch(f.dialog(), /missingDelete/, 'no removal before the list was shown')
  await f.press('missingShow')
  assert.match(f.dialog(), /evidence\/contract\.pdf/); assert.match(f.dialog(), /notes\.docx/); assert.match(f.dialog(), /Lease/)
  await f.press('missingDelete')
  assert.equal(f.deletes.length, 0, 'asks once more first')
  assert.match(f.dialog(), /mobileBackup\.missingConfirm\{"count":2\}/)
  await f.press('missingCancel')
  assert.equal(f.deletes.length, 0)
  await f.press('missingDelete')
  await f.press('missingConfirmDelete')
  assert.deepEqual(f.deletes, [{ accountScope: 'acct-a', files }])
  assert.doesNotMatch(f.bar() + f.dialog(), /mobileBackup\.missing/)
})

test('a failed list or removal says so and leaves the reminder in place', async (t) => {
  const broken = await mount(t, two, { list: async () => { throw new Error('offline') } })
  await broken.open(); await broken.press('missingShow')
  assert.match(broken.dialog(), /mobileBackup\.error/)
  assert.doesNotMatch(broken.dialog(), /missingDelete/)
  broken.vm.open = false; await tick()
  const f = await mount(t, two, { remove: async () => { throw new Error('offline') } })
  await f.open(); await f.press('missingShow'); await f.press('missingDelete'); await f.press('missingConfirmDelete')
  assert.match(f.dialog(), /mobileBackup\.error/)
  assert.match(f.bar(), /missingLabel/)
})

test('switching accounts forgets the list of the other account', async (t) => {
  const f = await mount(t, two)
  await f.open(); await f.press('missingShow')
  f.setState({ ...two, accountScope: 'acct-b' })
  f.handlers.get('awd:account-changed')()
  await tick(); clearTimeout(f.vm.timer)
  await f.open()
  assert.doesNotMatch(f.dialog(), /contract\.pdf/)
})
