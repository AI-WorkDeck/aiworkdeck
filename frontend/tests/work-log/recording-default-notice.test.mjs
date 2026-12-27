// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 工作记录默认开启的首次告知（dev-board#1890）：owner 定为保留弹窗、一句话 + 就地关闭的开关（dev-board#2460）。
// 读 project-overview.vue 里 startActivityTracking 的源码，换上替身后执行。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')

function method(name) {
  const start = page.indexOf(`\n    ${name}() {`)
  assert.ok(start > 0, `${name} exists`)
  const end = page.indexOf('\n    },', start)
  const body = page.slice(page.indexOf('{', start) + 1, end)
  return new Function('activityTracker', 'showDialog', 'uni', body)
}

const start = method('startActivityTracking')

async function run({ notice, option, confirm = true, desktop = true }) {
  const dialogs = []
  let toggled = 0
  const tracker = {
    start() {},
    getRecordingState: () => true,
    takeDefaultOnNotice: () => notice,
  }
  const showDialog = (opts) => { dialogs.push(opts); return Promise.resolve({ confirm, cancel: !confirm, option }) }
  const vm = {
    hasNamedProject: true,
    isDesktopApp: desktop,
    isRecording: false,
    trackCurrentTab() {},
    toggleRecording() { toggled++; this.isRecording = false },
    $t: (k) => k,
  }
  start.call(vm, tracker, showDialog, { showModal() { throw new Error('uni.showModal must not be used here') } })
  await new Promise((r) => setTimeout(r, 0))
  return { dialogs, toggled, vm }
}

test('first open shows one notice with an off switch, unchecked, and no cancel button', async () => {
  const { dialogs, toggled, vm } = await run({ notice: true, option: false })
  assert.equal(dialogs.length, 1)
  assert.equal(dialogs[0].content, 'workbench.recordingDefaultOnBody')
  assert.equal(dialogs[0].optionLabel, 'workbench.recordingDefaultOnTurnOff')
  assert.equal(dialogs[0].optionChecked, false)
  assert.equal(dialogs[0].showCancel, false)
  assert.equal(toggled, 0)
  assert.equal(vm.isRecording, true)
})

test('the web version says the log is kept on the server, for how long, in every locale', async () => {
  const { dialogs } = await run({ notice: true, option: false, desktop: false })
  assert.equal(dialogs[0].content, 'workbenchOps.recordingDefaultOnBodyWeb')
  assert.match(page, /class="status-item status-recording[^>]*:title="\$t\(isDesktopApp \? 'workbench\.recordingActiveTip' : 'workbenchOps\.recordingActiveTipWeb'\)"/)
  const dir = new URL('../../src/locales/', import.meta.url)
  for (const loc of readdirSync(dir, { withFileTypes: true }).filter((e) => e.isDirectory()).map((e) => e.name)) {
    const words = (await import(new URL(`${loc}/workbenchOps.js`, dir))).default
    for (const key of ['recordingDefaultOnBodyWeb', 'recordingActiveTipWeb']) assert.match(words[key], /180/, `${loc}.${key}`)
  }
})

test('ticking the switch and confirming turns recording off', async () => {
  const { toggled, vm } = await run({ notice: true, option: true })
  assert.equal(toggled, 1)
  assert.equal(vm.isRecording, false)
})

test('dismissing (Esc / mask) never turns recording off', async () => {
  const { toggled } = await run({ notice: true, option: true, confirm: false })
  assert.equal(toggled, 0)
})

test('no notice after the first time', async () => {
  const { dialogs } = await run({ notice: false })
  assert.equal(dialogs.length, 0)
})

test('the body is one plain sentence and the switch label exists in every locale', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter((e) => e.isDirectory()).map((e) => e.name)
  assert.ok(locales.length >= 20)
  for (const loc of locales) {
    const wb = (await import(new URL(`${loc}/workbench.js`, dir))).default
    const body = wb.recordingDefaultOnBody
    assert.ok(wb.recordingDefaultOnTurnOff, `${loc} has recordingDefaultOnTurnOff`)
    assert.ok(body && body.length <= 160, `${loc} body is short`)
    // 一句：句末之外不再有句号 / 问号 / 感叹号，也不再讲顶栏按钮在哪
    const inner = body.replace(/[。.!?！？]\s*$/, '')
    assert.doesNotMatch(inner, /[。！？]|[.!?](\s|$)/, `${loc} body is one sentence: ${body}`)
    assert.doesNotMatch(body, /⋯/, `${loc} body no longer explains the top bar`)
  }
})
