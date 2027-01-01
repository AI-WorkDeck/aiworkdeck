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
import { offersLibraryRemoval, colleagueCount, clientCount, libraryOption, libraryUncheckedHint, assistantState, libraryAssessmentsKey, confirmProjectDelete, deleteProjectWithLibrary, deleteProjectAndTell } from '../../src/utils/caseLibraryDelete.js'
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

// dev-board#3020: the assistant goes with the library copy; a copy that stays keeps answering clients
const assistant = (remote) => async () => ({ draft: {}, linked: true, remote })
const OPEN = { exists: true, status: 'ACTIVE' }
const KEEPS = '\nprojects.deleteKeeps'
async function confirmWith(status, getAssistant, answer = { confirm: true, option: false }) {
  let shown
  const r = await confirmProjectDelete(7, { getStatus: async () => ({ data: status }), getMembers: clientsOnly, getAssistant, dialog: async (o) => { shown = o; return answer }, t })
  return { r, shown }
}

test('the confirm says clients\' questions and the published notes go too, only when there is an assistant', async () => {
  const owner = { linked: true, myRole: 'OWNER' }
  const bare = 'projects.deleteConfirmContent'
  const plain = bare + '\nprojects.deleteChatsAlso'
  for (const remote of [OPEN, { exists: true, status: 'PAUSED' }]) {
    assert.equal((await confirmWith(owner, assistant(remote))).shown.content, plain + '\nprojects.deleteAssistantAlso' + KEEPS)
  }
  assert.equal((await confirmWith(owner, assistant({ exists: false }))).shown.content, plain + KEEPS)
  for (const unreadable of [async () => { throw new Error('offline') }, async () => ({ linked: true, remoteError: 'offline' }), async () => null]) {
    const { r, shown } = await confirmWith(owner, unreadable)
    assert.equal(shown.content, plain + '\nprojects.deleteAssistantMaybe' + KEEPS, 'unreadable: say what would happen, never that there is none')
    assert.deepEqual(r, { confirm: true, removeFromLibrary: false })
  }
  const never = async () => { throw new Error('not asked') }
  assert.equal((await confirmWith({ linked: false }, never)).shown.content, bare + KEEPS, 'no library copy: no chat goes')
  assert.equal((await confirmWith({ linked: true, removed: true, myRole: 'OWNER' }, never)).shown.content, bare + KEEPS)
})

// The assessment plugin keeps its material outside the case folder; it goes with the case.
test('the confirm says assessment material goes too when there is some, or when that cannot be read', async () => {
  const ask = async (status, getAlsoDeleted) => {
    let shown
    await confirmProjectDelete(7, { getStatus: async () => ({ data: status }), getMembers: clientsOnly, getAssistant: assistant(OPEN), getAlsoDeleted, dialog: async (o) => { shown = o; return { confirm: true, option: false } }, t })
    return shown.content.split('\n').map((k) => k.replace('projects.delete', ''))
  }
  const asked = []
  const some = async (id) => { asked.push(id); return { data: { assessments: true } } }
  assert.deepEqual(await ask({ linked: false }, some), ['ConfirmContent', 'AssessmentsAlso', 'Keeps'])
  assert.deepEqual(await ask({ linked: true, myRole: 'OWNER' }, some), ['ConfirmContent', 'AssessmentsAlso', 'ChatsAlso', 'AssistantAlso', 'Keeps'])
  assert.deepEqual(asked, [7, 7])
  assert.deepEqual(await ask({ linked: false }, async () => ({ data: { assessments: false } })), ['ConfirmContent', 'Keeps'])
  for (const unreadable of [async () => { throw new Error('offline') }, async () => null]) {
    assert.deepEqual(await ask({ linked: false }, unreadable), ['ConfirmContent', 'AssessmentsMaybe', 'Keeps'])
  }
})

