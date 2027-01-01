// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The server replaces the invite code when a member or a team is removed, or an admin of the head team is demoted
// (website #279). The app says so before the click and shows the new codes; a server without that sends no codes.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { loadSfcOptions, makeVm } from '../_lib/sfc-options.mjs'

const file = new URL('../../src/components/admin/TeamPanel.vue', import.meta.url)
const HEAD = { isHead: true }
const admin = { accountId: 'a1', displayName: 'Lin', role: 'ADMIN' }
const member = { accountId: 'm1', displayName: 'Zhao', role: 'MEMBER' }

/** Opens the dialog of one action, confirms it (or not) and waits for the call and the reload. */
async function act(name, target, { firm = null, answer = { ok: true }, confirm = true } = {}) {
  const calls = []
  const api = (kind) => async (...args) => { calls.push([kind, ...args]); if (answer instanceof Error) throw answer; return answer }
  let dialog
  globalThis.uni = { showModal: (o) => { dialog = o } }
  const options = loadSfcOptions(file, {
    removeTeamMember: api('member'), removeFirmTeam: api('team'), updateTeamMemberRole: api('role'), notifyOrgChanged() {},
  })
  const vm = makeVm(options, { $t: (k, p) => (p ? `${k} ${p.name ?? p.n}` : k) })
  Object.assign(vm, { firm, toast() {}, reload: async () => { calls.push(['reload']) } })
  vm[name](target)
  dialog.success({ confirm })
  await new Promise((r) => setTimeout(r, 0))
  return { vm, dialog, calls, lines: dialog.content.split('\n') }
}

test('removing a member: the code note comes before the click, the new code after it', async () => {
  const { vm, dialog, lines } = await act('onRemoveMember', member, { firm: HEAD, answer: { ok: true, joinCode: 'NEW1' } })
  assert.deepEqual(lines, ['Zhao', 'team.removeCodeNote', 'team.confirmRemove'])
  assert.equal(dialog.confirmText, 'team.removeMember')
  assert.deepEqual(vm.newCodes, { title: 'team.removeDone', name: 'Zhao', joinCode: 'NEW1', firmJoinCode: '' })
})

test('removing an admin of the head team changes both codes; an admin of another team only the team code', async () => {
  const head = await act('onRemoveMember', admin, { firm: HEAD, answer: { ok: true, joinCode: 'NEW1', firmJoinCode: 'NEW2' } })
  assert.deepEqual(head.lines, ['Lin', 'team.removeCodeNote', 'team.removeFirmCodeNote', 'team.confirmRemove'])
  assert.equal(head.vm.newCodes.joinCode, 'NEW1')
  assert.equal(head.vm.newCodes.firmJoinCode, 'NEW2')
  for (const firm of [null, { isHead: false }]) {
    assert.ok(!(await act('onRemoveMember', admin, { firm })).lines.includes('team.removeFirmCodeNote'))
  }
})

test('removing a team from the firm changes the firm code', async () => {
  const { vm, lines } = await act('onRemoveFirmTeam', { id: 't1', name: 'Team B' }, { firm: HEAD, answer: { ok: true, firmJoinCode: 'NEW2' } })
  assert.deepEqual(lines, ['Team B', 'team.removeFirmCodeNote', 'team.confirmRemoveFirmTeam'])
  assert.deepEqual(vm.newCodes, { title: 'team.removeDone', name: 'Team B', joinCode: '', firmJoinCode: 'NEW2' })
})

test('a role change speaks of the code only when an admin of the head team is demoted', async () => {
  const down = await act('onChangeRole', admin, { firm: HEAD, answer: { member: {}, firmJoinCode: 'NEW2' } })
  assert.deepEqual(down.lines, ['team.confirmChangeRole Lin', 'team.removeFirmCodeNote'])
  assert.deepEqual(down.calls[0], ['role', 'a1', 'MEMBER'])
  assert.deepEqual(down.vm.newCodes, { title: 'team.changeRole', name: 'Lin · team.roleMember', joinCode: '', firmJoinCode: 'NEW2' })
  for (const [who, firm] of [[member, HEAD], [admin, null]]) {
    const other = await act('onChangeRole', who, { firm, answer: { member: {} } })
    assert.equal(other.lines.length, 1)
    assert.equal(other.vm.newCodes, null)
  }
})

