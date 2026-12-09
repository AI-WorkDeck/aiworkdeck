// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#2143: deleting a project that has a Team Case Library copy offers to remove that copy too, so the
// client's access code stops working. Checked by default only when the library copy has no colleagues (clients only);
// with colleagues it is unchecked and names how many lose it. The removal runs first; if it fails the lawyer is told
// why and picks "try again" or "delete only on this computer" (cancel deletes nothing). The Clients list also has an
// explicit "Remove from Team Case Library".
// Run: node --test tests/client-agent/library-removal.test.mjs

import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { offersLibraryRemoval, colleagueCount, libraryOption, confirmProjectDelete, deleteProjectWithLibrary } from '../../src/utils/caseLibraryDelete.js'
import { normalizeModalOptions } from '../../src/utils/dialogCore.js'

const SRC = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../src')
const read = (rel) => fs.readFileSync(path.join(SRC, rel), 'utf8')
const t = (k, p) => (p ? `${k}${JSON.stringify(p)}` : k)
const OWNER_ROW = { userId: 1, owner: true, role: 'ADMIN' }
const clientsOnly = async () => ({ data: { members: [OWNER_ROW, { userId: 5, role: 'CLIENT_NAMED' }] } })
const withColleagues = async () => ({ data: { members: [OWNER_ROW, { userId: 2, role: 'EDITOR' }, { userId: 3, role: 'READ_ONLY' }, { userId: 5, role: 'CLIENT_NAMED' }] } })

test('the option is offered to the owner (or unknown role) of a linked case that still exists in the library', () => {
  assert.equal(offersLibraryRemoval({ linked: true, myRole: 'OWNER' }), true)
  assert.equal(offersLibraryRemoval({ linked: false, myRole: 'OWNER' }), false)
  assert.equal(offersLibraryRemoval({ linked: true, myRole: 'EDITOR' }), false)
  assert.equal(offersLibraryRemoval({ linked: true, myRole: 'READ_ONLY' }), false)
  assert.equal(offersLibraryRemoval({ linked: true }), true, 'role unknown (offline): offer it rather than silently keep client access')
  assert.equal(offersLibraryRemoval({ linked: true, myRole: 'OWNER', removed: true }), false)
  assert.equal(offersLibraryRemoval(null), false)
})

test('clients only: the option is checked by default and names clients', async () => {
  let shown
  const r = await confirmProjectDelete(7, {
    getStatus: async () => ({ data: { linked: true, myRole: 'OWNER' } }),
    getMembers: clientsOnly,
    dialog: async (opts) => { shown = opts; return { confirm: true, option: true } },
    t,
  })
  assert.equal(shown.optionLabel, 'projects.deleteAlsoFromLibraryClients')
  assert.equal(shown.optionChecked, true)
  assert.deepEqual(r, { confirm: true, removeFromLibrary: true })
})

test('colleagues in the library copy: unchecked by default, and the line says how many lose it', async () => {
  let shown
  const r = await confirmProjectDelete(7, {
    getStatus: async () => ({ data: { linked: true, myRole: 'OWNER' } }),
    getMembers: withColleagues,
    dialog: async (opts) => { shown = opts; return { confirm: true, option: false } },
    t,
  })
  assert.equal(shown.optionLabel, 'projects.deleteAlsoFromLibraryColleagues{"count":2}')
  assert.equal(shown.optionChecked, false)
  assert.deepEqual(r, { confirm: true, removeFromLibrary: false })
})

test('an unreadable member list: unchecked by default with the general line', async () => {
  let shown
  await confirmProjectDelete(7, {
    getStatus: async () => ({ data: { linked: true, myRole: 'OWNER' } }),
    getMembers: async () => { throw new Error('offline') },
    dialog: async (opts) => { shown = opts; return { confirm: false } },
    t,
  })
  assert.equal(shown.optionLabel, 'projects.deleteAlsoFromLibrary')
  assert.equal(shown.optionChecked, false)
  assert.equal(colleagueCount(null), null)
  assert.equal(colleagueCount([OWNER_ROW, { role: 'OWNER' }, { role: 'CLIENT' }, { role: 'CLIENT_NAMED' }]), 0)
  assert.deepEqual(libraryOption(0, t), { label: 'projects.deleteAlsoFromLibraryClients', checked: true })
})

test('a status without a cached role asks the case library once before deciding', async () => {
  const seen = []
  const dialog = async (opts) => { seen.push(opts.optionLabel); return { confirm: true, option: true } }
  const linkedNoRole = async () => ({ data: { linked: true } })
  const owner = await confirmProjectDelete(7, { getStatus: linkedNoRole, getMembers: clientsOnly, check: async () => ({ data: { linked: true, myRole: 'OWNER' } }), dialog, t })
  assert.equal(owner.removeFromLibrary, true)
  const editor = await confirmProjectDelete(7, { getStatus: linkedNoRole, getMembers: clientsOnly, check: async () => ({ data: { linked: true, myRole: 'EDITOR' } }), dialog, t })
  assert.equal(editor.removeFromLibrary, false)
  let checked = 0
  await confirmProjectDelete(7, { getStatus: async () => ({ data: { linked: true, myRole: 'OWNER' } }), check: async () => { checked++; return {} }, getMembers: clientsOnly, dialog, t })
  assert.equal(checked, 0, 'a cached role needs no online check')
  assert.deepEqual(seen, ['projects.deleteAlsoFromLibraryClients', undefined, 'projects.deleteAlsoFromLibraryClients'])
})

