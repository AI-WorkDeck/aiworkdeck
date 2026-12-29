// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2054 (item 6): one account showed one name in the avatar, another (the email) in the top bar
// and Settings, and a third on tracked changes. One rule (personalName) now decides what counts as a
// name on every own-identity surface, with one localized fallback.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { personalName, PLACEHOLDER_AUTHOR_NAMES, createAuthorNameResolver } from '../../src/utils/editorAuthor.js'
import { versionAuthorLabel } from '../../src/utils/versionAuthor.js'

const src = (p) => readFileSync(new URL(`../../src/${p}`, import.meta.url), 'utf8')

test('real names pass through trimmed', () => {
  assert.equal(personalName('  QA Neo Tester '), 'QA Neo Tester')
  assert.equal(personalName('陆知微'), '陆知微')
  assert.equal(personalName('北京某某律师事务所'), '北京某某律师事务所')
})

test('emails, phones (masked or not), placeholders and blanks are not names', () => {
  for (const v of ['', null, undefined, '  ', 'qa.neo@example.com', 'l*****@example.com',
    '13800138000', '138****8000', '+86 138 0013 8000', ...PLACEHOLDER_AUTHOR_NAMES]) {
    assert.equal(personalName(v), '', String(v))
  }
})

// dev-board#2267: aligned with aiworkdeck-mobile contract/fixtures/personal-name.json (#215):
// ASCII, full-width, Arabic-Indic, Persian, Devanagari and Thai digits, plus JS \s and U+0085.
test('db#2267: mobile personal-name fixture parity (non-ASCII digits and Unicode spaces)', () => {
  const cases = [
    ['Lin Wei', 'Lin Wei', 'real name'],
    ['  陈敏  ', '陈敏', 'trimmed'],
    ['', '', 'blank'],
    [null, '', 'missing'],
    ['13800001234', '', 'mainland phone'],
    ['138****1234', '', 'masked phone'],
    ['+1 (415) 555-0100', '', 'formatted intl phone'],
    ['lawyer@example.com', '', 'email'],
    ['l*****@example.com', '', 'masked email'],
    ['Local user', '', 'desktop placeholder (en)'],
    ['本机用户', '', 'desktop placeholder (zh-Hans)'],
    ['Room 1208', 'Room 1208', 'short digits inside a name stay'],
    ['007', '007', 'fewer than 7 digits is not a phone'],
    ['138\u30000000\u30001234', '', 'phone typed with ideographic spaces (CJK IME)'],
    ['138\u00a00000\u00a01234', '', 'phone with no-break spaces'],
    ['\ufeff13800001234', '', 'leading byte-order mark is trimmed'],
    ['13800001234\u0085', '', 'trailing next-line character is trimmed'],
    ['\uff11\uff13\uff18\uff10\uff10\uff10\uff10\uff11\uff12\uff13\uff14', '', 'full-width digits'],
    ['\uff11\uff13\uff18****\uff11\uff12\uff13\uff14', '', 'masked full-width digits'],
    ['\u0660\u0661\u0662\u0663\u0664\u0665\u0666\u0667\u0668\u0669', '', 'Arabic-Indic digits'],
    ['\u06f0\u06f1\u06f2\u06f3\u06f4\u06f5\u06f6\u06f7\u06f8\u06f9', '', 'Persian digits'],
    ['\u0966\u0967\u0968\u0969\u096a\u096b\u096c\u096d\u096e\u096f', '', 'Devanagari digits'],
    ['\u0e51\u0e52\u0e53\u0e54\u0e55\u0e56\u0e57\u0e58', '', 'Thai digits'],
    ['a\u3000b@example.com', 'a\u3000b@example.com', 'a space inside is not an email'],
    ['\u5f20\u4e0913800001234', '\u5f20\u4e0913800001234', 'a name with digits stays'],
    ['Lin Wei \ud83d\ude00', 'Lin Wei \ud83d\ude00', 'emoji stay'],
    ['\u0085Local user\u0085', '', 'placeholder surrounded by U+0085'],
    ['\u0085Lin Wei\u0085', 'Lin Wei', 'real name trimmed of U+0085'],
  ]
  for (const [input, expected, why] of cases) {
    assert.equal(personalName(input), expected, why)
  }
})

