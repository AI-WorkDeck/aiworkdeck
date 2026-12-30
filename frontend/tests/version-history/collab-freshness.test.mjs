// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// C5 (lane C S2): for up to 2 minutes after a colleague submitted, the chip still said
// 「和大家的稿一致」 because the networked check runs every 120 s. The chip may only say 一致 within
// 15 s of an online check; it re-checks on window focus, on opening a file, and on the first click
// into a document.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { collabAgeText, COLLAB_FRESH_MS } from '../../src/utils/collabWording.js'
import { withoutOwner } from '../../src/utils/projectHandover.js'

const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
function body(name) {
  const start = page.search(new RegExp('^    (?:async )?' + name + '\\(', 'm'))
  assert.ok(start >= 0, name)
  const end = page.indexOf('\n    },', start)
  return page.slice(start, end + 7).trim().replace(/,$/, '')
}
const fn = (name, deps = {}) => vm.runInNewContext(`({${body(name)}}).${name}`, deps)
const t = (k, p) => k + (p ? JSON.stringify(p) : '')

function chip(o) {
  const v = { documentMergeState: {}, adoptConflictPending: false, versionWorkStatus: {}, collabCloud: { linked: true },
    collabChecking: false, collabCheckedAt: 0, collabNow: 100000, $t: t, ...o }
  Object.defineProperty(v, 'collabFresh', { get: () => fn('collabFresh', { COLLAB_FRESH_MS }).call(v) })
  return fn('collabStateText', { remoteAheadText: () => 'ahead', collabAgeText, withoutOwner }).call(v)
}

test('C5: 一致 only within 15 s of an online check; otherwise checking / not checked / as-of age', () => {
  assert.equal(COLLAB_FRESH_MS, 15000)
  assert.equal(chip({ collabCheckedAt: 100000 - 5000 }), 'workbench.collabInSync')
  assert.equal(chip({ collabCheckedAt: 100000 - 90000 }), 'workbench.collabInSyncAsOf{"age":"workbench.collabAgeMinutes{\\"n\\":1}"}')
  // C30: a slow re-check keeps the last known state (with its age) and says it is checking, instead of
  // replacing it with 「正在与团队核对…」 for minutes on a saturated link
  assert.equal(chip({ collabCheckedAt: 100000 - 90000, collabChecking: true }),
    'workbench.collabInSyncAsOf{"age":"workbench.collabAgeMinutes{\\"n\\":1}"} · workbench.collabChecking')
  assert.equal(chip({ collabCheckedAt: 0, collabChecking: true }), 'workbench.collabChecking', 'nothing known yet: checking')
  assert.equal(chip({ collabCheckedAt: 0 }), 'workbench.collabNotChecked')
  assert.equal(chip({ collabCheckedAt: 100000 - 90000, collabCloud: { linked: true, remoteAhead: true } }), 'ahead', 'a known newer draft is still said')
})

test('C5: recheck goes online only when stale, linked, active and not already checking', () => {
  const recheck = fn('recheckCollabIfStale', { Date: { now: () => 100000 } })
  const run = (o) => { let online = 0; const v = { _collabDisposed: false, isActiveOverviewInstance: () => true, collabCloud: { linked: true }, collabLinked: true,
    collabChecking: false, collabCheckedAt: 0, collabNow: 0, fetchCollabState: (a) => { if (a && a.online) online++ }, ...o }
    Object.defineProperty(v, 'collabFresh', { get: () => !!v.collabCheckedAt && v.collabNow - v.collabCheckedAt <= 15000 })
    recheck.call(v); return online }
  assert.equal(run({ collabCheckedAt: 100000 - 60000 }), 1, 'stale → check now')
  assert.equal(run({ collabCheckedAt: 100000 - 3000 }), 0, 'fresh → no network')
  assert.equal(run({ collabCheckedAt: 1, collabChecking: true }), 0, 'already checking')
  assert.equal(run({ collabCheckedAt: 1, collabCloud: { linked: false }, collabLinked: false }), 0, 'not in the case library')
  assert.equal(run({ collabCheckedAt: 1, isActiveOverviewInstance: () => false }), 0, 'background page instance')
})

