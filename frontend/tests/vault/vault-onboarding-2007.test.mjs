// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2007: first-run guided flow that turns a folder of files into an organised vault.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import {
  onboardingStage, costText, kindRows, skipReasonKey, progressOf, revealStats, failedItems, askAiPrompt, placeText, askDestination,
} from '../../src/components/vault/vaultOnboarding.js'
import { vaultTabMethods } from '../../src/pages/project-overview/vaultTab.js'

const t = (k, p) => (p ? `${k}${JSON.stringify(p)}` : k)

test('stage follows the job: none → ask, running/paused → progress, done → reveal', () => {
  assert.equal(onboardingStage(null), 'ask')
  assert.equal(onboardingStage({ status: 'running' }), 'progress')
  assert.equal(onboardingStage({ status: 'paused' }), 'progress')
  assert.equal(onboardingStage({ status: 'done' }), 'reveal')
})

test('cost estimate is shown in the site currency, rounded up, never as a false zero', () => {
  assert.equal(costText({ currency: 'CNY', amount: 0.1234, channel: 'platform' }, t), 'vault.obCostAbout{"amount":"¥0.13"}')
  assert.equal(costText({ currency: 'CNY', amount: 0.001, channel: 'platform' }, t), 'vault.obCostUnder{"amount":"¥0.01"}')
  assert.equal(costText({ currency: 'USD', amount: 1.5, channel: 'byok' }, t), 'vault.obCostAbout{"amount":"$1.50"}')
  assert.equal(costText({ currency: 'USD', amount: 0, channel: 'local' }, t), 'vault.obCostFree')
  assert.equal(costText({ currency: 'USD', amount: 0, channel: 'own' }, t), 'vault.obCostOwn')
  assert.equal(costText(null, t), '')
})

test('an unknown price is said in words in every language, never shown as a small amount (dev-board#2837)', async () => {
  assert.equal(costText({ currency: 'CNY', amount: null, channel: 'platform' }, t), 'vault.obCostUnknown')
  assert.equal(costText({ currency: 'USD', channel: 'byok' }, t), 'vault.obCostUnknown')
  const locales = new URL('../../src/locales/', import.meta.url)
  const names = readdirSync(locales).filter((n) => /^[a-z]{2}-[A-Z]{2}$/.test(n))
  assert.equal(names.length, 20)
  for (const n of names) {
    const text = (await import(new URL(`${n}/vault.js`, locales))).default.obCostUnknown
    assert.ok(text && !/[{}]/.test(text), n)
  }
})

test('file kinds are listed in a fixed order with counts', () => {
  assert.deepEqual(kindRows({ text: 2, word: 14, pdf: 8 }), [
    { kind: 'word', key: 'vault.obKindWord', count: 14 },
    { kind: 'pdf', key: 'vault.obKindPdf', count: 8 },
    { kind: 'text', key: 'vault.obKindText', count: 2 },
  ])
  assert.deepEqual(kindRows({}), [])
})

test('every skip / failure reason has its own text', () => {
  for (const r of ['unsupported', 'too_large', 'limit', 'protected', 'no_text', 'read_failed', 'ai_failed', 'write_failed']) {
    assert.match(skipReasonKey(r), /^vault\.obReason[A-Z]/, r)
  }
  assert.equal(skipReasonKey('???'), 'vault.obReasonOther')
})

test('progress counts only files that are being organised', () => {
  const job = {
    status: 'running', phase: 'reading', total: 4, read: 1,
    items: [
      { name: 'a.docx', state: 'read' }, { name: 'b.pdf', state: 'pending' },
      { name: 'c.txt', state: 'skipped', reason: 'no_text' }, { name: 'd.txt', state: 'pending' },
      { name: 'x.xlsx', state: 'skipped', reason: 'unsupported' },
    ],
  }
  const p = progressOf(job)
  assert.equal(p.done, 2) // read + no_text counted as handled
  assert.equal(p.total, 4)
  assert.equal(p.percent, 50)
  assert.equal(p.current, 'b.pdf')
  assert.equal(p.phaseKey, 'vault.obPhaseReading')
  assert.equal(progressOf({ status: 'running', phase: 'writing', total: 4, read: 4, written: 1, items: [] }).phaseKey, 'vault.obPhaseWriting')
})