test('every localized "Local user" the backend can return is a placeholder', () => {
  const java = readFileSync(new URL('../../../backend/src/main/java/com/checkba/service/LocalIdentityService.java', import.meta.url), 'utf8')
  const block = java.slice(java.indexOf('LOCAL_DISPLAY_NAMES = '), java.indexOf('SELECTED_KEY = '))
  const names = [...block.matchAll(/Map\.entry\("[a-zA-Z-]+", "([^"]+)"\)/g)].map((m) => m[1])
  assert.ok(names.length >= 18, `parsed ${names.length} backend names`)
  for (const n of [...names, '本机用户', '本機用戶']) assert.ok(PLACEHOLDER_AUTHOR_NAMES.includes(n), n)
})

test('own-name surfaces render through personalName with the same fallback', () => {
  assert.match(src('components/account/AccountEntry.vue'), /personalName\(this\.displayName\) \|\| this\.\$t\('account\.defaultUserName'\)/)
  const admin = src('components/admin/AdminPane.vue')
  assert.match(admin, /\{\{ shownName\(userInfo\.displayName\) \}\}/)
  assert.match(admin, /\{\{ shownName\(account\.displayName\) \}\}/)
  assert.match(admin, /personalName\(name\) \|\| this\.\$t\('account\.defaultUserName'\)/)
  assert.match(src('components/userprofile/PersonalSettingsPanel.vue'), /personalName\(userInfo\.displayName\) \|\| \$t\('account\.defaultUserName'\)/)
})

test('a rename refreshes the account card too', () => {
  const admin = src('components/admin/AdminPane.vue')
  const handler = admin.slice(admin.indexOf('this._onIdentityUpdated = () => {'), admin.indexOf("uni.$on('awd:identity-updated', this._onIdentityUpdated)"))
  assert.match(handler, /this\.loadAccount\(\)/)
})

test('nickname, redline name and the editor prompt refuse emails and phones', () => {
  const panel = src('components/userprofile/PersonalSettingsPanel.vue')
  assert.equal((panel.match(/account\.nicknameNotAName/g) || []).length, 2)
  assert.match(src('components/LibreOfficeEditor.vue'), /!personalName\(next\)\) \{ this\.authorPromptError = this\.\$t\('account\.nicknameNotAName'\)/)
})

test('a stored redline override that is an email is ignored', () => {
  const r = createAuthorNameResolver({
    readCached: () => ({ displayName: 'QA Neo Tester' }),
    fetchRemote: async () => null,
    readOverride: () => 'qa.neo@example.com',
  })
  assert.equal(r.current(), 'QA Neo Tester')
})

test('db#2167: masked identifiers never name anyone in shared or outgoing text', () => {
  for (const f of ['components/InviteMemberDialog.vue', 'components/collab/CollabDialog.vue']) {
    assert.match(src(f), /const inviter = personalName\(this\.inviterName\)/, f)
  }
  const collab = src('components/collab/CollabDialog.vue')
  assert.match(collab, /personalName\(m\.displayName\) \|\| \$t\('version\.unnamedColleague'\)/)
  assert.match(collab, /personalName\(m\.displayName\) \|\| \$t\('version\.unnamedClient'\)/)
  assert.doesNotMatch(src('components/client-agent/ClientAgentBuilder.vue'), /name: remote\.publishedBy \|\|/)
  assert.match(src('pages/project-overview/project-overview.vue'), /owner && personalName\(owner\.displayName \|\| owner\.nickname\)/)
  assert.match(src('components/version/CommitHistoryTab.vue'), /personalName\(e\.authorName\)/)
  // dev-board#2054 (0.94.1 RC row 4): the label needs the whole row (self), not just the name
  const tl = src('components/version/VersionTimeline.vue')
  assert.match(tl, /authorLabel\(group\.head\)/)
  assert.match(tl, /authorLabel\(dv\)/)
  assert.match(src('components/version/VersionNodeDetail.vue'), /authorLabel\(version\)/)
  for (const f of ['components/version/VersionTimeline.vue', 'components/version/VersionNodeDetail.vue']) {
    assert.match(src(f), /versionAuthorLabel\(e, /, f)
  }
  assert.match(src('components/project-home/ProjectNextPane.vue'), /personalName\(task\.assigneeName\)/)
  assert.match(src('components/VariablePanel.vue'), /personalName\(it\.creatorName\)/)
})

test('db#2054: your own versions are "you", never "colleague"; nobody is named by a phone or email', () => {
  const t = (k, p) => ({ 'account.defaultUserName': '用户', 'version.unnamedColleague': '同事', 'version.authorYou': `${p && p.name}（你）` })[k]
  assert.equal(versionAuthorLabel({ authorName: '138****8000', self: true }, t), '用户（你）')
  assert.equal(versionAuthorLabel({ authorName: 'qa.neo@example.com', self: true }, t), '用户（你）')
  assert.equal(versionAuthorLabel({ authorName: '陆知微', self: true }, t), '陆知微（你）')
  assert.equal(versionAuthorLabel({ authorName: '律师乙', self: false }, t), '律师乙')
  assert.equal(versionAuthorLabel({ authorName: '139****0000', self: false }, t), '同事')
  assert.equal(versionAuthorLabel({ authorName: '139****0000' }, t), '同事')
})