test('C5: triggers are wired — focus, file switch, first click into a document', () => {
  assert.match(page, /window\.addEventListener\('focus', this\._collabOnFocus\)/)
  assert.match(page, /uni\.\$on\('awd:doc-interaction', this\._collabOnDocInteraction\)/)
  assert.match(page, /activeFileIdLeft\(\) \{[^}]*this\.recheckCollabIfStale\(\) \}/)
  assert.match(page, /activeFileIdRight\(\) \{[^}]*this\.recheckCollabIfStale\(\) \}/)
  const editor = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
  assert.match(editor, /uni\.\$emit\('awd:doc-interaction', \{ fileId: this\.file && this\.file\.id \}\)/)
  assert.match(page, /if \(online\) \{ this\.collabCheckedAt = Date\.now\(\)/)
})

test('C5: age text', () => {
  assert.equal(collabAgeText(t, 4000), 'workbench.collabAgeSeconds{"n":4}')
  assert.equal(collabAgeText(t, 125000), 'workbench.collabAgeMinutes{"n":2}')
  assert.equal(collabAgeText(t, 2 * 3600000), 'workbench.collabAgeHours{"n":2}')
})

// C30 (lane C C29 run, POLISH C30): after a successful 交稿 on a saturated link the header sat on
// 「正在与团队核对…」 for ~2 min. The push itself proves local == library: it counts as a fresh check.
test('C30: a successful 交稿 counts as a fresh check', async () => {
  const handler = fn('onCollabChanged', { Date: { now: () => 500000 }, Promise })
  const v = { _collabStateLifecycle: 0, collabCheckedAt: 1000, collabNow: 1000, collabLinked: false,
    fetchCollabState: async () => {}, startCollabPolling() {}, checkAdoptConflict() {} }
  handler.call(v, { submitted: true })
  assert.equal(v.collabCheckedAt, 500000)
  assert.equal(v.collabNow, 500000)
  const w = { ...v, collabCheckedAt: 1000, collabNow: 1000 }
  handler.call(w)
  assert.equal(w.collabCheckedAt, 1000, 'other changes do not pretend a check happened')
})

test('C30: every 交稿 entry point reports a landed submit', () => {
  for (const f of ['components/collab/CollabDialog.vue', 'components/collab/SubmitDraftGuide.vue', 'components/version/CommitHistoryTab.vue']) {
    const src = readFileSync(new URL('../../src/' + f, import.meta.url), 'utf8')
    assert.match(src, /\$emit\('changed', \{ submitted: true \}\)|\$emit\('changed', d\.status === 'UPLOADED' \? \{ submitted: true \} : undefined\)/, f)
  }
})

test('C5 retest: a shared case re-checks every 30 s while visible, one check at a time', () => {
  const ms = Number(/\}, (\d+)\) \/\/ C5: was 120000/.exec(body('startCollabPolling'))?.[1])
  assert.ok(ms > 0 && ms <= 30000, 'poll interval ' + ms)
  let tick = null
  const calls = []
  const v = { _collabDisposed: false, _collabPollTimer: null, collabCloud: { linked: true }, collabLinked: true, collabChecking: false,
    isActiveOverviewInstance: () => true, fetchCollabState: (o) => calls.push(o), startCollabFreshness: () => {} }
  fn('startCollabPolling', { setInterval: (f, d) => { tick = f; assert.equal(d, ms); return 1 }, document: { hidden: false } }).call(v)
  tick(); assert.equal(calls.length, 1)
  v.collabChecking = true; tick(); assert.equal(calls.length, 1, 'no second check while one is running')
  v.collabChecking = false; tick(); assert.equal(calls.length, 2)
})

