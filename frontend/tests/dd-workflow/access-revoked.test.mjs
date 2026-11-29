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
