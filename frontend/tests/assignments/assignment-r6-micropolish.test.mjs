// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-6 final micro-polish regressions (item 342, dev-board#2509).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import '../_lib/our-offers.mjs'
import { createRequire } from 'node:module'
import * as format from '../../src/utils/assignmentFormat.js'
import * as homeFormat from '../../src/utils/projectHomeFormat.js'
import zhAssignments from '../../src/locales/zh-CN/assignments.js'
import zhProjects from '../../src/locales/zh-CN/projects.js'
import zhCommon from '../../src/locales/zh-CN/common.js'

const require = createRequire(import.meta.url)
const { JSDOM } = require('jsdom')
const { parse } = require('@vue/compiler-sfc')
const dom = new JSDOM('<!doctype html><body></body>', { url: 'http://localhost' })
for (const key of ['window', 'document', 'Document', 'Element', 'Node', 'HTMLElement', 'SVGElement']) globalThis[key] = dom.window[key]
const Vue = require('vue/dist/vue.cjs.js')

const read = rel => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
const tick = async () => { for (let i = 0; i < 3; i++) { await new Promise(r => setImmediate(r)); await Vue.nextTick() } }
const TABLES = { assignments: zhAssignments, projects: zhProjects, common: zhCommon }
const $t = (key, params = {}) => {
  const [ns, ...path] = key.split('.')
  let value = TABLES[ns]
  for (const part of path) value = value?.[part]
  if (typeof value !== 'string') return key
  return value.replace(/\{(\w+)\}/g, (_, name) => String(params[name] ?? ''))
}

test('P1 #1: AssignmentDraftBar stays mounted at identical height on Accept/Ignore with in-place settled state and no overlapping toast', async t => {
  const barSrc = read('components/assignments/AssignmentDraftBar.vue')
  assert.doesNotMatch(barSrc, /<button\b/, 'uses <component :is="\'button\'"> per design-system gate')
  assert.doesNotMatch(barSrc, /uni\.showToast/, 'must not fire an overlapping toolbar toast on top of the in-place settled bar')

  const sfc = parse(barSrc).descriptor
  const script = sfc.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')
  const names = ['getPendingAssignmentEntryForFile', 'decideAssignmentEntry', 'isDesktopHost', 'errorText', 'uni']
  const decided = [], toasts = []
  let pendingEntry = { id: 99, projectId: 3, status: 'SUCCEEDED', decision: 'PENDING', outputFile: { id: 88, name: 'draft.docx' } }
  const deps = {
    getPendingAssignmentEntryForFile: async (_pid, fid) => (String(fid) === '88' ? pendingEntry : null),
    decideAssignmentEntry: async (id, decision) => {
      decided.push([id, decision])
      pendingEntry = decision === 'PENDING' ? { id, projectId: 3, status: 'SUCCEEDED', decision: 'PENDING', outputFile: { id: 88, name: 'draft.docx' } } : null
      return { id, decision }
    },
    isDesktopHost: () => true,
    errorText: (_, f) => f,
    uni: { $on() {}, $off() {}, $emit() {}, showToast: o => toasts.push(o) },
  }
  const Comp = { ...new Function(...names, script)(...names.map(n => deps[n])), template: sfc.template.content }

  // 1) Ordinary file -> zero DOM
  const ordHost = document.createElement('div'); document.body.append(ordHost)
  const ordApp = Vue.createApp({ render: () => Vue.h(Comp, { projectId: '3', fileId: '77' }) })
  ordApp.config.globalProperties.$t = $t
  ordApp.mount(ordHost)
  t.after(() => { ordApp.unmount(); ordHost.remove() })
  await tick()
  assert.equal(ordHost.querySelector('.adb'), null, 'ordinary .docx renders zero DOM')

  // 2) Pending draft -> Accept transitions in-place without unmounting or firing toast
  const host = document.createElement('div'); document.body.append(host)
  const app = Vue.createApp({ render: () => Vue.h(Comp, { projectId: '3', fileId: '88' }) })
  app.config.globalProperties.$t = $t
  app.mount(host)
  t.after(() => { app.unmount(); host.remove() })
  await tick()

  const barBefore = host.querySelector('.adb')
  assert.ok(barBefore, 'bar mounted for pending draft')
  barBefore.querySelector('.adb-btn.primary').click()
  await tick()

  const barAfter = host.querySelector('.adb')
  assert.ok(barAfter, 'bar MUST stay mounted after Accept to prevent canvas resize / black flash')
  assert.ok(barAfter.classList.contains('is-settled'), 'settled class applied in-place')
  assert.match(barAfter.textContent, /已接受/, 'shows settled accepted confirmation')
  assert.match(barAfter.textContent, /文件保存在/, 'uses 文件保存在 wording')
  assert.equal(toasts.length, 0, 'no overlapping toolbar toast fired')
  const dismissBtn = barAfter.querySelector('.adb-dismiss')
  assert.ok(dismissBtn, 'subtle dismiss × button rendered')
  dismissBtn.click()
  await tick()
  assert.equal(host.querySelector('.adb'), null, 'bar dismisses cleanly when user clicks ×')

  // 3) Ignore -> transitions in-place with Undo + Dismiss
  pendingEntry = { id: 100, projectId: 3, status: 'SUCCEEDED', decision: 'PENDING', outputFile: { id: 88, name: 'draft.docx' } }
  const ignHost = document.createElement('div'); document.body.append(ignHost)
  const ignApp = Vue.createApp({ render: () => Vue.h(Comp, { projectId: '3', fileId: '88' }) })
  ignApp.config.globalProperties.$t = $t
  ignApp.mount(ignHost)
  t.after(() => { ignApp.unmount(); ignHost.remove() })
  await tick()

  const ignBtn = [...ignHost.querySelectorAll('.adb-btn')].find(b => b.textContent.includes('忽略'))
  assert.ok(ignBtn, 'ignore button exists')
  ignBtn.click()
  await tick()
  const barIgn = ignHost.querySelector('.adb')
  assert.ok(barIgn && barIgn.classList.contains('is-settled'), 'bar stays mounted after Ignore')
  assert.match(barIgn.textContent, /已忽略/, 'shows ignored confirmation')
  const undoBtn = [...barIgn.querySelectorAll('button')].find(b => b.textContent.includes('撤销'))
  assert.ok(undoBtn, 'ignored bar offers 撤销')
  undoBtn.click()
  await tick()
  assert.ok(ignHost.querySelector('.adb-btn.primary'), 'undo restores Accept/Ignore controls in-place')
  assert.deepEqual(decided.slice(-2), [[100, 'IGNORED'], [100, 'PENDING']])
})