test('C5 retest (CEO): the poll pauses when hidden or inactive and backs off while the library is unreachable', () => {
  let tick = null, hidden = false
  const calls = []
  const v = { _collabDisposed: false, _collabPollTimer: null, collabCloud: { linked: true }, collabLinked: true, collabChecking: false, active: true,
    isActiveOverviewInstance() { return this.active }, fetchCollabState: (o) => calls.push(o), startCollabFreshness: () => {} }
  const doc = { get hidden() { return hidden } }
  fn('startCollabPolling', { setInterval: (f) => { tick = f; return 1 }, document: doc }).call(v)
  hidden = true; tick(); hidden = false; v.active = false; tick(); v.active = true
  assert.equal(calls.length, 0, 'hidden window or inactive page: no network')
  tick(); assert.equal(calls.length, 1)
  v._collabPollFailures = 4                      // four failed checks in a row -> every 8th tick (4 min)
  for (let i = 0; i < 7; i++) tick()
  assert.equal(calls.length, 1)
  tick(); assert.equal(calls.length, 2)
  v._collabPollFailures = 20; v._collabPollSkipped = 0
  for (let i = 0; i < 31; i++) tick()
  assert.equal(calls.length, 2, 'capped at every 32nd tick (16 min)')
  tick(); assert.equal(calls.length, 3)
  v._collabPollFailures = 0; tick(); assert.equal(calls.length, 4, 'a success resets the back-off')
})

// C37 (D2 audit 11-29, shipped in 0.91.2): after the first 交稿 the header sat on 「正在与团队核对…」 for 7+ min
// and never checked again. A cached read that started while an online check was running changed the sequence
// number, so the online check's finally never cleared collabChecking, and the 30 s poll and the focus re-check
// both skip while it is set. The flag belongs to the online check that set it.
function collabHarness() {
  const pending = []
  const deps = {
    checkCloud: () => new Promise((resolve) => pending.push(resolve)),
    getCloudStatus: async () => ({ data: { linked: true } }),
    getSessionId: () => 's1', getCloudAccountGeneration: () => 1, Date, console,
  }
  const v = { _collabDisposed: false, projectInfoLoaded: true, hasNamedProject: true, projectId: 7, collabChecking: false,
    collabCloud: null, $refs: {}, _membersMissingCloud: false }
  v.fetchCollabState = fn('fetchCollabState', deps)
  v.stopCollabPolling = fn('stopCollabPolling')
  return { v, pending }
}

test('C37: a cached read during an online check does not leave the header stuck on checking', async () => {
  const { v, pending } = collabHarness()
  const online = v.fetchCollabState({ online: true })
  assert.equal(v.collabChecking, true)
  await v.fetchCollabState()                     // e.g. onVersionPanelStatusChanged after 交稿
  pending[0]({ data: { linked: true } })
  await online
  assert.equal(v.collabChecking, false, 'the online check that set the flag clears it')
  assert.ok(v.collabCheckedAt > 0, 'the network observation still counts')
})

test('C37: an online check cut short by a stop does not leave the flag set for the next start', async () => {
  const { v, pending } = collabHarness()
  const online = v.fetchCollabState({ online: true })
  v.stopCollabPolling()                          // page hidden / project switched mid-check
  pending[0]({ data: { linked: true } })
  await online
  assert.equal(v.collabChecking, false)
})

test('C37: an older online check finishing late does not clear a newer one', async () => {
  const { v, pending } = collabHarness()
  const first = v.fetchCollabState({ online: true })
  const second = v.fetchCollabState({ online: true })
  pending[0]({ data: { linked: true } })
  await first
  assert.equal(v.collabChecking, true, 'the newer check is still running')
  pending[1]({ data: { linked: true } })
  await second
  assert.equal(v.collabChecking, false)
})

// C48 (lane C retest 0.91.2): 「这份案卷的客户（N）」 stayed 0 after a client joined until a reload. The status carries
// membersVersion (a fingerprint of the library's member list from the members read the backend already makes); the page
// re-reads the member list only when it changes, so the 30 s check costs no extra request.
test('C48: a changed member list on the team check re-reads members once; an unchanged one does not', async () => {
  let version = 'v1'
  const deps = {
    checkCloud: async () => ({ data: { linked: true, membersVersion: version } }),
    getCloudStatus: async () => ({ data: { linked: true, membersVersion: version } }),
    getSessionId: () => 's1', getCloudAccountGeneration: () => 1, Date, console,
  }
  let reloads = 0
  const v = { _collabDisposed: false, projectInfoLoaded: true, hasNamedProject: true, projectId: 7, collabChecking: false,
    collabCloud: null, $refs: {}, _membersMissingCloud: false, loadProjectMembers() { reloads++ } }
  v.fetchCollabState = fn('fetchCollabState', deps)
  await v.fetchCollabState({ online: true })
  assert.equal(reloads, 0, 'first observation: the list loaded with the page is current')
  await v.fetchCollabState({ online: true })
  await v.fetchCollabState()
  assert.equal(reloads, 0, 'unchanged: no extra request')
  version = 'v2'                                   // a client joined through the portal
  await v.fetchCollabState({ online: true })
  assert.equal(reloads, 1, 'changed: the member list is re-read, so the client count follows')
  await v.fetchCollabState()
  assert.equal(reloads, 1)
})

