// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#2143: deleting a project that has a Team Case Library copy offers to remove that copy too
// (checked by default), so the client's access code stops working. The removal runs first; if it fails,
// nothing is deleted. The Clients list also has an explicit "Remove from Team Case Library".
// Run: node --test tests/client-agent/library-removal.test.mjs

import { test } from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { offersLibraryRemoval, confirmProjectDelete, deleteProjectWithLibrary } from '../../src/utils/caseLibraryDelete.js'
import { normalizeModalOptions } from '../../src/utils/dialogCore.js'

const SRC = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../src')
const read = (rel) => fs.readFileSync(path.join(SRC, rel), 'utf8')
const t = (k) => k

test('the option is offered to the owner (or unknown role) of a linked case that still exists in the library', () => {
  assert.equal(offersLibraryRemoval({ linked: true, myRole: 'OWNER' }), true)
  assert.equal(offersLibraryRemoval({ linked: false, myRole: 'OWNER' }), false)
  assert.equal(offersLibraryRemoval({ linked: true, myRole: 'EDITOR' }), false)
  assert.equal(offersLibraryRemoval({ linked: true, myRole: 'READ_ONLY' }), false)
  assert.equal(offersLibraryRemoval({ linked: true }), true, 'role unknown (offline): offer it rather than silently keep client access')
  assert.equal(offersLibraryRemoval({ linked: true, myRole: 'OWNER', removed: true }), false)
  assert.equal(offersLibraryRemoval(null), false)
})

test('a linked owner sees the option checked by default; keeping it checked removes the library copy', async () => {
  let shown
  const r = await confirmProjectDelete(7, {
    getStatus: async () => ({ data: { linked: true, myRole: 'OWNER' } }),
    dialog: async (opts) => { shown = opts; return { confirm: true, option: true } },
    t,
  })
  assert.equal(shown.optionLabel, 'projects.deleteAlsoFromLibrary')
  assert.equal(shown.optionChecked, true)
  assert.deepEqual(r, { confirm: true, removeFromLibrary: true })
})

test('a status without a cached role asks the case library once before deciding', async () => {
  const seen = []
  const dialog = async (opts) => { seen.push(opts.optionLabel); return { confirm: true, option: true } }
  const linkedNoRole = async () => ({ data: { linked: true } })
  const owner = await confirmProjectDelete(7, { getStatus: linkedNoRole, check: async () => ({ data: { linked: true, myRole: 'OWNER' } }), dialog, t })
  assert.equal(owner.removeFromLibrary, true)
  const editor = await confirmProjectDelete(7, { getStatus: linkedNoRole, check: async () => ({ data: { linked: true, myRole: 'EDITOR' } }), dialog, t })
  assert.equal(editor.removeFromLibrary, false)
  let checked = 0
  await confirmProjectDelete(7, { getStatus: async () => ({ data: { linked: true, myRole: 'OWNER' } }), check: async () => { checked++; return {} }, dialog, t })
  assert.equal(checked, 0, 'a cached role needs no online check')
  assert.deepEqual(seen, ['projects.deleteAlsoFromLibrary', undefined, 'projects.deleteAlsoFromLibrary'])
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

test('the library copy is removed before the local delete, and a failed removal deletes nothing', async () => {
  const calls = []
  const deps = {
    removeFromCaseLibrary: async (id) => { calls.push(['library', id]) },
    deleteLocal: async (id) => { calls.push(['local', id]); return true },
  }
  assert.equal(await deleteProjectWithLibrary(7, true, deps), true)
  assert.deepEqual(calls, [['library', 7], ['local', 7]])

  calls.length = 0
  await deleteProjectWithLibrary(7, false, deps)
  assert.deepEqual(calls, [['local', 7]])

  calls.length = 0
  const refused = { ...deps, removeFromCaseLibrary: async () => { throw new Error('refused') } }
  await assert.rejects(deleteProjectWithLibrary(7, true, refused), /refused/)
  assert.deepEqual(calls, [], 'local project kept when the library refuses')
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
    assert.match(src, /confirmProjectDelete\([^)]*check: checkCloud/, rel)
    assert.match(src, /deleteProjectWithLibrary\(/, rel)
  }
  const collab = read('components/collab/CollabDialog.vue')
  assert.match(collab, /viewerRole === 'OWNER'[^>]*>\s*<text[^>]*@tap="onRemoveFromLibrary"/)
  assert.match(collab, /await removeFromCaseLibrary\(this\.projectId\)/)
  assert.match(read('services/api.js'), /\/api\/cloud\/projects\/\$\{projectId\}\/remove-from-library`, method: 'POST'/)
})
