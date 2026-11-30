// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// C45 (D2 audit 11-29 + lane C 0.91.2 retest): 「邀请客户」 opened the invite dialog on 所里同事, and with no client yet
// the rail's 「这份案卷的客户（0）」 opened 案件参与人, where no access code can be issued. Both now land on the 客户 tab.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const read = (p) => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
const dialog = read('components/InviteMemberDialog.vue')
const page = read('pages/project-overview/project-overview.vue')

function watcher(name) {
  const watchAt = dialog.indexOf('\n  watch: {')
  const rel = dialog.slice(watchAt).search(new RegExp('^    ' + name + '\\(', 'm'))
  const start = rel < 0 ? -1 : watchAt + rel
  assert.ok(start >= 0, name)
  const end = dialog.indexOf('\n    },', start)
  return vm.runInNewContext(`({${dialog.slice(start, end + 7).trim().replace(/,$/, '')}}).${name}`, {})
}

test('C45: the invite dialog opens on the 客户 tab when asked, once that tab can show', () => {
  assert.match(dialog, /initialTab: \{\s*type: String,\s*default: 'MEMBER'/)
  const onShowClientTab = watcher('showClientTab')
  const v = { activeTab: 'MEMBER', _wantClientTab: true }
  onShowClientTab.call(v, false)
  assert.equal(v.activeTab, 'MEMBER', 'not before the client tab exists')
  onShowClientTab.call(v, true)
  assert.equal(v.activeTab, 'CLIENT')
  assert.equal(v._wantClientTab, false)
  const w = { activeTab: 'MEMBER', _wantClientTab: false }
  onShowClientTab.call(w, true)
  assert.equal(w.activeTab, 'MEMBER', 'a normal open stays on 所里同事')
})

test('C45: 「邀请客户」 and an empty 「这份案卷的客户（0）」 open the 客户 tab', () => {
  assert.match(page, /:initial-tab="inviteInitialTab"/)
  assert.equal((page.match(/@invite-client="openInviteClient"/g) || []).length, 2)
  assert.match(page, /@click\.stop="projectClientCount \? openCollab\('people'\) : openInviteClient\(\)"/)
})

// Lane C 0.91.2 retest: after 撤销访问 (or 移出) in 案件参与人 the rail still said 「这份案卷的客户（1）」 until reload.
// The dialog tells the page the member list changed, and the page re-reads it.
test('C45: revoking a client or removing a member refreshes the page\'s member list (the rail count)', () => {
  const collab = read('components/collab/CollabDialog.vue')
  assert.match(collab, /emits: \[[^\]]*'members-changed'/)
  for (const fn of ['onRevokeClient', 'onRemoveMember']) {
    const start = collab.indexOf(`    ${fn}(m) {`)
    const body = collab.slice(start, collab.indexOf('\n    },', start))
    assert.match(body, /this\.\$emit\('members-changed'\)/, fn)
  }
  assert.match(page, /@members-changed="loadProjectMembers"/)
})