test('reveal shows notes, topics and links; failures listed with reasons', () => {
  const job = {
    status: 'done', written: 24, links: 31, folders: [{ name: '合同范本', count: 9 }, { name: '劳动争议', count: 6 }],
    items: [
      { name: 'a.docx', state: 'written' },
      { name: 'scan.pdf', state: 'skipped', reason: 'no_text' },
      { name: 'q.xlsx', state: 'skipped', reason: 'unsupported' },
      { name: 'b.docx', state: 'failed', reason: 'ai_failed' },
    ],
  }
  assert.deepEqual(revealStats(job), { notes: 24, topics: 2, links: 31 })
  assert.deepEqual(failedItems(job).map((i) => [i.name, i.reasonKey]), [
    ['scan.pdf', 'vault.obReasonNoText'], ['q.xlsx', 'vault.obReasonUnsupported'], ['b.docx', 'vault.obReasonAiFailed'],
  ])
})

test('the "ask the AI" next step names a real note from the vault', () => {
  assert.equal(askAiPrompt('合同范本/股权转让协议范本.md', t), 'vault.obAskPrompt{"title":"股权转让协议范本"}')
  assert.equal(askAiPrompt('', t), 'vault.obAskPromptGeneric')
})

test('openVaultTab({ onboarding }) opens the vault tab and asks it to show the guided flow', () => {
  const vm = {
    ...vaultTabMethods, leftFiles: [], rightFiles: [], splitMode: false, focusedPane: 'left',
    $t: (k) => k, $nextTick: (f) => f && f(), triggerWorkbenchResize() {},
  }
  vm.openVaultTab({ onboarding: true })
  assert.equal(vm.leftFiles.length, 1)
  assert.equal(vm.leftFiles[0].vaultTarget.onboarding, true)
  assert.ok(vm.leftFiles[0].vaultTarget.token)
  vm.openVaultTab({ onboarding: true })
  assert.equal(vm.leftFiles.length, 1)
  assert.equal(vm.leftFiles[0].vaultTarget.onboarding, true)
})

const ws = readFileSync(new URL('../../src/components/vault/VaultWorkspace.vue', import.meta.url), 'utf8')
const setting = readFileSync(new URL('../../src/components/settings/VaultLocationSetting.vue', import.meta.url), 'utf8')
const flow = readFileSync(new URL('../../src/components/vault/VaultOnboarding.vue', import.meta.url), 'utf8')

test('entry points: empty vault screen and the settings card both ask "do you already have a vault?"', () => {
  assert.match(ws, /<VaultOnboarding\b/)
  assert.match(setting, /vault\.obAskTitle/)
  assert.match(setting, /openVaultOnboarding/)
  assert.match(flow, /vault\.obAskTitle/)
  assert.match(flow, /vault\.obHaveVault/)
  assert.match(flow, /vault\.obNoVault/)
})

test('the guided flow never shows engineering jargon in its Chinese copy', () => {
  const zh = readFileSync(new URL('../../src/locales/zh-CN/vault.js', import.meta.url), 'utf8')
  const ob = zh.split('\n').filter((l) => /^\s+ob[A-Z]/.test(l))
  assert.ok(ob.length > 20, 'onboarding strings present')
  for (const line of ob) {
    assert.doesNotMatch(line, /Markdown|\.md|索引|index|JSON|token|API/i, line)
    // Obsidian is named only as an example for people who already have a vault
    if (!/^\s+obHaveVaultHint:/.test(line)) assert.doesNotMatch(line, /Obsidian/i, line)
  }
})

test('the destination of the notes is shown, and asked for when it changed or was never recorded (dev-board#2669)', () => {
  const team = { team: true, name: 'Acme', number: 3 }
  const mine = { team: false, name: '', number: 2 }
  assert.equal(placeText(team, t), 'vault.obPlaceTeam{"name":"Acme"}')
  assert.equal(placeText(mine, t), 'vault.obPlacePersonal')
  assert.match(askDestination({ destination: mine, current: team }, t), /^vault\.obAskOther.*obPlacePersonal.*obPlaceTeam/)
  assert.match(askDestination({ destination: null, current: team }, t), /^vault\.obAskUnknown.*obPlaceTeam/)
  const vue = readFileSync(new URL('../../src/components/vault/VaultOnboarding.vue', import.meta.url), 'utf8')
  const resume = vue.slice(vue.indexOf('async resume()'), vue.indexOf('render(content)'))
  assert.ok(resume.indexOf('destinationChanged') > 0 && resume.indexOf('showDialog') < resume.indexOf('resumeVaultOnboarding('), 'asked before going on')
  // the button says what it does, and the safe one has the focus
  assert.match(resume, /current\.team \? 'vault\.obSaveTeam' : 'vault\.obSavePersonal'/)
  assert.match(resume, /danger: true/)
  assert.match(vue, /startVaultOnboarding\(this\.scan\.source, this\.scan\.destination && this\.scan\.destination\.number\)/)
})