// The library copy may hold assessments this computer knows nothing about. An older library has no such question: say "if it does".
test('removing the library copy: its own assessment material is asked for and named', async () => {
  const holds = (assessments) => async () => ({ data: { assessments } })
  const cannot = async () => { throw new Error('HTTP 404') }
  const ask = async (here, inLibrary, status = { linked: true, myRole: 'OWNER' }) => {
    let shown
    const r = await confirmProjectDelete(7, { getStatus: async () => ({ data: status }), getMembers: clientsOnly, getAssistant: assistant({ exists: false }), getAlsoDeleted: here, getLibraryAlsoDeleted: inLibrary, dialog: async (o) => { shown = o; return { confirm: true, option: true } }, t })
    assert.equal(r.confirm, true, 'never blocks the deletion')
    return shown.content.split('\n').map((k) => k.replace('projects.delete', '')).filter((k) => k.startsWith('Assessments'))
  }
  assert.deepEqual(await ask(holds(false), holds(true)), ['AssessmentsInLibrary'])
  assert.deepEqual(await ask(holds(false), holds(false)), [])
  assert.deepEqual(await ask(holds(false), cannot), ['AssessmentsMaybe'])
  assert.deepEqual(await ask(holds(false), async () => ({ data: {} })), ['AssessmentsMaybe'], 'no answer is not a no')
  assert.deepEqual(await ask(holds(true), holds(true)), ['AssessmentsAlso'], 'said once')
  assert.deepEqual(await ask(holds(true), cannot), ['AssessmentsAlso'])
  assert.deepEqual(await ask(cannot, holds(true)), ['AssessmentsMaybe', 'AssessmentsInLibrary'])
  assert.deepEqual(await ask(cannot, cannot), ['AssessmentsMaybe'])
  const never = async () => { throw new Error('not asked') }
  assert.deepEqual(await ask(holds(false), never, { linked: false }), [])
  assert.deepEqual(await ask(holds(false), never, { linked: true, myRole: 'EDITOR' }), [], 'a colleague cannot remove the library copy')
  assert.equal(await libraryAssessmentsKey(7, holds(true)), 'projects.deleteAssessmentsInLibrary')
  assert.equal(await libraryAssessmentsKey(7, cannot), 'projects.deleteAssessmentsMaybe')
  assert.equal(await libraryAssessmentsKey(7, holds(false)), '')
})

// Transcripts live in the database: keeping the folder does not keep them. Without a folder of the lawyer's own, no word about one.
test('the confirm says recording transcripts go too, only when the case has recordings', async () => {
  const ask = async (status, getMeetings, localRoot) => {
    let shown
    const r = await confirmProjectDelete(7, { getStatus: async () => ({ data: status }), getMembers: clientsOnly, getAssistant: assistant(OPEN), getMeetings, getProject: async () => { if (localRoot === 'unreadable') throw new Error('offline'); return { localRoot } }, dialog: async (o) => { shown = o; return { confirm: true, option: false } }, t })
    assert.equal(r.confirm, true)
    return shown.content.split('\n').map((k) => k.replace('projects.delete', ''))
  }
  const asked = []
  const some = async (id) => { asked.push(id); return { meetings: [{ id: 1 }] } }
  assert.deepEqual(await ask({ linked: false }, some, '/synthetic/folder'), ['ConfirmContent', 'RecordingsAlso', 'Keeps'], 'also without a library copy')
  assert.deepEqual(await ask({ linked: false }, some, null), ['ConfirmContent', 'RecordingsHere', 'Keeps'], 'no folder to keep')
  assert.deepEqual(await ask({ linked: false }, some, 'unreadable'), ['ConfirmContent', 'RecordingsHere', 'Keeps'])
  assert.deepEqual(await ask({ linked: true, myRole: 'OWNER' }, some, '/synthetic/folder'), ['ConfirmContent', 'RecordingsAlso', 'ChatsAlso', 'AssistantAlso', 'Keeps'])
  assert.deepEqual(asked, [7, 7, 7, 7])
  for (const none of [async () => ({ meetings: [] }), async () => null, async () => { throw new Error('offline') }, undefined]) {
    assert.deepEqual(await ask({ linked: false }, none), ['ConfirmContent', 'Keeps'])
  }
})

