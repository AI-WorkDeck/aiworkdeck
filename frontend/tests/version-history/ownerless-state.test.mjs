// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 负责人注销之后（dev-board#2715）：顶栏、版本面板、协作弹窗三处说同一句话。
// 改动交不上去不是网络问题，也不会自己好，所以要说清楚存在哪、谁能让它继续。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { ownerlessText, withoutOwner } from '../../src/utils/projectHandover.js'

const read = (f) => readFileSync(new URL('../../src/' + f, import.meta.url), 'utf8')
const fn = (src, name, deps = {}) => {
  const start = src.search(new RegExp('^    ' + name + '\\(', 'm'))
  assert.ok(start >= 0, name)
  const code = src.slice(start, src.indexOf('\n    },', start) + 6)
  return vm.runInNewContext(`({${code}}).${name}`, deps)
}
const deps = { remoteAheadText: () => 'ahead', ownerlessText, withoutOwner, collabAgeText: () => '', unreachableText: (s) => s }
const page = read('pages/project-overview/project-overview.vue')
const surfaces = {
  顶栏: (cloud, o) => {
    const v = { $t: (k) => k, documentMergeState: {}, collabFresh: true, collabRetryQueued: !!o.queued, versionUnsaved: !!o.working, collabCloud: cloud }
    return [fn(page, 'collabStateText', deps).call(v), fn(page, 'collabTone', deps).call(v)]
  },
  版本面板: (cloud, o) => bar(read('components/version/CloudSyncBar.vue'), cloud, o),
  协作弹窗: (cloud, o) => bar(read('components/collab/CollabDialog.vue'), cloud, o),
}
function bar(src, cloud, o) {
  const v = { $t: (k) => k, conflictPending: false, working: !!o.working, queued: !!o.queued, cloud }
  return [fn(src, 'stateText', deps).call(v), /yellow|amber/.test(fn(src, 'stateClass', deps).call(v)) ? 'amber' : 'other']
}
const say = (name, more = {}, o = {}) => surfaces[name]({ linked: true, ownerState: 'OWNERLESS', canClaim: false, ...more }, o)

for (const name of Object.keys(surfaces)) {
  test(`${name}：有改动没交上去就说「已保存在此电脑」，能接手的人多一句`, () => {
    for (const [more, o] of [[{ pendingUpload: true }, {}], [{}, { working: true }], [{ pendingUpload: true }, { queued: true }]]) {
      assert.deepEqual(say(name, more, o), ['projectHandover.unsynced', 'amber'])
      assert.deepEqual(say(name, { ...more, canClaim: true }, o), ['projectHandover.unsynced · projectHandover.unsyncedClaim', 'amber'])
    }
  })
  test(`${name}：没有改动只说需要新的负责人，不亮绿灯`, () => {
    assert.deepEqual(say(name), ['projectHandover.needsOwner', 'amber'])
  })
  test(`${name}：归属还在核对时说改动存在本机，不提接手`, () => {
    for (const canClaim of [false, true]) {
      assert.deepEqual(say(name, { ownerState: 'UNVERIFIED', canClaim, pendingUpload: true }), ['projectHandover.checkingUnsynced', 'amber'])
      assert.deepEqual(say(name, { ownerState: 'UNVERIFIED', canClaim }), ['projectHandover.checking', 'amber'])
    }
    assert.equal(say(name, { ownerState: 'UNVERIFIED', remoteAhead: true })[0], 'ahead')
  })
  test(`${name}：连不上、还有同事的稿没取时先说那个；有负责人的项目照旧`, () => {
    assert.doesNotMatch(say(name, { offline: true })[0], /projectHandover/)
    assert.equal(say(name, { remoteAhead: true })[0], 'ahead')
    for (const ownerState of [undefined, 'ACTIVE']) assert.doesNotMatch(say(name, { ownerState, pendingUpload: true })[0], /projectHandover/)
  })
}

test('只读成员先说只读：他的改动本来就交不上去，不能说成「尚未同步」', () => {
  for (const name of ['顶栏', '协作弹窗']) assert.equal(say(name, { myRole: 'READ_ONLY', pendingUpload: true })[0], 'version.readOnlyMemberState')
})
