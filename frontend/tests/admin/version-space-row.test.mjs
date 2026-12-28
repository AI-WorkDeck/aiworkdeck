// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2792: "Free Up Space" shows the number first, and only then offers the button that changes something.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compile } from '@vue/compiler-dom'
import * as Vue from 'vue'
import { renderToString } from 'vue/server-renderer'

const read = (path) => readFileSync(new URL(path, import.meta.url), 'utf8')
const sfc = read('../../src/components/settings/VersionSpaceRow.vue')
const template = sfc.match(/<template>([\s\S]*)<\/template>/)[1]
const script = sfc.slice(sfc.indexOf('<script>') + '<script>'.length, sfc.indexOf('</script>')).replace(/^import .*$/gm, '').replace('export default', 'return')
const zh = (await import('../../src/locales/zh-CN/admin.js')).default
const text = (key, args = {}) => zh[key.replace('admin.', '')].replace(/\{(\w+)\}/g, (_, name) => args[name])

const state = (over) => ({
  available: true, phase: 'IDLE', stopping: false, position: 0, total: 0, bytes: 0, projects: [], problems: [], ...over,
})

function row(answers) {
  const calls = [], timers = [], events = []
  const api = (name) => async () => {
    calls.push(name)
    const answer = answers.shift()
    if (answer instanceof Error) throw answer
    return answer
  }
  const deps = {
    getVersionSpace: api('get'), checkVersionSpace: api('check'), releaseVersionSpace: api('release'), stopVersionSpace: api('stop'),
    SettingsRow: {},
    setTimeout: (fn) => timers.push(fn), clearTimeout: () => {},
  }
  // eslint-disable-next-line no-new-func
  const component = new Function(...Object.keys(deps), script)(...Object.values(deps))
  const vm = { ...component.data(), $t: text, sizeText: (n) => `${n} B`, $emit: (name) => events.push(name) }
  for (const [name, method] of Object.entries(component.methods)) vm[name] = method
  for (const [name, get] of Object.entries(component.computed)) Object.defineProperty(vm, name, { get })
  return { vm, calls, timers, events, component }
}

async function html(space, over = {}) {
  const { component } = row([])
  const render = new Function('Vue', compile(template, { mode: 'function', prefixIdentifiers: true, isCustomElement: (t) => ['view', 'text'].includes(t) }).code)(Vue)
  const app = Vue.createSSRApp({
    ...component, template: undefined, render, mounted: undefined, data: () => ({ ...component.data(), space, ...over }),
    components: { SettingsRow: { props: ['label'], render() { return Vue.h('div', [this.label, this.$slots.default()]) } } },
  }, { sizeText: (n) => `${n} B` })
  app.config.globalProperties.$t = text
  app.config.compilerOptions.isCustomElement = (t) => ['view', 'text'].includes(t)
  return renderToString(app)
}

test('a check comes first; the number, the promise and the backup note come with the button', async () => {
  const before = await html(state())
  assert.match(before, />\s*检查\s*</)
  assert.doesNotMatch(before, /释放空间/)

  const after = await html(state({ phase: 'CHECKED', bytes: 12, projects: [{ id: 7, name: '甲项目', bytes: 12 }] }))
  assert.match(after, /最多可释放 12 B。所有版本都会保留，内容不变。/)
  assert.match(after, />\s*释放空间\s*</)
  assert.match(after, /版本记录和文件在同一块磁盘上，不能代替备份。/)
})

test('nothing to free: no button that changes something', async () => {
  const page = await html(state({ phase: 'CHECKED' }))
  assert.match(page, /没有可释放的空间。/)
  assert.doesNotMatch(page, />\s*释放空间\s*</)
})

test('not shown where sharing is impossible, but an unfinished project is still reported', async () => {
  assert.doesNotMatch(await html(state({ available: false })), /检查/)
  const page = await html(state({ available: false, problems: [{ id: 7, name: '甲项目', kind: 'UNFINISHED', count: 0 }] }))
  assert.match(page, /甲项目.*还没有处理完/)
  assert.doesNotMatch(page, /<button/)
})

test('every problem names the project', () => {
  const { vm } = row([])
  for (const kind of ['UNREAD', 'DAMAGED', 'SKIPPED', 'RESTORED', 'UNFINISHED', 'NO_ROOM', 'DISK_FULL']) {
    assert.match(vm.problemText({ id: 7, name: '甲项目', kind, count: 3 }), /甲项目/)
  }
  assert.match(vm.problemText({ id: 7, name: '甲项目', kind: 'SKIPPED', count: 3 }), /3/)
  assert.match(vm.problemText({ id: 7, name: '甲项目', kind: 'DISK_FULL', count: 0 }), /磁盘已满，腾出空间后会自动接着恢复/)
})