// dev-board#3020: on a server's own web pages the case is the library copy itself, so its assistant is read there.
// A case that only has Tencent Meeting transcripts has no recordings of its own (dev-board#3032).
test('the confirm says transcripts go too when they came from Tencent Meeting, asking the server once', async () => {
  const ask = async (also, meetings = []) => {
    let shown
    let asked = 0
    await confirmProjectDelete(7, { getStatus: async () => ({ data: { linked: false } }), getMeetings: async () => ({ meetings }), getProject: async () => ({ localRoot: '/synthetic/folder' }), getAlsoDeleted: async () => { asked++; return also() }, dialog: async (o) => { shown = o; return { confirm: true } }, t })
    assert.equal(asked, 1)
    return shown.content.split('\n').map((k) => k.replace('projects.delete', ''))
  }
  assert.deepEqual(await ask(async () => ({ data: { assessments: false, transcripts: true } })), ['ConfirmContent', 'RecordingsAlso', 'Keeps'])
  assert.deepEqual(await ask(async () => ({ data: { assessments: true, transcripts: true } }), [{ id: 1 }]), ['ConfirmContent', 'RecordingsAlso', 'AssessmentsAlso', 'Keeps'], 'said once')
  assert.deepEqual(await ask(async () => ({ data: { assessments: false, transcripts: false } })), ['ConfirmContent', 'Keeps'])
  assert.deepEqual(await ask(async () => { throw new Error('offline') }), ['ConfirmContent', 'AssessmentsMaybe', 'Keeps'])
})

test('when files a plugin kept for the case could not be removed yet, the lawyer is told before moving on', async () => {
  const run = async (answer) => {
    const steps = []
    const r = await deleteProjectAndTell(7, {
      deleteProject: async (id) => { steps.push(`delete ${id}`); return answer },
      dialog: async (o) => { steps.push(o); return { confirm: true } },
      t,
    })
    return { r, steps }
  }
  for (const nothingLeft of [{ code: 0 }, { data: { pluginFilesLater: false } }, null]) {
    const { r, steps } = await run(nothingLeft)
    assert.deepEqual([r, steps], [true, ['delete 7']])
  }
  const left = await run({ data: { pluginFilesLater: true } })
  assert.equal(left.r, true, 'the case itself is deleted')
  assert.equal(left.steps.length, 2)
  assert.equal(left.steps[1].content, 'projects.deletePluginFilesLater')
  assert.equal(left.steps[1].showCancel, false)
  await assert.rejects(deleteProjectAndTell(7, { deleteProject: async () => { throw new Error('refused') }, dialog: async () => assert.fail('nothing to tell'), t }), /refused/)
})

test('deleting on the server itself says the assistant goes too', async () => {
  const on = async (status, getServerAssistant) => {
    let shown
    const r = await confirmProjectDelete(7, {
      getStatus: async () => { if (!status) throw new Error('down'); return { data: status } }, getMembers: clientsOnly, getAssistant: assistant({ exists: false }),
      getServerAssistant, dialog: async (o) => { shown = o; return { confirm: true, option: false } }, t,
    })
    return { r, lines: shown.content.split('\n').map((k) => k.replace('projects.delete', '')) }
  }
  const asked = []
  const there = async (id) => { asked.push(id); return OPEN }
  const gone = { confirm: true, removeFromLibrary: false }
  for (const status of [{ linked: false }, null]) {
    assert.deepEqual(await on(status, there), { r: gone, lines: ['ConfirmContent', 'AssistantHere', 'Keeps'] })
  }
  assert.deepEqual(asked, [7, 7])
  assert.deepEqual((await on({ linked: false }, async () => ({ exists: false }))).lines, ['ConfirmContent', 'Keeps'])
  const desktop = async () => { throw Object.assign(new Error('Not found'), { status: 404 }) }
  assert.deepEqual((await on({ linked: false }, desktop)).lines, ['ConfirmContent', 'Keeps'], 'a computer has no assistants of its own')
  const down = async () => { throw Object.assign(new Error('down'), { status: 500 }) }
  assert.deepEqual((await on({ linked: false }, down)).lines, ['ConfirmContent', 'AssistantHereMaybe', 'Keeps'])
  const never = async () => { throw new Error('not asked') }
  assert.deepEqual((await on({ linked: true, myRole: 'OWNER' }, never)).lines, ['ConfirmContent', 'ChatsAlso', 'Keeps'], 'a linked computer asks the library instead')
})