test('a server that sends no codes yet: the removal works and the list is loaded again, without the second dialog', async () => {
  for (const answer of [{ ok: true }, {}, null, { ok: true, joinCode: null, firmJoinCode: null }]) {
    const { vm, calls } = await act('onRemoveMember', admin, { firm: HEAD, answer })
    assert.equal(vm.newCodes, null)
    assert.deepEqual(calls, [['member', 'a1'], ['reload']])
  }
})

test('cancelled or refused: no codes, nothing removed', async () => {
  const cancelled = await act('onRemoveMember', member, { confirm: false, answer: { joinCode: 'NEW1' } })
  assert.deepEqual(cancelled.calls, [])
  assert.equal(cancelled.vm.newCodes, null)
  assert.equal((await act('onRemoveMember', member, { answer: new Error('refused') })).vm.newCodes, null)
})

test('open invitations of a removed or demoted admin are counted before the click, only when there are any', async () => {
  const note = 'team.removeInvitesNote 2'
  const inviter = { ...admin, openInvites: 2 }
  assert.deepEqual((await act('onRemoveMember', inviter, { firm: HEAD })).lines,
    ['Lin', 'team.removeCodeNote', 'team.removeFirmCodeNote', note, 'team.confirmRemove'])
  assert.deepEqual((await act('onChangeRole', inviter, { firm: HEAD })).lines,
    ['team.confirmChangeRole Lin', 'team.removeFirmCodeNote', note])
  assert.deepEqual((await act('onChangeRole', inviter)).lines, ['team.confirmChangeRole Lin', note], 'also outside a head team')
  assert.equal((await act('onChangeRole', { ...member, openInvites: 2 })).lines.length, 1, 'not when somebody becomes an admin')
  for (const openInvites of [undefined, null, 0]) {
    for (const name of ['onRemoveMember', 'onChangeRole']) {
      assert.ok(!(await act(name, { ...admin, openInvites })).lines.some((l) => l.includes('InvitesNote')))
    }
  }
})

test('the count of open invitations survives the usage summary, which does not carry it', async () => {
  const options = loadSfcOptions(file, {
    getAccountStatus: async () => ({ connected: true }),
    getTeam: async () => ({ team: { id: 't', name: 'T' }, members: [{ ...admin, openInvites: 2 }, member] }),
    getTeamUsageSharing: async () => ({}),
    getTeamSummary: async () => ({ members: [{ ...admin, activeDays: 3 }, { ...member, activeDays: 1 }] }),
    boardWeek: () => ({ lastWeek: null }),
  })
  const vm = makeVm(options, { $t: (k) => k })
  await vm.reload()
  assert.deepEqual(vm.members, [{ ...admin, activeDays: 3, openInvites: 2 }, { ...member, activeDays: 1 }])
  await vm.loadSummary()
  assert.equal(vm.members[0].openInvites, 2, 'also after another range or scope')
})

test('one new code and null for the other: the dialog gets text for both', async () => {
  const team = await act('onRemoveMember', member, { answer: { joinCode: 'NEW1', firmJoinCode: null } })
  assert.equal(team.vm.newCodes.firmJoinCode, '')
  const firm = await act('onRemoveFirmTeam', { id: 't1', name: 'Team B' }, { answer: { joinCode: null, firmJoinCode: 'NEW2' } })
  assert.equal(firm.vm.newCodes.joinCode, '')
})

test('the dialog lists each code it has under its own label; both removals are marked as dangerous', async () => {
  const dialog = loadSfcOptions(new URL('../../src/components/admin/TeamNewCodesDialog.vue', import.meta.url), {})
  const rows = (joinCode, firmJoinCode) => dialog.computed.rows.call({ joinCode, firmJoinCode, $t: (k) => k })
  assert.deepEqual(rows('NEW1', 'NEW2'), [{ label: 'team.joinCodeTitle', code: 'NEW1' }, { label: 'team.firmJoinCodeTitle', code: 'NEW2' }])
  assert.deepEqual(rows('', 'NEW2'), [{ label: 'team.firmJoinCodeTitle', code: 'NEW2' }])
  for (const [name, target] of [['onRemoveMember', member], ['onRemoveFirmTeam', { id: 't1', name: 'Team B' }]]) {
    assert.equal((await act(name, target)).dialog.confirmColor, 'var(--awd-danger)')
  }
})
