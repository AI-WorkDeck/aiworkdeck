// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// item 6 (rc-0.94.0): avatars fell back to 'U', or to '1' from a masked phone. Only a real name gives
// an initial; otherwise the avatar shows a neutral person icon (AvatarInitial.vue).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { avatarInitial } from '../../src/utils/textInitial.js'
import { pickAuthorName, needsAuthorPrompt } from '../../src/utils/editorAuthor.js'

test('real names give their initial', () => {
  assert.equal(avatarInitial('lu zhiwei'), 'L')
  assert.equal(avatarInitial('  陆知微 '), '陆')
})

test('no name, contact identifiers and placeholders give no initial', () => {
  for (const v of ['', null, undefined, '   ', '138****8000', '13800138000', 'l*****@example.com', 'a@b.co', 'Local user', '本机用户']) {
    assert.equal(avatarInitial(v), '', String(v))
  }
})

test('a masked-phone-only account is asked once for a redline name', () => {
  const resolved = pickAuthorName({ displayName: '138****8000' })
  assert.equal(resolved, '')
  assert.equal(needsAuthorPrompt({ override: '', resolvedName: resolved, dismissed: false }), true)
})

test("no avatar falls back to a literal 'U' any more", () => {
  const files = [
    'components/admin/AdminPane.vue', 'components/userprofile/PersonalSettingsPanel.vue',
    'components/account/AccountEntry.vue', 'components/InviteMemberDialog.vue',
    'components/collab/CollabDialog.vue', 'pages/project-overview/project-overview.vue', 'pages/newproject/index.vue', 'components/project-list/ProjectListPane.vue',
  ]
  for (const f of files) {
    const src = readFileSync(new URL('../../src/' + f, import.meta.url), 'utf8')
    assert.doesNotMatch(src, /\|\|\s*'U'/, f)
    assert.match(src, /<AvatarInitial\b/, f)
  }
})