test('an assistant left on is reported to whoever can turn it off: the owner, or the colleague who published it', async () => {
  assert.equal((await confirmWith({ linked: true, myRole: 'OWNER' }, assistant(OPEN))).r.assistantOpen, true)
  assert.equal((await confirmWith({ linked: true, myRole: 'OWNER' }, assistant({ exists: true, status: 'PAUSED' }))).r.assistantOpen, undefined)
  const colleague = await confirmWith({ linked: true, myRole: 'EDITOR' }, assistant(OPEN))
  assert.equal(colleague.r.assistantOpen, undefined)
  assert.equal(colleague.shown.content, 'projects.deleteConfirmContent\nprojects.deleteLocalOnlyKeepsLibrary' + KEEPS, 'a colleague cannot remove the library copy and is told it stays')
  assert.equal((await confirmWith({ linked: true, myRole: 'EDITOR' }, assistant({ ...OPEN, publishedByMe: true }))).r.assistantOpen, true)
  assert.deepEqual(await assistantState(7, assistant(OPEN)), { state: 'open', mine: false })
})

test('keeping the library copy while the assistant is on: turn it off first, leave it on, or delete nothing', async () => {
  const run = async (choices, { remove = false, offFails = 0, removeFails = 0, assistantOpen = true } = {}) => {
    const calls = [], titles = []
    const r = await deleteProjectWithLibrary(7, remove, {
      removeFromCaseLibrary: async () => { calls.push('library'); if (removeFails-- > 0) throw new Error('offline') },
      deleteLocal: async () => { calls.push('local'); return true },
      turnOffAssistant: async (id) => { calls.push(`off ${id}`); if (offFails-- > 0) throw new Error('连不上。') },
      sheet: async (o) => { titles.push(o.title); return { tapIndex: choices.shift() } },
      assistantOpen, t, reasonOf: (e) => e.message,
    })
    return { r, calls, titles }
  }
  const off = await run([0])
  assert.deepEqual(off.calls, ['off 7', 'local'], 'turned off before the local delete')
  assert.deepEqual(off.titles, ['projects.assistantStillOpen'])
  assert.deepEqual((await run([1])).calls, ['local'])
  const cancelled = await run([-1])
  assert.deepEqual([cancelled.r, cancelled.calls], [false, []])
  const retried = await run([0, 0], { offFails: 1 })
  assert.deepEqual(retried.calls, ['off 7', 'off 7', 'local'])
  assert.equal(retried.titles[1], 'projects.assistantOffFailed{"reason":"连不上"}')
  const gaveUp = await run([0, -1], { offFails: 1 })
  assert.deepEqual([gaveUp.r, gaveUp.calls], [false, ['off 7']], 'it could not be turned off: nothing is deleted without a choice')
  assert.deepEqual((await run([], { remove: true })).calls, ['library', 'local'], 'the assistant went with the library copy: nothing to ask')
  assert.deepEqual((await run([1, 0], { remove: true, removeFails: 1 })).calls, ['library', 'off 7', 'local'], 'removal failed, delete only here: ask')
  assert.deepEqual((await run([], { assistantOpen: false })).calls, ['local'])
})