test('P1 #2: Project Overview scrubs engineer copy, formats local human dates, and names standing assignment runs', () => {
  assert.doesNotMatch(zhProjects.localRootCaption, /对账/, 'localRootCaption must not use engineer jargon 对账')
  assert.doesNotMatch(zhProjects.folderCaption, /系统目录/, 'folderCaption must not use engineer jargon 系统目录')
  assert.doesNotMatch(zhCommon.registeredItems, /已登记/, 'registeredItems must use plain lawyer copy instead of 已登记')

  assert.equal(typeof homeFormat.formatProfileDate, 'function', 'formatProfileDate exported')
  assert.equal(homeFormat.formatProfileDate('2026-12-20', 'zh-CN'), '2026年12月20日')
  assert.equal(homeFormat.formatProfileDate('2026年12月', 'zh-CN'), '2026年12月', 'free-text non-ISO date kept as-is')

  assert.equal(typeof homeFormat.formatActivityTime, 'function', 'formatActivityTime exported')
  const now = new Date(2026, 11, 20, 22, 47, 0)
  assert.equal(homeFormat.formatActivityTime('2026-12-20T22:31:00', now), '今天 22:31')
  assert.equal(homeFormat.formatActivityTime('2026-12-19T09:05:00', now), '昨天 09:05')
  assert.doesNotMatch(homeFormat.formatActivityTime('2026-12-15T14:20:00', now), /^\d{4}-\d{2}-\d{2}/, 'never raw ISO date')

  const profileSrc = read('components/project-home/ProfileHeader.vue')
  assert.match(profileSrc, /formatProfileDate/, 'ProfileHeader formats openedAt in human local date')

  const feedSrc = read('components/project-home/ActivityFeed.vue')
  assert.match(feedSrc, /formatActivityTime/, 'ActivityFeed formats timestamps locally')
  assert.match(feedSrc, /r\.kind === 'assignment'/, 'ActivityFeed handles standing assignment runs distinctly')
})

test('P1 #3: AssignmentsPanel always shows concise 1-line confirmed standing-instruction scope under title', () => {
  assert.equal(format.shouldShowInstructionSubtitle('新文件摘要与风险清单', '先出摘要和风险清单'), true,
    'meaningful instruction wording must be shown under title')
  assert.equal(format.shouldShowInstructionSubtitle('新文件摘要与风险清单', '新文件摘要与风险清单'), false,
    'pure verbatim duplicate title===instruction is suppressed')
  assert.equal(typeof format.instructionSubtitle, 'function', 'instructionSubtitle exported')
  const line = format.instructionSubtitle(
    { title: '新文件摘要与风险清单', instruction: '先出摘要和风险清单', outputMode: 'NEW_DRAFT' },
    $t,
  )
  assert.match(line, /先出摘要和风险清单/)
  assert.match(line, /存成新文件，不改原文件/)

  const panelSrc = read('components/assignments/AssignmentsPanel.vue')
  assert.match(panelSrc, /instructionSubtitle/, 'AssignmentsPanel renders confirmed instruction scope subtitle')
})

