// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Patrol 1205-0150: 30 open tabs could only be closed one × at a time, and a plain mouse wheel did not
// scroll the tab strip. Tab right-click menu: Close / Close others / Close to the right / Close all,
// each through closeFile (unsaved documents still flush or ask first).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const SRC = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
function methods() {
  const body = SRC.replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export const fileOpenTabsMethods = \{/, 'return {')
  return new Function('getProjectFiles', 'activityTracker', 'GLYPHS', 'fileGlyph', 'uni', 'findChatFile', 'isCurrentDocSentinel', 'matchesActiveTab', body)(
    async () => ({ data: [] }), { track: () => {}, trackActivePage: () => {} }, {}, () => '', {}, () => null, () => false, () => false)
}
const tabs = () => ['a', 'b', 'c', 'd'].map(id => ({ id }))
function vm({ keep = [] } = {}) {
  const v = { ...methods(), leftFiles: tabs(), rightFiles: [{ id: 'r' }], closed: [] }
  // closeFile stub after the spread: a tab whose owner chose "keep editing" stays
  v.closeFile = async (id, pane) => {
    v.closed.push(id)
    if (keep.includes(id)) return
    const list = pane === 'right' ? v.rightFiles : v.leftFiles
    list.splice(list.findIndex(f => f.id === id), 1)
  }
  return v
}
const ids = list => list.map(f => f.id)

test('close / others / right / all on the left pane', async () => {
  let v = vm(); await v.closeTabsBulk('left', 'b', 'close'); assert.deepEqual(ids(v.leftFiles), ['a', 'c', 'd'])
  v = vm(); await v.closeTabsBulk('left', 'b', 'others'); assert.deepEqual(ids(v.leftFiles), ['b'])
  v = vm(); await v.closeTabsBulk('left', 'b', 'right'); assert.deepEqual(ids(v.leftFiles), ['a', 'b'])
  v = vm(); await v.closeTabsBulk('left', 'b', 'all'); assert.deepEqual(ids(v.leftFiles), [])
  assert.deepEqual(ids(v.rightFiles), ['r'], 'the other pane is untouched')
})

test('every tab goes through closeFile; one kept by its unsaved prompt stays, the rest close', async () => {
  const v = vm({ keep: ['c'] })
  await v.closeTabsBulk('left', 'a', 'all')
  assert.deepEqual(v.closed, ['a', 'b', 'c', 'd'])
  assert.deepEqual(ids(v.leftFiles), ['c'])
})

test('the menu targets the right-clicked tab and pane', async () => {
  const v = vm(); let opened = null
  v.$refs = { tabContextMenu: { open: arg => { opened = arg } } }
  v.onTabContextMenu({ clientX: 40, clientY: 12 }, { id: 'c' }, 'left')
  assert.deepEqual(opened, { x: 40, y: 12, count: 4, index: 2 })
  await v.onTabContextSelect('right')
  assert.deepEqual(ids(v.leftFiles), ['a', 'b', 'c'])
})

test('a plain vertical wheel scrolls the tab strip sideways; Shift and trackpad sideways are left to the browser', () => {
  const v = vm()
  const scroller = { scrollWidth: 4953, clientWidth: 673, scrollLeft: 100 }
  let prevented = 0
  scroller.style = { overflowX: 'auto' }
  const overflowsButDoesNotScroll = { scrollWidth: 4953, clientWidth: 673, scrollLeft: 0, style: { overflowX: 'visible' } }
  const ev = (extra) => ({ deltaY: 120, deltaX: 0, currentTarget: { querySelectorAll: () => [{ scrollWidth: 10, clientWidth: 10, style: {} }, overflowsButDoesNotScroll, scroller] }, preventDefault: () => { prevented++ }, ...extra })
  v.onTabsWheel(ev()); assert.equal(scroller.scrollLeft, 220); assert.equal(prevented, 1)
  assert.equal(overflowsButDoesNotScroll.scrollLeft, 0, 'the overflowing tabs-list is not the scroller')
  v.onTabsWheel(ev({ shiftKey: true })); assert.equal(scroller.scrollLeft, 220)
  v.onTabsWheel(ev({ deltaX: 200 })); assert.equal(scroller.scrollLeft, 220)
})

test('re-activating the already active tab still scrolls it back into view (the watcher only fires on a change)', () => {
  const v = vm(); const calls = []
  Object.assign(v, { activeFileIdLeft: 'b', activeFileIdRight: null, focusPane() {}, leftPaneKey: 'files', lastActiveIdsByMode: { left: {}, right: {} }, saveActiveIdsByMode() {},
    isBrowserTab: () => false, project: null, ensureActiveTabVisible: pane => calls.push(pane) })
  v.activateTab({ id: 'b' }, 'left')
  assert.deepEqual(calls, ['left'])
  v.activateTab({ id: 'c' }, 'left')
  assert.deepEqual(calls, ['left'], 'a real change is left to the activeFileId watcher')
})

test('isTabFullyVisible measures against the element that really scrolls, not the overflowing tabs-list', () => {
  const v = vm()
  const box = (left, right) => ({ left, right })
  const scroller = { tagName: 'DIV', scrollWidth: 973, clientWidth: 741, style: { overflowX: 'auto' }, getBoundingClientRect: () => box(317, 1058) }
  const list = { tagName: 'UNI-VIEW', scrollWidth: 973, clientWidth: 741, style: { overflowX: 'visible' }, parentElement: scroller, getBoundingClientRect: () => box(85, 826) }
  const tab = { parentElement: list, getBoundingClientRect: () => box(85, 242) }
  globalThis.document = { getElementById: () => tab }
  try { assert.equal(v.isTabFullyVisible('tab-left-1'), false, 'scrolled 232px left: the first tab is out of view') }
  finally { delete globalThis.document }
})