test('the dialog carries an optional, pre-checkable option that does not block confirming', () => {
  const o = normalizeModalOptions({ optionLabel: 'x', optionChecked: true, optionUncheckedHint: 'kept' }, t)
  assert.equal(o.optionLabel, 'x')
  assert.equal(o.optionChecked, true)
  assert.equal(o.optionUncheckedHint, 'kept')
  assert.equal(normalizeModalOptions({}, t).optionChecked, false)
  assert.equal(normalizeModalOptions({}, t).optionUncheckedHint, '')
  const dlg = read('components/AwdDialog.vue')
  assert.match(dlg, /optionOn: this\.optionChecked/)
  assert.match(dlg, /option: this\.optionOn/)
  assert.match(dlg, /optionUncheckedHint:/)
  assert.match(dlg, /v-if="showOptionUncheckedHint"/)
  assert.match(dlg, /class="awd-dlg__option-hint"/)
  assert.doesNotMatch(dlg, /needsCheck\(\)[^}]*optionLabel/, 'the option must not gate the confirm button')
  assert.match(read('components/AwdDialogHost.vue'), /:option-label="current\.opts\.optionLabel/)
  assert.match(read('components/AwdDialogHost.vue'), /:option-unchecked-hint="current\.opts\.optionUncheckedHint/)
  assert.match(read('utils/dialog.js'), /optionUncheckedHint/)
  assert.match(read('utils/dialog.js'), /res\.option = /)
})

test('unchecked hint distinguishes known clients, unknown list or role, and confirmed zero clients', async () => {
  assert.equal(clientCount(null), null)
  assert.equal(clientCount([OWNER_ROW, { userId: 2, role: 'EDITOR' }]), 0)
  assert.equal(clientCount([OWNER_ROW, { userId: 5, role: 'CLIENT' }, { userId: 6, role: 'CLIENT_NAMED' }]), 2)
  assert.equal(libraryUncheckedHint(0, t), 'projects.deleteUncheckedKeepLibraryNoClients')
  assert.equal(libraryUncheckedHint(1, t), 'projects.deleteUncheckedKeepLibraryClients')
  assert.equal(libraryUncheckedHint(null, t), 'projects.deleteUncheckedKeepLibraryUnknown')

  const ask = async (getMembers, status = { linked: true, myRole: 'OWNER' }, extra = {}) => {
    let shown
    await confirmProjectDelete(7, { getStatus: async () => ({ data: status }), getMembers, dialog: async (o) => { shown = o; return { confirm: false } }, t, ...extra })
    return shown
  }
  const hasClients = await ask(clientsOnly)
  assert.equal(hasClients.optionChecked, true)
  assert.equal(hasClients.optionUncheckedHint, 'projects.deleteUncheckedKeepLibraryClients')

  const colleaguesAndClients = await ask(withColleagues)
  assert.equal(colleaguesAndClients.optionChecked, false)
  assert.equal(colleaguesAndClients.optionUncheckedHint, 'projects.deleteUncheckedKeepLibraryClients')

  const colleaguesNoClients = await ask(async () => ({ data: { members: [OWNER_ROW, { userId: 2, role: 'EDITOR' }] } }))
  assert.equal(colleaguesNoClients.optionChecked, false)
  assert.equal(colleaguesNoClients.optionUncheckedHint, 'projects.deleteUncheckedKeepLibraryNoClients')

  const ownerOnly = await ask(async () => ({ data: { members: [OWNER_ROW] } }))
  assert.equal(ownerOnly.optionChecked, true)
  assert.equal(ownerOnly.optionUncheckedHint, 'projects.deleteUncheckedKeepLibraryNoClients')

  const unreadableMembers = await ask(async () => { throw new Error('offline') })
  assert.equal(unreadableMembers.optionChecked, false)
  assert.equal(unreadableMembers.optionUncheckedHint, 'projects.deleteUncheckedKeepLibraryUnknown')

  const unknownRoleOffline = await ask(
    async () => { throw new Error('offline') },
    { linked: true },
    { check: async () => { throw new Error('offline') } },
  )
  assert.equal(unknownRoleOffline.optionChecked, false)
  assert.equal(unknownRoleOffline.optionUncheckedHint, 'projects.deleteUncheckedKeepLibraryUnknown')

  const unknownRoleWithoutCheck = await ask(clientsOnly, { linked: true })
  assert.equal(unknownRoleWithoutCheck.optionUncheckedHint, 'projects.deleteUncheckedKeepLibraryUnknown')

  const unlinked = await ask(clientsOnly, { linked: false })
  assert.equal(unlinked.optionUncheckedHint, undefined)
})

test('unchecked hint locales state access-code validity, shared-content scope, and consistent phrasing', async () => {
  const loadLocale = async (loc) => (await import(`../../src/locales/${loc}/projects.js`)).default
  const zh = await loadLocale('zh-CN')
  assert.match(zh.deleteUncheckedKeepLibraryClients, /访问码有效期/)
  assert.match(zh.deleteUncheckedKeepLibraryClients, /给他们的内容/)
  assert.doesNotMatch(zh.deleteUncheckedKeepLibraryClients, /团队案件库里的内容/)
  assert.match(zh.deleteUncheckedKeepLibraryUnknown, /如有受邀客户/)
  assert.match(zh.deleteUncheckedKeepLibraryUnknown, /访问码有效期/)
  assert.match(zh.deleteUncheckedKeepLibraryUnknown, /给他们的内容/)

  const en = await loadLocale('en-US')
  assert.match(en.deleteUncheckedKeepLibraryClients, /valid/i)
  assert.match(en.deleteUncheckedKeepLibraryClients, /shared with them/i)
  assert.match(en.deleteUncheckedKeepLibraryUnknown, /if any clients/i)
  assert.match(en.deleteUncheckedKeepLibraryUnknown, /valid/i)
  assert.match(en.deleteUncheckedKeepLibraryUnknown, /shared with them/i)

  const th = await loadLocale('th-TH')
  for (const k of ['deleteUncheckedKeepLibraryClients', 'deleteUncheckedKeepLibraryUnknown', 'deleteUncheckedKeepLibraryNoClients', 'deleteLocalOnlyKeepsLibrary']) {
    assert.match(th[k], /โปรเจกต์/, `th-TH ${k} should use โปรเจกต์`)
    assert.doesNotMatch(th[k], /โครงการ/, `th-TH ${k} should not use โครงการ`)
  }
  const ko = await loadLocale('ko-KR')
  for (const k of ['deleteUncheckedKeepLibraryClients', 'deleteUncheckedKeepLibraryUnknown']) {
    assert.match(ko[k], /접근 코드/, `ko-KR ${k} should use 접근 코드`)
    assert.doesNotMatch(ko[k], /액세스 코드/, `ko-KR ${k} should not use 액세스 코드`)
  }
  const ja = await loadLocale('ja-JP')
  for (const k of ['deleteUncheckedKeepLibraryClients', 'deleteUncheckedKeepLibraryUnknown', 'deleteUncheckedKeepLibraryNoClients']) {
    assert.doesNotMatch(ja[k], /チェックを外すと/, `ja-JP ${k} should also fit default-unchecked`)
  }
  const it = await loadLocale('it-IT')
  for (const k of ['deleteUncheckedKeepLibraryClients', 'deleteUncheckedKeepLibraryUnknown', 'deleteUncheckedKeepLibraryNoClients']) {
    assert.doesNotMatch(it[k], /Se deselezionata/, `it-IT ${k} should also fit default-unchecked`)
  }
  const ar = await loadLocale('ar-SA')
  for (const k of ['deleteUncheckedKeepLibraryClients', 'deleteUncheckedKeepLibraryUnknown', 'deleteUncheckedKeepLibraryNoClients']) {
    assert.doesNotMatch(ar[k], /عند إلغاء التحديد/, `ar-SA ${k} should also fit default-unchecked`)
  }
})

test('non-owner deleting a linked project is told the Team Case Library copy stays', async () => {
  for (const myRole of ['EDITOR', 'READ_ONLY']) {
    let shown
    const r = await confirmProjectDelete(7, {
      getStatus: async () => ({ data: { linked: true, myRole } }),
      dialog: async (o) => { shown = o; return { confirm: true } },
      t,
    })
    assert.equal(shown.optionLabel, undefined)
    assert.equal(shown.optionUncheckedHint, undefined)
    assert.equal(shown.content, 'projects.deleteConfirmContent\nprojects.deleteLocalOnlyKeepsLibrary\nprojects.deleteKeeps')
    assert.deepEqual(r, { confirm: true, removeFromLibrary: false })
  }
})

test('both delete entry points and the Clients list use the library removal', () => {
  for (const rel of ['components/project-list/ProjectListPane.vue', 'components/welcome/FolderCatalog.vue']) {
    const src = read(rel)
    assert.match(src, /confirmProjectDelete\([^)]*check: checkCloud, getMembers: getCloudMembers/, rel)
    assert.match(src, /getCloudMembers, getAssistant: clientAgentProject, getServerAssistant: serverClientAgent, getProject, dialog/, rel)
    assert.match(src, /confirmProjectDelete\([^)]*getMeetings: getMeetingRecordings/, rel)
    assert.match(src, /getMeetings: getMeetingRecordings, getAlsoDeleted: getProjectAlsoDeleted, getLibraryAlsoDeleted,/, rel)
    assert.match(src, /import \{[^}]*getLibraryAlsoDeleted[^}]*\} from '@\/services\/api\.js'/, rel)
    assert.match(src, /import \{[^}]*getProjectAlsoDeleted[^}]*\} from '@\/services\/api\.js'/, rel)
    assert.match(src, /import \{[^}]*getMeetingRecordings[^}]*\} from '@\/services\/api\.js'/, rel)
    assert.match(src, /import \{[^}]*\bgetProject\b[^}]*\} from '@\/services\/api\.js'/, rel)
    assert.match(src, /assistantOpen, turnOffAssistant: \(id\) => setClientAgentStatus\(id, 'PAUSED'\)/, rel)
    assert.match(src, /sheet: showSheet/, rel)
    assert.match(src, /=== false\) return/, rel)
    assert.match(src, /deleteProjectWithLibrary\(/, rel)
  }
  assert.match(read('services/clientAgent.js'), /serverClientAgent = projectId => api\.request\(\{ url: `\/api\/projects\/\$\{projectId\}\/client-agent`, method: 'GET' \}\)\.then\(data\)/)
  const collab = read('components/collab/CollabDialog.vue')
  assert.match(collab, /viewerRole === 'OWNER'[^>]*>\s*<text[^>]*@tap="onRemoveFromLibrary"/)
  assert.match(collab, /await removeFromCaseLibrary\(this\.projectId\)/)
  assert.match(collab, /version\.removeFromLibraryConfirm'\) \+ '\\n' \+ this\.\$t\('projects\.deleteChatsAlso'\)/)
  assert.match(collab, /assistant\.state === 'none' \? '' : /)
  // Not known: say so, never 「将一起删除」 (dev-board#3020)
  assert.match(collab, /assistant\.state === 'unknown' \? 'projects\.deleteAssistantMaybe' : 'projects\.deleteAssistantAlso'/)
  assert.match(collab, /import \{[^}]*getLibraryAlsoDeleted[^}]*\} from '@\/services\/api\.js'/)
  assert.match(collab, /libraryAssessmentsKey\(this\.projectId, getLibraryAlsoDeleted\)/)
  assert.match(collab, /assessments \? '\\n' \+ this\.\$t\(assessments\) : ''/)
  assert.match(read('services/api.js'), /\/api\/cloud\/projects\/\$\{projectId\}\/library-also-deleted`,\s+method: 'GET'/)
  assert.match(read('services/api.js'), /\/api\/cloud\/projects\/\$\{projectId\}\/remove-from-library`, method: 'POST'/)
  // Every deletion in the app goes through the wrapper that tells about files left behind (dev-board#3032).
  assert.match(read('components/project-list/ProjectListPane.vue'), /deleteLocal: \(id\) => deleteProjectAndTell\(id, \{ deleteProject, dialog: showDialog,/)
  const workspace = read('pages/project-overview/project-overview.vue')
  for (const src of [read('components/project-list/ProjectListPane.vue'), workspace]) assert.match(src, /import \{[^}]*\bdeleteProjectAndTell\b[^}]*\} from '@\/utils\/caseLibraryDelete\.js'/)
  assert.equal(workspace.match(/deleteProjectAndTell\(id, \{ deleteProject, dialog: showDialog,/g)?.length, 1)
  assert.doesNotMatch(workspace, /(=> |await )deleteProject\(id\)/)
})