test('follows the work until it is done, then has the space counted again', async () => {
  const { vm, calls, timers, events } = row([
    state({ phase: 'CHECKED', bytes: 5 }), state({ phase: 'RELEASING', position: 1, total: 2 }), state({ phase: 'DONE', bytes: 5 }),
  ])
  await vm.ask(vm.checkVersionSpace)
  await vm.act(vm.releaseVersionSpace)
  assert.equal(vm.message, '正在处理第 1 个项目，共 2 个…')
  assert.deepEqual(events, [])
  await timers.at(-1)()
  assert.deepEqual(calls, ['check', 'release', 'get'])
  assert.deepEqual(events, ['released'])
  assert.match(vm.message, /^已处理 5 B。/)
})

test('a lost answer during the work does not end the display; Settings closed ends the questions', async () => {
  const { vm, timers, component } = row([state({ phase: 'RELEASING' }), new Error('offline'), state({ phase: 'RELEASING' })])
  await vm.act(vm.releaseVersionSpace)
  await timers.at(-1)()
  assert.equal(vm.running, true)
  assert.equal(timers.length, 2)
  const pending = timers.at(-1)()
  component.beforeUnmount.call(vm)
  await pending
  assert.equal(timers.length, 2)
})

test('stopping is shown, and freeing nothing is not called done', async () => {
  const { vm } = row([state({ phase: 'RELEASING', stopping: true }), state({ phase: 'DONE' })])
  await vm.act(vm.stopVersionSpace)
  assert.match(vm.message, /正在停止/)
  await vm.ask(vm.checkVersionSpace)
  assert.equal(vm.message, '这次没有释放空间。')
})

test('the row sits under the space used', () => {
  const usage = read('../../src/components/settings/VersionUsageRow.vue')
  assert.match(usage, /<VersionSpaceRow :size-text="sizeText" @released="load\(true\)" \/>/)
})

// The backend continues recovery after the foreground job is DONE.
test('keep checking while DISK_FULL recovery remains pending', async () => {
  const full = state({ phase: 'DONE', problems: [{ id: 7, name: '合成项目', kind: 'DISK_FULL', count: 0 }] })
  const restored = state({ phase: 'DONE', problems: [{ id: 7, name: '合成项目', kind: 'RESTORED', count: 0 }] })
  const { vm, calls, timers } = row([full, restored])
  vm.space = state({ phase: 'RELEASING' })
  await vm.act(vm.releaseVersionSpace)
  assert.equal(vm.space.problems[0].kind, 'DISK_FULL')
  assert.deepEqual(calls, ['release'])
  assert.ok(timers.length > 0, 'DISK_FULL must schedule a status request even after phase DONE; otherwise RESTORED is never fetched')
  await timers.at(-1)()
  assert.equal(vm.space.problems[0].kind, 'RESTORED')
})

test('once the disk has room again and the rest is done, the questions stop', async () => {
  const full = { id: 7, name: '甲项目', kind: 'DISK_FULL', count: 0 }
  for (const phase of ['DONE', 'IDLE']) {
    for (const problems of [[{ ...full, kind: 'RESTORED' }], []]) {
      const { vm, calls, timers, events } = row([state({ phase, problems: [full] }), new Error('offline'), state({ phase, problems })])
      vm.space = state({ phase: 'RELEASING' })
      await vm.act(vm.releaseVersionSpace)
      assert.deepEqual(events, ['released'], 'the space is counted again without waiting for the disk')
      await timers.at(-1)()
      assert.equal(vm.space.problems[0].kind, 'DISK_FULL')
      assert.equal(timers.length, 2, 'a lost answer does not end the questions')
      await timers.at(-1)()
      assert.deepEqual(vm.space.problems, problems)
      assert.deepEqual(calls, ['release', 'get', 'get'])
      assert.equal(timers.length, 2)
      assert.deepEqual(events, ['released'])
    }
  }
})

test('Settings closed while the disk is full ends the questions', async () => {
  const full = state({ phase: 'DONE', problems: [{ id: 7, name: '甲项目', kind: 'DISK_FULL', count: 0 }] })
  const { vm, timers, component } = row([full, full])
  await vm.ask(vm.checkVersionSpace)
  const pending = timers.at(-1)()
  component.beforeUnmount.call(vm)
  await pending
  assert.equal(timers.length, 1)
})

test('an older answer does not take the place of the answer to a button', async () => {
  const full = state({ phase: 'DONE', problems: [{ id: 7, name: '甲项目', kind: 'DISK_FULL', count: 0 }] })
  const { vm, timers } = row([state({ phase: 'CHECKING' })])
  vm.space = full
  let late
  const asked = vm.ask(() => new Promise((resolve) => { late = resolve }))
  await vm.act(vm.checkVersionSpace)
  late(full)
  await asked
  assert.equal(vm.space.phase, 'CHECKING')
  assert.equal(timers.length, 1)
})
