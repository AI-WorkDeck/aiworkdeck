// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// C47 (lane C 0.91.2 retest): after the lawyer revoked a client, 客户协作 showed 「无权访问该资源 · 重试」 with the project
// still listed, and nothing said access was withdrawn. The case library now answers reason ACCESS_REVOKED; the client
// says so, offers no 重试, and marks the project 已收回. Project chat stops polling on it too.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = (p) => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
const workspace = read('components/dd/DdClientWorkspace.vue')
const chat = read('components/dd/ClientPortalChat.vue')

function method(src, name) {
  const start = src.search(new RegExp('^    (?:async )?' + name + '\\(', 'm'))
  assert.ok(start >= 0, name)
  const end = src.indexOf('\n    },', start)
  const body = src.slice(start, end === -1 ? undefined : end + 7).trim().replace(/,$/, '')
  return new Function(`return ({${body}}).${name}`)()
}

test('C47: a revoked answer reads as withdrawn access, marks the project and offers no 重试', () => {
  const fail = method(workspace, 'fail')
  const vm = { $t: (k) => k, error: '', errorRevoked: false, revokedIds: [], selectedId: 'c1' }
  fail.call(vm, Object.assign(new Error('律师已收回你对这份案卷的访问。如需继续，请联系律师。'), { reason: 'ACCESS_REVOKED' }), 'c1')
  assert.equal(vm.error, 'ddWorkflow.client.errors.accessRevoked')
  assert.equal(vm.errorRevoked, true)
  assert.deepEqual(vm.revokedIds, ['c1'])
  fail.call(vm, new Error('无权访问该资源'))
  assert.equal(vm.error, '无权访问该资源')
  assert.equal(vm.errorRevoked, false, 'other errors keep their 重试')
  assert.match(workspace, /<button v-if="!errorRevoked" type="button" class="text-button" @click="load">\{\{ \$t\('ddWorkflow\.retry'\) \}\}<\/button>/)
  assert.match(workspace, /revokedIds\.includes\(c\.id\) \? ' ' \+ \$t\('ddWorkflow\.client\.accessRevokedTag'\) : ''/)
})

test('C47: project chat treats ACCESS_REVOKED as a refusal (stops polling) and words it', () => {
  assert.match(chat, /const REFUSALS = new Set\(\[[^\]]*'ACCESS_REVOKED'/)
  assert.match(chat, /if \(e\?\.reason === 'ACCESS_REVOKED'\) return this\.\$t\('ddWorkflow\.client\.errors\.accessRevoked'\)/)
})

test('C47: both strings exist in every locale', async () => {
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  for (const locale of readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))) {
    const src = readFileSync(new URL(locale + '/ddWorkflow.js', dir), 'utf8')
    assert.match(src, /"?accessRevoked"?\s*:/, locale)
    assert.match(src, /"?accessRevokedTag"?\s*:/, locale)
  }
})

// C47 follow-ups (real-UI check 11-29): after the refusal the desktop still showed the loaded checklist with its upload
// area, the portal chat's message box stayed usable, and 「（已收回）」 was cut off in the narrow project selector.
test('C47: a revoked answer for the selected project clears its checklist and offers only 移除本机连接', () => {
  const fail = method(workspace, 'fail')
  const vm = { $t: (k) => k, error: '', errorRevoked: false, revokedIds: [], selectedId: 'c1', requests: [{ id: 5 }], requestId: 5 }
  fail.call(vm, Object.assign(new Error('x'), { reason: 'ACCESS_REVOKED' }), 'c1')
  assert.deepEqual(vm.requests, [])
  assert.equal(vm.requestId, null)
  const other = { ...vm, revokedIds: [], requests: [{ id: 7 }], requestId: 7, selectedId: 'c2' }
  fail.call(other, Object.assign(new Error('x'), { reason: 'ACCESS_REVOKED' }), 'c1')
  assert.equal(other.requestId, 7, 'another project keeps its checklist')
  assert.match(workspace, /selectedRevoked\(\) \{ return this\.revokedIds\.includes\(this\.selectedId\) \}/)
  // the main pane shows the message and the remove button before any checklist / chat branch
  assert.match(workspace, /<div v-if="selectedRevoked" class="empty detail-empty revoked-detail" role="alert">[\s\S]{0,400}@click="leave"[\s\S]{0,200}<ClientPortalChat v-else-if=/)
  assert.match(workspace, /class="main-tabs"/)
  assert.match(workspace, /v-if="portalChatEnabled && !selectedRevoked" class="main-tabs"/)
})

test('C47: the revoked state is visible next to the project selector without opening it', () => {
  assert.match(workspace, /<span v-if="selectedRevoked" class="revoked-tag">\{\{ \$t\('ddWorkflow\.client\.accessRevokedTag'\) \}\}<\/span>/)
})

test('C47: checklist and chat report ACCESS_REVOKED to the workspace at once; chat hides its composer', () => {
  const checklist = read('components/dd/DdClientChecklist.vue')
  assert.match(checklist, /emits: \['busy-change', 'access-revoked'\]/)
  assert.match(checklist, /if \(e\?\.reason === 'ACCESS_REVOKED'\) this\.\$emit\('access-revoked', e\)/)
  assert.match(chat, /emits: \['access-revoked'\]/)
  assert.match(chat, /if \(e\?\.reason === 'ACCESS_REVOKED'\) this\.\$emit\('access-revoked', e\)/)
  assert.match(chat, /<form v-if="conversationId && !stopped" class="chat-compose"/)
  assert.match(workspace, /@access-revoked="\(e\) => fail\(e, selected\.id\)"[\s\S]{0,40}/)
  assert.equal((workspace.match(/@access-revoked="\(e\) => fail\(e, selected\.id\)"/g) || []).length, 2, 'chat and checklist both wired')
})