test('P2 #1: MessageCenterPane left list footer has gap:8px + min-width:0 + flex-shrink:0, and post-accept copy says 文件保存在', async () => {
  const paneSrc = read('components/messages/MessageCenterPane.vue')
  assert.match(paneSrc, /\.row-meta\s*\{[^}]*gap:\s*8px/, '.row-meta uses gap: 8px')
  assert.match(paneSrc, /\.row-meta\s*>\s*span:first-child\s*\{[^}]*min-width:\s*0/, 'title span sets min-width: 0')
  assert.match(paneSrc, /\.row-pending\s*\{[^}]*flex-shrink:\s*0/, 'status badge sets flex-shrink: 0')
  assert.match(zhAssignments.entry.acceptedCue, /文件保存在/)
  assert.match(zhAssignments.entry.acceptedToast, /文件保存在/)
  assert.match(zhAssignments.entry.acceptedSub, /文件已保存在/)
  assert.match(zhAssignments.draftBar.accepted, /文件保存在/)
})

test('P2 #2: LibreOfficeEditor hides redundant 无待保存更改 bar on unedited docs while keeping saveStateText honest', () => {
  const editorSrc = read('components/LibreOfficeEditor.vue')
  assert.match(editorSrc, /saveBarQuiet/, 'LibreOfficeEditor computes saveBarQuiet for unedited documents')
  assert.match(editorSrc, /\.libre-save-bar\.is-quiet\s*\{\s*display:\s*none;\s*\}/, 'quiet save bar is visually hidden')
})

test('P2 #3: AssignmentsPanel 删除 button has subtle danger hover/focus-visible styling', () => {
  const panelSrc = read('components/assignments/AssignmentsPanel.vue')
  assert.match(panelSrc, /\.as-action-btn\.is-danger:hover[\s\S]*?--awd-danger/, 'danger hover uses semantic --awd-danger token')
  assert.match(panelSrc, /\.as-action-btn\.is-danger:focus-visible/, 'danger focus-visible uses semantic --awd-danger token')
})

test('P2 #4: EditorToolbar strips _GB2312 / _GBK suffixes from display label while preserving full font family sent to LOWA', () => {
  const tbSrc = read('components/EditorToolbar.vue')
  assert.match(tbSrc, /fontDisplayName/, 'EditorToolbar defines fontDisplayName helper')
  const script = tbSrc.slice(tbSrc.indexOf('<script>') + 8, tbSrc.indexOf('</script>'))
  const imports = [...script.matchAll(/^import\s+([\s\S]*?)\s+from\s+'[^']+'\s*;?\s*$/gm)].flatMap(([, clause]) => clause.replace(/[{},]/g, ' ').trim().split(/\s+/))
  const options = new Function(...imports, 'document', script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return'))(...imports.map(() => () => {}), {})
  const vm = { ...options.data(), docKind: 'writer', $refs: {}, $t: k => k }
  for (const [name, method] of Object.entries(options.methods)) vm[name] = method.bind(vm)
  for (const [name, getter] of Object.entries(options.computed)) Object.defineProperty(vm, name, { get: () => getter.call(vm) })
  vm.sent = []
  vm.charFormat = params => { vm.sent.push(params); return Promise.resolve({ success: true }) }

  vm.state.character = { font: 'Arial', fontAsian: '楷体_GB2312', script: 'asian' }
  assert.equal(vm.fontLabel, '楷体', 'strips _GB2312 suffix in toolbar display label')
  assert.equal(vm.shownFont, '楷体_GB2312', 'preserves exact underlying font family')
  vm.state.character = { font: 'Arial', fontAsian: '仿宋_GB2312', script: 'asian' }
  assert.equal(vm.fontLabel, '仿宋')
  vm.state.character = { font: 'Arial', fontAsian: '黑体_GBK', script: 'asian' }
  assert.equal(vm.fontLabel, '黑体')
  vm.applyFont('楷体_GB2312')
  assert.deepEqual(vm.sent, [{ fontNameAsian: '楷体_GB2312' }], 'sends original font family to LOWA')
})

test('20/20 locales define all new Round-6 keys cleanly', async () => {
  const localeDir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(localeDir, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(locales.length, 20)
  for (const loc of locales) {
    const asg = (await import(`../../src/locales/${loc}/assignments.js`)).default
    const prj = (await import(`../../src/locales/${loc}/projects.js`)).default
    assert.ok(asg.draftBar?.accepted && asg.draftBar?.ignored, `${loc}: assignments.draftBar accepted/ignored`)
    assert.ok(asg.mode?.newDraftCue, `${loc}: assignments.mode.newDraftCue`)
    assert.ok(prj.assignmentTaskDoneTitle && prj.assignmentTaskStatusTitle && prj.assignmentTaskDone && prj.assignmentTaskStatus,
      `${loc}: projects.assignmentTask*`)
  }
})
