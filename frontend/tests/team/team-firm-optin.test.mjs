// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../../src/components/admin/TeamPanel.vue', import.meta.url), 'utf8')
function method(name, dependencies = {}) {
  const start = Math.max(source.indexOf(`    async ${name}(`), source.indexOf(`    ${name}(`))
  assert.ok(start > 0, name)
  let i = source.indexOf('{', start), depth = 0
  for (; i < source.length; i++) {
    if (source[i] === '{') depth++
    else if (source[i] === '}' && --depth === 0) break
  }
  return new Function(...Object.keys(dependencies), `return {${source.slice(start, i + 1)}}`)(...Object.values(dependencies))[name]
}

test('revoked consent hides every statistics view while keeping the member roster', () => {
  const vm = {
    firmOptInRequired: true, sharing: { firmOptIn: { enabled: false } },
    summary: { kpi: { activeMinutes: 120 }, projects: [{ minutes: 120 }], teams: [{ activeMinutes: 120 }] },
  }
  vm.workloadBoardVisible = method('workloadBoardVisible').call(vm)
  assert.equal(vm.workloadBoardVisible, false)
  assert.equal(method('hasSummary').call(vm), false)
  assert.deepEqual(method('projects').call(vm), [])
  assert.deepEqual(method('firmTeamRows').call(vm), [])
  assert.match(source, /<template v-if="workloadBoardVisible">\s*<text class="col">\{\{ m\.activeDays/)
})

test('another manager revokes consent: the open member panel refreshes its switch and removes old statistics', async () => {
  const data = { team: { id: 't', workloadBoardEnabled: false }, members: [{ accountId: 'member' }] }
  const vm = {
    connected: true, team: { id: 't', workloadBoardEnabled: true }, myRole: 'MEMBER',
    sharing: { firmOptIn: { required: true, enabled: true } }, firmOptInRequired: true,
    summary: { kpi: { activeMinutes: 120 } }, lastWeekMembers: [{ activeMinutes: 120 }],
    renameDraft: 'unfinished name',
    async loadSharing() { this.sharing.firmOptIn.enabled = false },
    async loadSummary() { assert.fail('no summary request while consent is off') },
  }
  await method('refreshMembership', { getTeam: async () => data }).call(vm)
  assert.equal(vm.sharing.firmOptIn.enabled, false)
  assert.equal(vm.summary, null)
  assert.equal(vm.lastWeekMembers, null)
  assert.deepEqual(vm.members, data.members)
  assert.equal(vm.renameDraft, 'unfinished name')
})

test('a legacy website without the consent field also clears the previous open board', async () => {
  const vm = {
    connected: true, team: { id: 't', workloadBoardEnabled: true },
    sharing: { firmOptIn: { required: true, enabled: true } }, firmOptInRequired: true,
    summary: { kpi: { activeMinutes: 120 } }, lastWeekMembers: [],
    async loadSharing() { this.sharing.firmOptIn.enabled = false },
    async loadSummary() { assert.fail('legacy website must not provide historical statistics') },
  }
  await method('refreshMembership', { getTeam: async () => ({ team: { id: 't' } }) }).call(vm)
  assert.equal(vm.summary, null)
  assert.equal(vm.sharing.firmOptIn.enabled, false)
})

test('a manager enables the board elsewhere: the member panel fetches the newly available statistics', async () => {
  let loaded = 0
  const vm = {
    connected: true, team: { id: 't', workloadBoardEnabled: false },
    sharing: { firmOptIn: { required: true, enabled: false } }, firmOptInRequired: true,
    async loadSharing() { this.sharing.firmOptIn.enabled = true },
    async loadSummary() { loaded++ },
  }
  await method('refreshMembership', { getTeam: async () => ({ team: { id: 't', workloadBoardEnabled: true } }) }).call(vm)
  assert.equal(vm.sharing.firmOptIn.enabled, true)
  assert.equal(loaded, 1)
})

test('closed board never requests summary or last-week statistics', async () => {
  const vm = {
    firmOptInRequired: true, sharing: { firmOptIn: { enabled: false } },
    summary: { kpi: { activeMinutes: 120 } }, lastWeekMembers: [], scope: 'team', range: 7,
    loadLastWeekMembers() { assert.fail('no last-week request while closed') },
  }
  await method('loadSummary', {
    getTeamSummary: async () => assert.fail('no summary request while closed'),
    boardWeek: () => ({ lastWeek: true }),
  }).call(vm)
  assert.equal(vm.summary, null)
  assert.equal(vm.lastWeekMembers, null)
})

for (const name of ['loadSummary', 'loadLastWeekMembers']) {
  test(`${name}: a response started before revocation cannot restore statistics`, async () => {
    let finish
    const response = new Promise(resolve => { finish = resolve })
    const roster = [{ accountId: 'member' }]
    const vm = {
      firmOptInRequired: true, sharing: { firmOptIn: { enabled: true } },
      summary: null, lastWeekMembers: null, members: roster, scope: 'team', range: 7,
      loadLastWeekMembers() { assert.fail('no follow-up request after revocation') },
    }
    const pending = method(name, { getTeamSummary: () => response, boardWeek: () => ({ lastWeek: true }) }).call(vm)
    vm.sharing.firmOptIn.enabled = false
    finish({ kpi: { activeMinutes: 120 }, members: [{ accountId: 'member', activeMinutes: 120 }] })
    await pending
    assert.equal(vm.summary, null)
    assert.equal(vm.lastWeekMembers, null)
    assert.deepEqual(vm.members, roster)
  })
}

test('offline (loadError): reload still loads local sharing state and loadError UI keeps the switch (small #4)', async () => {
  let sharingLoaded = 0
  const vm = {
    connected: false,
    loadError: false,
    async loadSharing() { sharingLoaded++ },
    async loadSummary() { assert.fail('no summary request when getTeam fails') },
  }
  await method('reload', {
    getAccountStatus: async () => ({ connected: true }),
    getTeam: async () => { throw new Error('offline') },
  }).call(vm)
  assert.equal(vm.loadError, true)
  assert.equal(sharingLoaded, 1, '断网时仍须读取本机共享开关状态')
  const errBranch = source.slice(source.indexOf('v-else-if="loadError"'), source.indexOf('v-else-if="!team"'))
  assert.match(errBranch, /@change="onToggleSharing"/, '断网态必须保留本机共享开关，成员可随时关闭')
})

test('board off shows boardOffEmpty and hides empty Projects card; disabling board confirms retention (small #1 & item 6)', () => {
  assert.match(source, /workloadBoardVisible \? 'team\.emptyData' : 'team\.boardOffEmpty'/)
  assert.match(source, /<view v-if="workloadBoardVisible" class="section-card">\s*<view class="section-header">\s*<text class="section-title">\{\{ \$t\('team\.projectsTitle'\) \}\}/)
  assert.match(source, /team\.confirmDisableWorkloadBoard/)
  assert.match(source, /team\.hoursBasisNote/)
})

test('EN copy fixes "Until they do" and week board hours column has room for EN header (small #2 & #3)', () => {
  const en = readFileSync(new URL('../../src/locales/en-US/team.js', import.meta.url), 'utf8')
  assert.ok(!en.includes('Until it does'), 'EN grammar fix: Until they do')
  assert.ok(en.includes('Until they do'))
  const board = readFileSync(new URL('../../src/components/admin/TeamWeekBoard.vue', import.meta.url), 'utf8')
  assert.match(board, /\.wcol-hours\s*\{\s*flex:\s*0 0 116px;\s*white-space:\s*nowrap;\s*\}/)
  assert.match(board, /team\.weekBandNoData/)
})
