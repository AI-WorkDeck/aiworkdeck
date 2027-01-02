// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// v-awd-modal (utils/modalEscape.js, dev-board#2154): hand-drawn host modals close on Escape
// (topmost only) and give focus back to their trigger.
// Run: npm run test:dialog

import { test, beforeEach } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const listeners = []
let awdDialogOpen = false
const body = { tag: 'body' }
globalThis.window = {
  addEventListener: (type, fn) => listeners.push(fn),
  removeEventListener: (type, fn) => { const i = listeners.indexOf(fn); if (i >= 0) listeners.splice(i, 1) },
}
globalThis.document = { activeElement: body, body, querySelector: (sel) => (sel === '.awd-dlg-mask' && awdDialogOpen ? {} : null) }
const { vAwdModal, _openModals } = await import('../../src/utils/modalEscape.js')

function button(name) {
  return { name, isConnected: true, focus() { document.activeElement = this } }
}
function open(onEscape, trigger) {
  document.activeElement = trigger || body
  const el = {}
  vAwdModal.mounted(el, { value: onEscape })
  return el
}
function close(el) { vAwdModal.beforeUnmount(el) }
function esc(extra = {}) {
  const e = { key: 'Escape', defaultPrevented: false, isComposing: false, keyCode: 27, prevented: 0, stopped: 0,
    preventDefault() { this.prevented++; this.defaultPrevented = true }, stopPropagation() { this.stopped++ }, ...extra }
  for (const fn of [...listeners]) fn(e)
  return e
}
const tick = () => new Promise((r) => setTimeout(r, 1))

beforeEach(() => { awdDialogOpen = false; document.activeElement = body })

test('Esc closes the only open modal and is consumed', () => {
  let closed = 0
  const el = open(() => closed++)
  const e = esc()
  assert.equal(closed, 1)
  assert.equal(e.prevented, 1)
  assert.equal(e.stopped, 1)
  close(el)
  assert.equal(_openModals(), 0)
  assert.equal(listeners.length, 0, 'listener removed once no modal is open')
})

test('only the topmost modal gets Esc', () => {
  const calls = []
  const a = open(() => calls.push('a'))
  const b = open(() => calls.push('b'))
  esc()
  assert.deepEqual(calls, ['b'])
  close(b)
  esc()
  assert.deepEqual(calls, ['b', 'a'])
  close(a)
})

test('a focus-only modal on top blocks Esc from closing the modal under it', () => {
  let closed = 0
  const a = open(() => closed++)
  const b = open(undefined)
  const e = esc()
  assert.equal(closed, 0)
  assert.equal(e.prevented, 0, 'left for the focus-only modal\'s own handler')
  close(b); close(a)
})

test('an AwdDialog on top handles Esc itself', () => {
  let closed = 0
  const a = open(() => closed++)
  awdDialogOpen = true
  esc()
  assert.equal(closed, 0)
  close(a)
})

test('Esc during IME composition or already handled is ignored', () => {
  let closed = 0
  const a = open(() => closed++)
  esc({ isComposing: true })
  esc({ keyCode: 229 })
  esc({ defaultPrevented: true })
  esc({ key: 'Enter' })
  assert.equal(closed, 0)
  close(a)
})

test('false means not a modal (inline mode): nothing registered', () => {
  const el = {}
  vAwdModal.mounted(el, { value: false })
  assert.equal(_openModals(), 0)
  vAwdModal.beforeUnmount(el)
})

test('focus goes back to the trigger when focus fell to body', async () => {
  const trigger = button('Get a pass')
  const el = open(() => {}, trigger)
  document.activeElement = body
  close(el)
  await tick()
  assert.equal(document.activeElement, trigger)
})

test('focus is left alone when something else took it, or the trigger is gone', async () => {
  const trigger = button('Get a pass')
  const other = button('next dialog')
  const el = open(() => {}, trigger)
  document.activeElement = other
  close(el)
  await tick()
  assert.equal(document.activeElement, other)

  const gone = { ...button('removed'), isConnected: false }
  const el2 = open(() => {}, gone)
  document.activeElement = body
  close(el2)
  await tick()
  assert.equal(document.activeElement, body)
})

test('closed by a click on its mask: the focus stays where the click was made; by Escape or its own button it goes back', async () => {
  const input = (type, target) => { for (const fn of [...listeners]) fn({ type, target, key: '' }) }
  for (const [press, back] of [[el => input('pointerdown', el), false], [() => input('pointerdown', {}), true], [() => esc(), true],
    [el => { input('pointerdown', el); input('keydown', {}) }, true]]) {
    const trigger = button('Tags'), el = open(() => {}, trigger)
    document.activeElement = body
    press(el); close(el)
    await tick()
    assert.equal(document.activeElement === trigger, back, String(press))
  }
})

test('updated() swaps the handler', () => {
  const calls = []
  const el = open(() => calls.push('old'))
  vAwdModal.updated(el, { value: () => calls.push('new') })
  esc()
  assert.deepEqual(calls, ['new'])
  close(el)
})

