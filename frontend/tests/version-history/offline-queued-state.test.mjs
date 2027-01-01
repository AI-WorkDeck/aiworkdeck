// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// C50 (D2 audit 2, 11-30): a 交稿 made offline is queued and lands by itself after reconnect, but within ~12 s every
// surface switched to 「暂时连不上案件库」, the version rail showed a red 「!」 and nothing said the submit was waiting.
// While a submit is queued, the header chip, status bar, collab dialog and version rail all say it is queued.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { collabAgeText, COLLAB_FRESH_MS } from '../../src/utils/collabWording.js'
import { versionEntryState } from '../../src/utils/versionEntryState.js'
import { withoutOwner } from '../../src/utils/projectHandover.js'

const read = (f) => readFileSync(new URL('../../src/' + f, import.meta.url), 'utf8')
const page = read('pages/project-overview/project-overview.vue')
const dialog = read('components/collab/CollabDialog.vue')
function body(src, name) {
  const start = src.search(new RegExp('^    (?:async )?' + name + '\\(', 'm'))
  assert.ok(start >= 0, name)
  const end = src.indexOf('\n    },', start)
  return src.slice(start, end + 7).trim().replace(/,$/, '')
}
const fn = (src, name, deps = {}) => vm.runInNewContext(`({${body(src, name)}}).${name}`, deps)
const t = (k) => k
const unreachableText = (s) => s

function pageState(o, say = unreachableText) {
  const v = { documentMergeState: {}, adoptConflictPending: false, versionWorkStatus: {}, versionUnsaved: true,
    collabChecking: false, collabCheckedAt: 1, collabNow: 2, $t: t, collabRetryQueued: true,
    collabCloud: { linked: true, offline: true }, ...o }
  Object.defineProperty(v, 'collabFresh', { get: () => fn(page, 'collabFresh', { COLLAB_FRESH_MS }).call(v) })
  return {
    text: fn(page, 'collabStateText', { remoteAheadText: () => 'ahead', collabAgeText, withoutOwner, unreachableText: say }).call(v),
    tone: fn(page, 'collabTone', { withoutOwner }).call(v),
  }
}

test('C50: header chip and status bar say the submit is queued while offline, not 「连不上」', () => {
  const s = pageState({})
  assert.equal(s.text, 'workbench.collabQueuedOffline')
  assert.equal(s.tone, 'blue', 'queued is not a warning')
  const before = pageState({ collabCloud: { linked: true, pendingUpload: true } })
  assert.equal(before.text, 'workbench.collabQueuedOffline', 'before the offline check lands, too')
  const notQueued = pageState({ collabRetryQueued: false })
  assert.equal(notQueued.text, 'workbench.collabOffline')
  assert.equal(notQueued.tone, 'amber')
  const removed = pageState({ collabCloud: { linked: true, offline: true, removed: true } })
  assert.equal(removed.text, 'workbench.collabRemoved', 'removed still wins')
})

test('C50: the version rail shows ↑ (waiting to upload), not a red 「!」, for a queued submit', () => {
  const queued = versionEntryState(t, { cloud: { linked: true, offline: true }, queued: true })
  assert.equal(queued.badge, '↑')
  assert.equal(queued.attention, false)
  assert.match(queued.title, /workbench\.collabQueuedOffline/)
  const offline = versionEntryState(t, { cloud: { linked: true, offline: true } })
  assert.equal(offline.badge, '!')
  assert.match(page, /queued: this\.collabRetryQueued/, 'the page passes the queue to the rail')
})

test('C50: the collab dialog says the submit is queued', () => {
  const v = { conflictPending: false, working: true, queued: true, $t: t, cloud: { linked: true, offline: true } }
  assert.equal(fn(dialog, 'stateText', { remoteAheadText: () => 'ahead', withoutOwner, unreachableText }).call(v), 'workbench.collabQueuedOffline')
  assert.equal(fn(dialog, 'stateClass', { withoutOwner }).call(v), 'collab-dot-blue')
  assert.equal(fn(dialog, 'stateText', { remoteAheadText: () => 'ahead', withoutOwner, unreachableText }).call({ ...v, queued: false }), 'version.libraryUnreachable')
  assert.match(dialog, /queued: \{ type: Boolean, default: false \}/)
  assert.match(page, /<CollabDialog[\s\S]{0,400}:queued="collabRetryQueued"/)
})

test('while the server is under maintenance no surface says this computer is offline (dev-board#3198)', () => {
  const down = () => 'maintenance'
  for (const cloud of [{ linked: true, offline: true }, { linked: true, pendingUpload: true }]) {
    assert.equal(pageState({ collabCloud: cloud }, down).text, 'maintenance')
    const v = { conflictPending: false, working: true, queued: true, $t: t, cloud }
    assert.equal(fn(dialog, 'stateText', { remoteAheadText: () => 'ahead', withoutOwner, unreachableText: down }).call(v), 'maintenance')
    const entry = versionEntryState(t, { cloud, queued: true, unreachable: down })
    assert.match(entry.title, /maintenance/)
    assert.doesNotMatch(entry.title, /collabQueuedOffline/)
  }
  assert.match(page, /queued: this\.collabRetryQueued, unreachable: unreachableText/)
})
