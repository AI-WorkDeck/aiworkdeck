// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// BUG-07（v0.49.0 真机批次 H）：项目列表页 navigateTo 进「新建项目」向导后，
// 点向导页「返回项目列表」若也用 navigateTo，会在页面栈里堆出第二个列表实例
// （双向 navigateTo 页面栈多实例地雷）。全局返回键（globalBack.js）的可见性
// 判据只看「栈深度 > 1」，堆出的多余实例会让它在真正回到列表后仍然显示，
// 点击又用 navigateBack 弹回向导页——与真机复现一致。
//
// 断言：上一页是项目列表时必须用 navigateBack 弹出本页（回到唯一的列表实例，
// 栈深度降到 1，返回键随之消失）；不是从列表进来时（真机路径：菜单「文件 > 新建项目…」
// 经 appMenuBridge.js reLaunch 进向导，栈只有向导一页）用 redirectTo 同级替换，不压栈。
import { chatOpeningMethods } from '../../src/pages/project-overview/chatOpening.js'
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { flushDirtyEditors } from '../../src/pages/project-overview/flushDirtyEditors.js'

const src = readFileSync(new URL('../../src/pages/newproject/index.vue', import.meta.url), 'utf8')

function extractBody(name) {
  const head = src.indexOf(`${name}() {`)
  assert.ok(head > 0, `找不到 ${name}`)
  const start = src.indexOf('{', head)
  let depth = 0
  for (let i = start; i < src.length; i++) {
    if (src[i] === '{') depth++
    else if (src[i] === '}' && --depth === 0) return src.slice(start, i + 1)
  }
  throw new Error(`${name} 的括号没配上`)
}

function build(pages) {
  const calls = { navigateTo: [], navigateBack: [], redirectTo: [], reLaunch: [] }
  const uni = {
    navigateTo: (o) => calls.navigateTo.push(o.url),
    redirectTo: (o) => calls.redirectTo.push(o.url),
    reLaunch: (o) => calls.reLaunch.push(o.url),
    navigateBack: (o) => calls.navigateBack.push(o && o.delta),
  }
  const getCurrentPages = () => pages
  const fn = new Function(
    'uni', 'getCurrentPages',
    `return function goToProjectList() ${extractBody('goToProjectList')}`,
  )(uni, getCurrentPages)
  return { fn, calls }
}

test('从项目列表页进入向导后「返回项目列表」用 navigateBack 弹出本页，不再 navigateTo 堆栈', () => {
  const pages = [
    { route: 'pages/project-list/project-list' },
    { route: 'pages/newproject/index' },
  ]
  const { fn, calls } = build(pages)

  fn()

  assert.deepEqual(calls.navigateBack, [1], '上一页是列表时必须 navigateBack 弹出本页')
  assert.deepEqual(calls.navigateTo, [], '不应该再 navigateTo 堆出第二个列表实例')
})

test('菜单「文件 > 新建项目…」reLaunch 进向导（栈只有本页）时用 redirectTo 替换，不压栈', () => {
  // appMenuBridge.js 用 uni.reLaunch 打开向导：页面栈 = [newproject]
  const pages = [{ route: 'pages/newproject/index' }]
  const { fn, calls } = build(pages)

  fn()

  assert.deepEqual(calls.redirectTo, ['/pages/project-list/project-list'], '同级替换，栈深度保持 1')
  assert.deepEqual(calls.navigateTo, [], 'navigateTo 会把栈压成两层，全局返回键随之出现')
  assert.deepEqual(calls.navigateBack, [])
})