// Source guards ------------------------------------------------------------------------------
const src = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../src')
function vueFiles(dir) {
  return fs.readdirSync(dir, { recursive: true }).filter((f) => f.endsWith('.vue')).map((f) => path.join(dir, f))
}

test('every app that mounts a v-awd-modal component registers the directive (several modals mount in their own createApp)', () => {
  const usesDirective = (vuePath) => {
    const f = path.join(src, vuePath.replace(/^@\//, ''))
    return fs.existsSync(f) && fs.readFileSync(f, 'utf8').includes('v-awd-modal')
  }
  const jsFiles = fs.readdirSync(src, { recursive: true }).filter((f) => f.endsWith('.js')).map((f) => path.join(src, f))
  const missing = []
  for (const file of jsFiles) {
    const code = fs.readFileSync(file, 'utf8')
    if (!code.includes('createApp(')) continue
    // component name -> .vue path, from static and dynamic imports
    const comps = {}
    for (const m of code.matchAll(/import\s+(\w+)\s+from\s+'(@\/[^']+\.vue)'/g)) comps[m[1]] = m[2]
    for (const m of code.matchAll(/\{\s*default:\s*(\w+)\s*\}[\s\S]*?import\('(@\/[^']+\.vue)'\)/g)) comps[m[1]] = m[2]
    const mounts = [...code.matchAll(/createApp\((\w+)/g)].map((m) => m[1]).filter((c) => comps[c] && usesDirective(comps[c]))
    const registered = (code.match(/directive\('awd-modal', vAwdModal\)/g) || []).length
    if (mounts.length > registered) missing.push(`${path.relative(src, file)}: ${mounts.length} mounts, ${registered} registrations`)
  }
  assert.deepEqual(missing, [])
  assert.match(fs.readFileSync(path.join(src, 'main.js'), 'utf8'), /app\.directive\("awd-modal", vAwdModal\)/)
  // Business plugin bundles compile host components that use it (MeetingRecordingPanel in voice).
  assert.match(fs.readFileSync(path.join(src, '../plugin-app/main.js'), 'utf8'), /app\.directive\('awd-modal', vAwdModal\)/)
})

test('hand-drawn host modals carry v-awd-modal (Esc + focus return)', () => {
  const MODALS = [
    'components/PluginSubscribeDialog.vue', 'components/ProSubscribeDialog.vue', 'components/RechargeDialog.vue',
    'components/CloudAcceptDialog.vue', 'components/collab/CollabDialog.vue', 'components/collab/SubmitDraftGuide.vue',
    'components/CompareDocDialog.vue', 'components/FilePickerDialog.vue', 'components/InviteMemberDialog.vue',
    'components/OptionalComponentsDialog.vue', 'components/PermissionOnboardingModal.vue', 'components/MemoryBrowser.vue',
    'components/vault/VaultSaveDialog.vue', 'components/version/AdoptConflictDialog.vue', 'components/version/DraftList.vue',
    'components/version/MergeNeighborNotices.vue', 'components/version/WorkSessionBar.vue',
    'components/version/CommitHistoryTab.vue', 'components/MeetingRecordingPanel.vue',
    'components/ShareholderMeetingPanel.vue', 'components/VariablePanel.vue', 'pages/newproject/index.vue',
    'components/ChatInterface.vue', 'pages/project-overview/project-overview.vue', 'components/calendar/TaskDialog.vue',
    'components/FileTree.vue', 'components/version/VersionNodeDetail.vue', 'components/QuickLookDialog.vue',
    'components/QuickOpenPanel.vue', 'components/CommandPalette.vue', 'components/FeedbackWidget.vue',
    'components/SystemFontsPanel.vue', 'components/DocumentLinkPreview.vue', 'components/account/AccountLoginDialog.vue',
    'components/MobileBackupConsent.vue',
  ]
  const missing = MODALS.filter((f) => !fs.readFileSync(path.join(src, f), 'utf8').includes('v-awd-modal'))
  assert.deepEqual(missing, [])
})

test('calendar task dialog footer buttons are keyboard buttons, so the delete confirm can give focus back to Delete', () => {
  // A <view> without tabindex never takes focus on click; the AwdDialog then has nothing to return to.
  // The calendar plugin compiles its own copy (plugin-app/calendar), so both are checked.
  for (const f of ['components/calendar/TaskDialog.vue', '../plugin-app/calendar/TaskDialog.vue']) {
    const footer = fs.readFileSync(path.join(src, f), 'utf8').match(/<view class="td-footer">([\s\S]*?)\n      <\/view>/)[1]
    const buttons = [...footer.matchAll(/<view [^>]*class="td-btn [^>]*>/g)].map((m) => m[0])
    assert.ok(buttons.length >= 5, f)
    for (const b of buttons) assert.match(b, /tabindex="0" role="button" @keydown\.enter\.prevent="[^"]+" @keydown\.space\.prevent="[^"]+"/, `${f}: ${b}`)
  }
})
