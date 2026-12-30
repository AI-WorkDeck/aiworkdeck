// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// An archive that is still being extracted dies with the local backend, so none of the three
// "restart to update" controls may restart until the backend says the extraction is over.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = (path) => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const settle = async () => { for (let i = 0; i < 20; i++) await Promise.resolve() }
const NOTICE = 'shell.updateWaitExtract'

// Evaluates a module with its imports replaced; anything not supplied is a no-op.
function evaluate(source, result, deps) {
  const names = [...source.matchAll(/^import\s+(.+?)\s+from\s.*$/gm)]
    .flatMap(([, spec]) => spec.replace(/[{}]/g, '').split(',').map((n) => n.trim().split(' as ').pop()).filter(Boolean))
  const body = source.replace(/^import .*$/gm, '').replace(/^export default/m, 'return').replace(/^export /gm, '')
  const all = { ...Object.fromEntries(names.map((n) => [n, () => {}])), ...deps }
  return new Function(...Object.keys(all), `${body}\n${result}`)(...Object.values(all))
}

function setup(answer) {
  const calls = { restarts: 0, asked: 0, toasts: [], modals: [], timers: new Map() }
  let id = 0
  const s = { calls, answer }
  s.host = { update: {
    restart: async () => { calls.restarts++; return { ok: true } },
    check: async () => ({ phase: 'ready', available: { version: '9.9.9' } }),
    status: async () => ({ phase: 'ready', available: { version: '9.9.9' } }),
    onEvent: () => () => {},
  } }
  s.uni = { showToast: (o) => calls.toasts.push(o.title), showModal: (o) => calls.modals.push(o), $emit() {} }
  s.hold = evaluate(read('utils/updateHold.js'), 'return { updateHold, checkUpdateHold, restartForUpdate }', {
    reactive: (o) => o,
    host: s.host,
    getArchiveExtraction: async () => { calls.asked++; return s.answer() },
    setTimeout: (fn) => { calls.timers.set(++id, fn); return id },
    clearTimeout: (n) => calls.timers.delete(n),
  })
  // Runs the pending re-check, as two seconds passing would.
  s.tick = async () => { const due = [...calls.timers.values()]; calls.timers.clear(); due.forEach((fn) => fn()); await settle() }
  return s
}
const RUNNING = () => ({ running: true })
const IDLE = () => ({ running: false })
const NO_ANSWER = {
  'the backend is down': () => { throw new Error('request:fail') },
  'an older backend answers 404': () => { throw Object.assign(new Error('Not Found'), { status: 404 }) },
  'an empty answer': () => null,
}

const controls = {
  indicator(s) {
    const source = read('components/DesktopUpdateIndicator.vue')
    const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
    const c = evaluate(script, '', { host: s.host, isDesktopHost: () => true, ...s.hold })
    const vm = { ...c.data(), $t: (k) => k, $refs: {}, _alive: true }
    for (const [n, m] of Object.entries(c.methods)) vm[n] = m.bind(vm)
    for (const [n, g] of Object.entries(c.computed)) Object.defineProperty(vm, n, { get: g.bind(vm) })
    vm.update = { phase: 'ready', available: { version: '9.9.9' } }
    return { click: () => vm.activate(), confirm: async () => {}, vm, watch: c.watch,
      notice: () => vm.expanded && vm.statusLabel }
  },
  settings(s) {
    const source = read('components/admin/AdminPane.vue')
    const method = source.match(/\n    ((?:async )?handleUpdateRestart\(\) \{\n[\s\S]*?\n    \}),/)[1]
    const vm = { $t: (k) => k, update: { available: { version: '9.9.9' } }, updateHold: s.hold.updateHold }
    const deps = { uni: s.uni, host: s.host, ...s.hold }
    vm.run = new Function(...Object.keys(deps), `return ({ ${method} }).handleUpdateRestart`)(...Object.values(deps))
    return { click: () => vm.run(), confirm: async () => { s.calls.modals.pop()?.success({ confirm: true }); await settle() },
      notice: () => vm.updateHold.extracting && NOTICE }
  },
  menu(s) {
    const run = evaluate(read('utils/appMenuBridge.js'), 'return runAppCommand', { host: s.host, uni: s.uni, t: (k) => k, ...s.hold })
    return { click: () => run('checkUpdate'), confirm: async () => { s.calls.modals.pop()?.success({ confirm: true }); await settle() },
      notice: () => s.calls.toasts.at(-1) }
  },
}

for (const [name, open] of Object.entries(controls)) {
  test(`${name}: no restart while an archive is being extracted, then it works again`, async () => {
    const s = setup(RUNNING)
    const control = open(s)
    await control.click(); await control.confirm()
    assert.equal(s.calls.restarts, 0)
    assert.equal(control.notice(), NOTICE)
    s.answer = IDLE
    await s.tick()
    assert.equal(s.hold.updateHold.extracting, false, 'released without another click')
    await control.click(); await control.confirm()
    assert.equal(s.calls.restarts, 1)
  })

  for (const [why, answer] of Object.entries(NO_ANSWER)) {
    test(`${name}: updating is not locked when ${why}`, async () => {
      const s = setup(answer)
      const control = open(s)
      await control.click(); await control.confirm()
      assert.equal(s.calls.restarts, 1)
      assert.equal(s.hold.updateHold.extracting, false)
    })
  }
}

for (const name of ['settings', 'menu']) {
  test(`${name}: an extraction that starts while the confirmation is open still holds the restart`, async () => {
    const s = setup(IDLE)
    const control = controls[name](s)
    await control.click()
    assert.equal(s.calls.modals.length, 1)
    s.answer = RUNNING
    await control.confirm()
    assert.equal(s.calls.restarts, 0)
    assert.equal(control.notice(), NOTICE)
  })
}

test('a held update keeps asking until the extraction ends or the backend stops answering', async () => {
  const s = setup(RUNNING)
  await s.hold.checkUpdateHold()
  await s.hold.checkUpdateHold()
  assert.equal(s.calls.timers.size, 1, 'repeated clicks share one re-check')
  await s.tick()
  assert.equal(s.hold.updateHold.extracting, true)
  s.answer = NO_ANSWER['the backend is down']
  await s.tick()
  assert.equal(s.hold.updateHold.extracting, false)
  assert.equal(s.calls.timers.size, 0, 'no polling once released')
})

test('indicator: the held button is disabled and its notice closes on release', async () => {
  const s = setup(RUNNING)
  const { vm, click, watch } = controls.indicator(s)
  await click()
  assert.equal(vm.held, true)
  assert.equal(vm.hint, NOTICE)
  assert.match(read('components/DesktopUpdateIndicator.vue'), /:disabled="restarting \|\| held"/)
  watch.held.call(vm, false)
  assert.equal(vm.expanded, false)
})

test('settings: the held button is disabled and says why', () => {
  const source = read('components/admin/AdminPane.vue')
  assert.match(source, /:disabled="updateHold\.extracting"\s+@tap="handleUpdateRestart"/)
  assert.match(source, /updateHold\.extracting \? \$t\('shell\.updateWaitExtract'\)/)
})
