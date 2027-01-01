// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 语音面板的三态（设计 §4.2）。0.38.0 起多了一态：运行时本身没装。
// 「运行时没装」和「模型没下」的下一步不同（前者 200MB，后者 300MB，且必须先装前者），
// 合并成一句「引擎没就绪」会让用户点了下载还是用不了。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import zh from '../../src/locales/zh-CN/panels.js'
import en from '../../src/locales/en-US/panels.js'

const source = readFileSync(new URL('../../src/components/EasyVoicePane.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '')

// 顶层 import 被剥掉之后，脚本里引用到的名字要靠形参补回来（与 recorder-gate 同型）。
const HARNESS_ARGS = ['host', 'ICONS', 'componentDownloads', 'AwdSelect', 'getTtsVoices', 'defaultTtsVoice']

function pane(over, host = { model: {}, services: {} }, getTtsVoices = async () => []) {
  const factory = new Function(...HARNESS_ARGS, script.replace('export default', 'return'))
  const component = factory(
    host, {},
    { state: { items: [] }, load: async () => {}, fillSizes: async () => {}, installOne: async () => true,
      isInstalling: () => false, claim: () => () => {} },
    {}, getTtsVoices, () => null,
  )
  const vm = Object.assign(component.data(), component.methods, { $t: (k) => k }, over)
  for (const [key, fn] of Object.entries(component.computed)) {
    Object.defineProperty(vm, key, { get: () => fn.call(vm) })
  }
  return vm
}

test('运行时没装 → gate 说的是「组件还没装」，按钮是下载组件', () => {
  const vm = pane({ voicesLoaded: true, voices: [], runtimeInstalled: false, modelState: 'absent' })
  assert.equal(vm.engineGateVisible, true)
  assert.equal(vm.gateMessage, 'panels.evRuntimeMissing')
})

test('运行时装了、模型没下 → 仍是原来的「模型没下」文案', () => {
  const vm = pane({ voicesLoaded: true, voices: [], runtimeInstalled: true, modelState: 'absent' })
  assert.equal(vm.gateMessage, 'panels.evModelMissing')
})

test('都装了但拿不到音色 → 「引擎没跑起来」，指向重新检测而不是再下一次', () => {
  const vm = pane({ voicesLoaded: true, voices: [], runtimeInstalled: true, modelState: 'installed' })
  assert.equal(vm.gateMessage, 'panels.evEngineNotRunning')
})

test('都装好了就不再给下载按钮（否则用户会以为还差点什么）', () => {
  const vm = pane({ voicesLoaded: true, voices: [], runtimeInstalled: true, modelState: 'installed' })
  assert.equal(vm.canDownloadModel, false)
})

test('两语言都有新增的运行时缺失文案', () => {
  assert.ok(zh.evRuntimeMissing)
  assert.ok(zh.evDownloadComponent)
  assert.ok(en.evRuntimeMissing)
  assert.ok(en.evDownloadComponent)
})

test('下载按钮走 useOptionalComponents 的编排，不再直接调 host.model.download', () => {
  assert.match(script, /installOne/)
  assert.ok(!/host\.model\.download\(TTS_MODEL_ID\)/.test(script),
    '直接下模型会跳过运行时，模型下载器本身就跑在运行时的 venv 里')
})

test('dev-board#1899：组件下载失败的原因留在面板上（不只是一闪而过的 toast）', () => {
  const gate = source.slice(source.indexOf('class="ev-gate"'), source.indexOf('class="ev-gate-actions"'))
  assert.match(gate, /componentItem\.phase === 'failed'/)
  assert.match(gate, /components\.stateFailed/)
})

// 按需启动（dev-board#2226）：第一次打开面板时引擎才启动。
test('重新检测时引擎起不来 → 面板写出原因；下一次起来了就清掉', async () => {
  let answer = { ok: false, message: 'WHY-IT-FAILED' }
  const vm = pane({ runtimeInstalled: true, modelState: 'installed', voices: [], fetchVoices() { this.voicesLoaded = true } },
    { model: {}, services: { ensure: async name => { assert.equal(name, 'kokoro-service'); return answer } } })
  await vm.startEngineThenRefresh()
  assert.equal(vm.gateMessage, 'WHY-IT-FAILED')
  answer = { ok: true }
  await vm.startEngineThenRefresh()
  assert.equal(vm.gateMessage, 'panels.evEngineNotRunning')
})

test('等音色超过一会儿才改说「正在启动」，拿到后收起', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let done
  const vm = pane({ runtimeInstalled: true, modelState: 'installed' }, undefined, () => new Promise(r => { done = r }))
  const loading = vm.fetchVoices()
  t.mock.timers.tick(1000)
  assert.equal(vm.engineStarting, false)
  t.mock.timers.tick(1000)
  assert.equal(vm.engineStarting, true)
  done([])
  await loading
  assert.equal(vm.engineStarting, false)
  assert.equal(vm.voicesLoaded, true)
  t.mock.timers.tick(5000)
  assert.equal(vm.engineStarting, false)
})

test('朗读请求的超时要盖得住冷启动（uni.request 默认只有 60 秒）', () => {
  const api = readFileSync(new URL('../../src/services/api.js', import.meta.url), 'utf8')
  assert.ok(Number(api.match(/const TTS_TIMEOUT = (\d+)/)[1]) >= 300000)
  assert.equal(api.match(/timeout: TTS_TIMEOUT/g).length, 2)
})