test('unchecking the option, cancelling, or an unlinked project never removes the library copy', async () => {
  const linked = async () => ({ data: { linked: true, myRole: 'OWNER' } })
  assert.equal((await confirmProjectDelete(7, { getStatus: linked, dialog: async () => ({ confirm: true, option: false }), t })).removeFromLibrary, false)
  assert.deepEqual(await confirmProjectDelete(7, { getStatus: linked, dialog: async () => ({ confirm: false, cancel: true }), t }), { confirm: false, removeFromLibrary: false })
  let shown
  const local = await confirmProjectDelete(7, {
    getStatus: async () => ({ data: { linked: false } }),
    dialog: async (opts) => { shown = opts; return { confirm: true, option: true } },
    t,
  })
  assert.equal(shown.optionLabel, undefined, 'no option for a project without a library copy')
  assert.deepEqual(local, { confirm: true, removeFromLibrary: false })
  const offline = await confirmProjectDelete(7, { getStatus: async () => { throw new Error('down') }, dialog: async () => ({ confirm: true }), t })
  assert.deepEqual(offline, { confirm: true, removeFromLibrary: false }, 'an unreadable status falls back to the plain confirm')
})

test('the library copy is removed before the local delete', async () => {
  const calls = []
  const deps = {
    removeFromCaseLibrary: async (id) => { calls.push(['library', id]) },
    deleteLocal: async (id) => { calls.push(['local', id]); return true },
    sheet: async () => { throw new Error('no sheet expected') }, t, reasonOf: (e) => e.message,
  }
  assert.equal(await deleteProjectWithLibrary(7, true, deps), true)
  assert.deepEqual(calls, [['library', 7], ['local', 7]])
  calls.length = 0
  await deleteProjectWithLibrary(7, false, deps)
  assert.deepEqual(calls, [['local', 7]])
})

test('a failed removal (offline) says why and offers try again / delete only here; cancel deletes nothing', async () => {
  const run = async (choices, failures) => {
    const calls = [], sheets = []
    let left = failures
    const r = await deleteProjectWithLibrary(7, true, {
      removeFromCaseLibrary: async () => { calls.push('library'); if (left-- > 0) throw new Error('连不上团队案件库，没有移除，请稍后再试') },
      deleteLocal: async () => { calls.push('local'); return true },
      sheet: async (opts) => { sheets.push(opts); return { tapIndex: choices.shift() } },
      t, reasonOf: (e) => e.message + '。',
    })
    return { r, calls, sheets }
  }
  const retry = await run([0], 1)
  assert.deepEqual(retry.calls, ['library', 'library', 'local'], 'try again, then it works')
  assert.equal(retry.sheets[0].title, 'projects.libraryRemoveFailed{"reason":"连不上团队案件库，没有移除，请稍后再试"}', 'the reason is shown (trailing stop trimmed)')
  assert.deepEqual(retry.sheets[0].itemList, ['projects.libraryRemoveRetry', 'projects.libraryDeleteLocalOnly'])

  const localOnly = await run([1], 5)
  assert.deepEqual(localOnly.calls, ['library', 'local'], 'delete only on this computer')
  assert.equal(localOnly.r, true)

  const cancelled = await run([-1], 5)
  assert.deepEqual(cancelled.calls, ['library'], 'cancel (Esc / mask) deletes nothing')
  assert.equal(cancelled.r, false)
})

test('the dialog carries an optional, pre-checkable option that does not block confirming', () => {
  const o = normalizeModalOptions({ optionLabel: 'x', optionChecked: true }, t)
  assert.equal(o.optionLabel, 'x')
  assert.equal(o.optionChecked, true)
  assert.equal(normalizeModalOptions({}, t).optionChecked, false)
  const dlg = read('components/AwdDialog.vue')
  assert.match(dlg, /optionOn: this\.optionChecked/)
  assert.match(dlg, /option: this\.optionOn/)
  assert.doesNotMatch(dlg, /needsCheck\(\)[^}]*optionLabel/, 'the option must not gate the confirm button')
  assert.match(read('components/AwdDialogHost.vue'), /:option-label="current\.opts\.optionLabel/)
  assert.match(read('utils/dialog.js'), /res\.option = /)
})

test('both delete entry points and the Clients list use the library removal', () => {
  for (const rel of ['components/project-list/ProjectListPane.vue', 'components/welcome/FolderCatalog.vue']) {
    const src = read(rel)
    assert.match(src, /confirmProjectDelete\([^)]*check: checkCloud, getMembers: getCloudMembers/, rel)
    assert.match(src, /sheet: showSheet/, rel)
    assert.match(src, /=== false\) return/, rel)
    assert.match(src, /deleteProjectWithLibrary\(/, rel)
  }
  const collab = read('components/collab/CollabDialog.vue')
  assert.match(collab, /viewerRole === 'OWNER'[^>]*>\s*<text[^>]*@tap="onRemoveFromLibrary"/)
  assert.match(collab, /await removeFromCaseLibrary\(this\.projectId\)/)
  assert.match(read('services/api.js'), /\/api\/cloud\/projects\/\$\{projectId\}\/remove-from-library`, method: 'POST'/)
})
