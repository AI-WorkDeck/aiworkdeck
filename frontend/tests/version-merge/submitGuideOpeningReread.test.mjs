// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * The 交稿 guide paints its checklist from the page's snapshot at once and re-reads online
 * (checkCloud) at the same time. Until that re-read lands every step button is held (busy,
 * 0.44.1 list B3) and carries awd-btn-disabled: a tap then does nothing.
 *
 * The J11 journey clicked 「取回最新稿」 as soon as the classes showed sg-active. On a slow CI
 * run the online re-read took longer than that, the tap was dropped and the journey waited
 * 30 s for a conflict dialog that was never asked for. The journey must wait until the
 * button is no longer disabled.
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { errorText } from '../_lib/error-text.mjs'
globalThis.errorText = errorText

const source = readFileSync(new URL('../../src/components/collab/SubmitDraftGuide.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>')).replace(/^import[\s\S]*?from .*$/gm, '').replace('export default', 'return')
const journey = readFileSync(new URL('../app-e2e/run.mjs', import.meta.url), 'utf8')

function guide() {
  const pulls = []
  let releaseCheck
  const checkGate = new Promise((resolve) => { releaseCheck = resolve })
  const api = {
    endWorkSession: async () => ({}),
    updateFromCloud: async () => { pulls.push(1); return { data: { status: 'CONFLICT' } } },
    uploadToCloud: async () => ({}),
    getVersionStatus: async () => ({ data: { working: false } }),
    getCloudStatus: async () => ({ data: { remoteAhead: true, remoteAheadCount: 2 } }),
    // the online re-read is slow: it only answers when the test releases it
    checkCloud: async () => { await checkGate; return { data: { remoteAhead: true, remoteAheadCount: 2 } } },
  }
  const component = new Function('endWorkSession', 'updateFromCloud', 'uploadToCloud', 'getVersionStatus', 'getCloudStatus', 'checkCloud', 'submitGuideSteps', 'pullStepText', 'uni', 'console', 'setInterval', 'window', script)(
    api.endWorkSession, api.updateFromCloud, api.uploadToCloud, api.getVersionStatus, api.getCloudStatus, api.checkCloud,
    () => ({ steps: [] }), () => '', { showToast() {} }, { warn() {} }, () => 0, undefined)
  const vm = {
    ...component.data(), projectId: 7, visible: true, mode: 'guide', working: false,
    cloud: { remoteAhead: true, remoteAheadCount: 2 }, events: [],
    $emit(name) { this.events.push(name) }, $t: (k) => k,
  }
  for (const [name, fn] of Object.entries(component.methods)) vm[name] = fn.bind(vm)
  return { vm, component, pulls, releaseCheck }
}

test('a tap on 「取回最新稿」 before the opening re-read lands is dropped', async () => {
  const { vm, component, pulls, releaseCheck } = guide()
  component.watch.visible.call(vm, true)
  assert.equal(vm.busy, true, 'the buttons are held while the opening re-read is in flight')
  await vm.runStep({ id: 'pull-latest', state: 'active' })
  assert.equal(pulls.length, 0, 'nothing is pulled: this is the tap the J11 journey lost')
  releaseCheck()
  await new Promise((resolve) => setImmediate(resolve))
  assert.equal(vm.busy, false)
  await vm.runStep({ id: 'pull-latest', state: 'active' })
  assert.equal(pulls.length, 1, 'once the re-read has landed the same tap pulls')
  assert.ok(vm.events.includes('conflict'))
})

test('the held state is visible to the journey as awd-btn-disabled', () => {
  const template = source.slice(0, source.indexOf('<script>'))
  assert.match(template, /\(step\.state !== 'active' \|\| busy\) \? 'awd-btn-disabled'/)
})

test('the J11 journey waits for the pull button to be enabled before clicking it', () => {
  const start = journey.indexOf("A：点「交稿」按引导取回新稿后冲突弹窗标签正确")
  assert.ok(start > 0, 'the journey step is still there')
  const stepBody = journey.slice(start, journey.indexOf('await step(', start + 10))
  const clicks = [...stepBody.matchAll(/mouseClickSel\(([^)]*)\)/g)].map((m) => m[1])
  const pullClick = clicks.find((arg) => /pullBtn|sg-step-pull-latest/.test(arg))
  assert.ok(pullClick, 'the step clicks the pull button')
  const selector = pullClick === 'pullBtn'
    ? (/const pullBtn = '([^']+)'/.exec(stepBody) || [])[1]
    : pullClick
  assert.ok(selector && selector.includes(':not(.awd-btn-disabled)'),
    'the click target excludes a held (disabled) button: ' + selector)
})