// C52 (D2 audit 2, 11-30): after the case library came back, the header said 「暂时连不上案件库」 for 50–70 s.
// The failure back-off (30 s, 1, 2, 4 … 16 min) is there for an app left open and unattended while the server is
// down; while the lawyer is actually in front of the window (focused, recent input) it re-checks every 30 s, so a
// reconnect shows within one interval. The OS 'online' event already re-checks at once.
test('C52: no back-off while the window is focused and the lawyer is active; unattended keeps backing off', () => {
  let tick = null, focused = true
  const calls = []
  const now = { t: 10 * 60 * 1000 }
  const v = { _collabDisposed: false, _collabPollTimer: null, collabCloud: { linked: true }, collabLinked: true, collabChecking: false,
    isActiveOverviewInstance: () => true, fetchCollabState: (o) => calls.push(o), startCollabFreshness: () => {} }
  const doc = { hidden: false, hasFocus: () => focused }
  fn('startCollabPolling', { setInterval: (f) => { tick = f; return 1 }, document: doc, Date: { now: () => now.t } }).call(v)
  v._collabPollFailures = 5                        // a long outage: normally every 16th tick (8 min)
  v._collabLastActive = now.t - 60 * 1000          // the lawyer clicked a minute ago
  for (let i = 0; i < 3; i++) tick()
  assert.equal(calls.length, 3, 'focused and active: every 30 s tick re-checks')
  v._collabLastActive = now.t - 11 * 60 * 1000     // no input for 11 min: treated as unattended
  calls.length = 0; v._collabPollSkipped = 0
  for (let i = 0; i < 15; i++) tick()
  assert.equal(calls.length, 0, 'unattended: the back-off holds')
  focused = false; v._collabLastActive = now.t
  for (let i = 0; i < 15; i++) tick()
  assert.equal(calls.length, 1, 'not focused: the back-off holds (16th tick)')
})

test('C52: input anywhere in the window marks the lawyer active for the poll', () => {
  const src = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.match(src, /addEventListener\('pointerdown', this\._collabOnActivity/)
  assert.match(src, /addEventListener\('keydown', this\._collabOnActivity/)
  assert.match(src, /removeEventListener\('pointerdown', this\._collabOnActivity/)
})

// C52 follow-up: lawyers mostly type in the editor, whose input never reaches the host window's key events, and
// 'awd:doc-interaction' fires only once per opened file. The editor also reports ongoing activity (throttled), and
// the page counts it as the lawyer being at the window, without a network re-check.
test('C52: ongoing editor activity counts as the lawyer being at the window', () => {
  const handlers = {}
  const uni = { $on: (e, f) => { handlers[e] = f }, $off: () => {} }
  const now = { t: 1_000_000 }
  const v = { _collabClockTimer: null, recheckCollabIfStale() { this.rechecks = (this.rechecks || 0) + 1 } }
  fn('startCollabFreshness', { uni, setInterval: () => 1, window: { addEventListener() {} }, Date: { now: () => now.t } }).call(v)
  assert.equal(typeof handlers['awd:doc-activity'], 'function', 'the page listens for editor activity')
  now.t += 20 * 60 * 1000
  handlers['awd:doc-activity']({ fileId: 7 })
  assert.equal(v._collabLastActive, now.t)
  assert.equal(v.rechecks || 0, 0, 'activity alone does not hit the network')
  const editor = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
  assert.match(editor, /uni\.\$emit\('awd:doc-activity'/, 'the editor reports ongoing activity')
  assert.match(page, /uni\.\$off\('awd:doc-activity', this\._collabOnActivity\)/)
})
