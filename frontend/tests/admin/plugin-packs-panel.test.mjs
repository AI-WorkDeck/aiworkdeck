// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 1202-0650: Settings > Components "Installed with plugins". When Charts fails because its engine is still
// downloading or missing, this row is where a lawyer sees why and presses Retry.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { packFailureText } from '../../src/utils/packFailureText.js'

const src = readFileSync(new URL('../../src/components/admin/PluginPacksPanel.vue', import.meta.url), 'utf8')
const script = src.slice(src.indexOf('<script>') + 8, src.indexOf('</script>'))
  .replace(/^import .*$/gm, '').replace('export default', 'globalThis.component =')

function setup({ list, install = async () => ({ code: 0 }) }) {
  const timers = []
  const sandbox = {
    SettingsSection: {}, optionalComponents: list, packInstall: install,
    formatBytes: (n) => `${Math.round(n / 1048576)} MB`, packFailureText,
    setTimeout: (fn, ms) => { timers.push({ fn, ms }); return timers.length }, clearTimeout: () => {},
  }
  vm.runInNewContext(script, sandbox)
  const component = sandbox.component
  const instance = { ...component.data(), alive: true, $t: (k, p) => (p ? `${k}:${JSON.stringify(p)}` : k) }
  for (const [key, value] of Object.entries(component.methods)) instance[key] = value.bind(instance)
  return { instance, timers }
}

const litviz = (over) => ({ packId: 'litigation-visual', plugins: ['Charts'], state: 'missing', percent: -1, error: null,
  downloadBytes: 120 * 1048576, unpackedBytes: 410 * 1048576, ...over })

test('status text covers ready, downloading with percent, failed with reason, and missing', () => {
  const { instance } = setup({ list: async () => ({ code: 0, pluginPacks: [] }) })
  assert.equal(instance.statusText(litviz({ state: 'ready' })), 'admin.compReady')
  assert.equal(instance.statusText(litviz({ state: 'downloading', percent: 42 })), 'admin.pluginPackDownloading:{"percent":42}')
  assert.equal(instance.statusText(litviz({ state: 'downloading', percent: -1 })), 'admin.compDownloading')
  // dev-board#2137: the reason is worded by code in the UI language; the backend's raw text is never shown
  assert.equal(instance.statusText(litviz({ state: 'failed', error: 'mirror timed out', errorCode: 'network' })), 'errors.packFailNetwork')
  assert.equal(instance.statusText(litviz({ state: 'failed', error: 'mirror timed out' })), 'errors.packFailOther')
  assert.equal(instance.statusText(litviz({ state: 'failed' })), 'errors.packFailOther')
  assert.equal(instance.statusText(litviz()), 'admin.compNotDownloaded')
  assert.equal(instance.sizeText(litviz({ state: 'ready' })), '410 MB', 'ready shows size on disk')
  assert.equal(instance.sizeText(litviz()), '120 MB', 'not yet installed shows download size')
})

test('Retry starts the install for that pack, then reloads and keeps polling while it downloads', async () => {
  const installed = []
  let state = 'failed'
  const { instance, timers } = setup({
    list: async () => ({ code: 0, pluginPacks: [litviz({ state })] }),
    install: async (id) => { installed.push(id); state = 'downloading'; return { code: 0 } },
  })
  await instance.load()
  assert.equal(instance.packs[0].state, 'failed')
  assert.equal(timers.length, 0, 'nothing in flight: no polling')

  await instance.retry(instance.packs[0])
  assert.deepEqual(installed, ['litigation-visual'])
  assert.equal(instance.packs[0].state, 'downloading')
  assert.equal(instance.retrying, '')
  assert.equal(timers.length, 1, 'downloading: poll again')
  assert.equal(timers[0].ms, 2000)
})

test('a refused Retry shows the backend reason and leaves the row retryable', async () => {
  const { instance } = setup({
    list: async () => ({ code: 0, pluginPacks: [litviz()] }),
    install: async () => ({ code: 1, message: 'Administrator permission required' }),
  })
  await instance.load()
  await instance.retry(instance.packs[0])
  assert.equal(instance.error, 'Administrator permission required')
  assert.equal(instance.packs[0].state, 'missing')
})

test('no plugin needs a pack, or the list fails: the block stays hidden', async () => {
  let { instance } = setup({ list: async () => ({ code: 0, pluginPacks: [] }) })
  await instance.load(); assert.equal(instance.packs.length, 0)
  ;({ instance } = setup({ list: async () => { throw new Error('offline') } }))
  await instance.load(); assert.equal(instance.packs.length, 0)
  assert.match(src, /<SettingsSection v-if="packs\.length"/)
  assert.doesNotMatch(src, /packUninstall|common\.delete/, 'no Delete: the plugin would fetch it again')
})