for (const saved of [true, false]) test(`工作台新建项目先等保存，保存结果 ${saved} 决定是否进入向导`, async () => {
  const bridge = readFileSync(new URL('../../src/utils/appMenuBridge.js', import.meta.url), 'utf8')
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const menu = readFileSync(new URL('../../src/pages/project-overview/menuCommands.js', import.meta.url), 'utf8')
    .replace(/^import .*$/gm, '').replace('export const menuCommandsMethods =', 'return')
  const events = [], pages = [{ route: 'pages/project-overview/project-overview' }]
  let finishSave, pending
  const editor = { ready: true, dirty: true, file: { id: 1 }, async flushSave() {
    events.push('save')
    const result = await new Promise(resolve => { finishSave = resolve })
    if (result) this.dirty = false
    return result
  } }
  const uni = {
    reLaunch: options => { events.push('go'); pages.splice(0, pages.length, { route: options.url.slice(1) }); options.success?.() },
    showModal() {}, showToast() {},
    $emit: (_event, command) => { pending = methods.runMenuCommand.call(vm, command) },
  }
  const from = page.indexOf('    async leaveWorkbench('), end = page.indexOf('    goAllProjects()', from)
  const methods = new Function(menu)()
  const vm = { ...chatOpeningMethods, $refs: {}, _libreRefs: { editor }, $t: k => k, $nextTick() {},
    ...new Function('flushDirtyEditors', 'uni', 'confirmLeaveWithDrafts', 'leaveAttempt', 'return {' + page.slice(from, end) + '}')(flushDirtyEditors, uni, async () => true, () => ({})) }
  const run = new Function('state', 'uni', 'COMMAND_EVENT', bridge.slice(bridge.indexOf('function navigateFromMenu('), bridge.indexOf('async function handleAction(')) + ';return runAppCommand')({ page: 'workbench' }, uni, 'menu')
  await run('newProject')
  assert.deepEqual(events, ['save'], '保存完成前不能销毁工作台')
  finishSave(saved)
  await pending
  assert.deepEqual(events, saved ? ['save', 'go'] : ['save'])
  assert.equal(pages.length, 1)
  assert.equal(pages[0].route, saved ? 'pages/newproject/index' : 'pages/project-overview/project-overview')
  if (saved) {
    const back = build(pages)
    back.fn()
    assert.deepEqual(back.calls.redirectTo, ['/pages/project-list/project-list'])
    assert.deepEqual(back.calls.navigateTo, [], '返回不能再压入一个列表页')
    assert.deepEqual(back.calls.navigateBack, [])
  }
})

test('工作台外新建项目直接替换页面，返回列表不堆栈', async () => {
  const bridge = readFileSync(new URL('../../src/utils/appMenuBridge.js', import.meta.url), 'utf8')
  const pages = [{ route: 'pages/project-list/project-list' }]
  const uni = {
    $emit() { assert.fail('工作台外不应要求工作台保存') },
    reLaunch: options => pages.splice(0, pages.length, { route: options.url.slice(1) }),
  }
  const run = new Function('state', 'uni', 'COMMAND_EVENT', bridge.slice(bridge.indexOf('function navigateFromMenu('), bridge.indexOf('async function handleAction(')) + ';return runAppCommand')({ page: 'project-list' }, uni, 'menu')
  await run('newProject')
  assert.deepEqual(pages, [{ route: 'pages/newproject/index' }])
  const back = build(pages)
  back.fn()
  assert.deepEqual(back.calls.redirectTo, ['/pages/project-list/project-list'])
  assert.deepEqual(back.calls.navigateTo, [])
  assert.deepEqual(back.calls.navigateBack, [])
})

test('从助理的「负责的案件」进向导时，返回用 reLaunch 回到那个助理（工作台参与的跳转）', () => {
  const { fn, calls } = build([{ route: 'pages/newproject/index' }])

  fn.call({ assistantId: '7' })

  assert.deepEqual(calls.reLaunch, ['/pages/project-overview/project-overview?tab=assistant&assistantId=7'])
  assert.deepEqual(calls.redirectTo, [])
  assert.match(src, /this\.assistantId = \(query && query\.assistantId\) \|\| ''/)
  const overview = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.match(overview, /createMatter: \(id\) => this\.leaveWorkbench\('\/pages\/newproject\/index\?assistantId=' \+ encodeURIComponent\(id\)\)/)
})
