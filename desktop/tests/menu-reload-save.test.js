// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const vm = require('node:vm')
function setup(packaged) {
  let template, timerId = 0
  const events = [], effects = [], handlers = {}, timers = new Map()
  const win = { isDestroyed: () => false, webContents: { mainFrame: {}, send: (_, data) => events.push(data), reload: () => effects.push('reload') } }
  const electron = { app: { isPackaged: packaged }, Menu: { buildFromTemplate: t => { template = t; return t }, setApplicationMenu() {} },
    ipcMain: { on: (ch, fn) => { handlers[ch] = fn } }, dialog: { showMessageBoxSync: () => { effects.push('confirm'); return 1 } } }
  const sandbox = { module: { exports: {} }, process, console,
    setTimeout: fn => { timers.set(++timerId, fn); return timerId }, clearTimeout: id => timers.delete(id),
    require: name => name === 'electron' ? electron : name === './app-language' ? { t: value => value.en, getAppLanguage: () => 'en-US', onAppLanguageChange() {} }
      : name === './zh-hant' ? { toTraditional: x => x } : name === './reload-guard' ? { isReloadLocked: () => packaged } : { showAboutWindow() {} },
  }
  vm.runInNewContext(fs.readFileSync(require.resolve('../main/app-menu.js'), 'utf8'), sandbox)
  sandbox.module.exports.initAppMenu(() => win, { destroyAllBrowserViews: () => effects.push('destroy') })
  const flatten = list => list.flatMap(x => [x, ...flatten(x.submenu || [])])
  const item = () => flatten(template).find(x => x.label === 'Reload')
  const state = workbench => handlers['checkba:menu-state']({ sender: win.webContents }, { menus: [], flags: { workbench } })
  const reply = (id, status) => handlers['checkba:menu-reload-reply']({ sender: win.webContents, senderFrame: win.webContents.mainFrame }, { id, status })
  return { events, effects, item, state, reply, timers, handlers, win }
}
for (const packaged of [true, false]) for (const saved of [true, false]) {
  test(`workbench reload waits for saving: packaged=${packaged}, saved=${saved}`, () => {
    const h = setup(packaged); h.state(true)
    const item = h.item()
    assert.equal(item.role, undefined)
    item.click(); item.click()
    assert.equal(h.events.length, 1)
    assert.deepEqual(h.effects, [])
    const id = Number(h.events[0].action.split(':')[1])
    h.reply(id, 'started')
    assert.equal(h.timers.size, 0, 'a slow save must never trigger the unresponsive-renderer fallback')
    h.reply(id, saved ? 'saved' : 'blocked')
    assert.deepEqual(h.effects, saved ? ['confirm', 'destroy', 'reload'] : [])
    h.reply(id, 'saved')
    assert.equal(h.effects.filter(x => x === 'reload').length, saved ? 1 : 0, 'late/duplicate replies must not reload')
  })
}
test('unresponsive workbench retains the explicit native recovery confirmation', () => {
  const h = setup(true); h.state(true); h.item().click()
  for (const fn of [...h.timers.values()]) fn()
  assert.deepEqual(h.effects, ['confirm', 'destroy', 'reload'])
})
test('only the owning main frame can release the reload save barrier', () => {
  const h = setup(true); h.state(true); h.item().click()
  const id = Number(h.events[0].action.split(':')[1])
  const reply = h.handlers['checkba:menu-reload-reply']
  reply({ sender: {}, senderFrame: h.win.webContents.mainFrame }, { id, status: 'saved' })
  reply({ sender: h.win.webContents, senderFrame: {} }, { id, status: 'saved' })
  h.reply(id + 1, 'saved')
  h.reply(id, 'unknown')
  assert.deepEqual(h.effects, [])
  assert.equal(h.timers.size, 1)
  h.reply(id, 'blocked')
  assert.equal(h.timers.size, 0)
})
for (const packaged of [true, false]) test('outside workbench reload is unchanged: ' + packaged, () => {
  const h = setup(packaged)
  if (packaged) { h.item().click(); assert.deepEqual(h.effects, ['confirm', 'destroy', 'reload']) }
  else assert.equal(h.item().role, 'reload')
})
