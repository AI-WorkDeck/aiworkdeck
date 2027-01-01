// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as reviewTaskUtils from '../../src/utils/reviewTask.js'
import { extractParties, shortPartyName, guessOurParty, reviewOutputName, partyOptionLabel, buildReviewPrompt, isReviewableDoc } from '../../src/utils/reviewTask.js'
import { errorText } from '../_lib/error-text.mjs'

const NDA = `保密协议
甲方（披露方）：东岳电子科技股份有限公司
乙方（接收方）：星河精密制造（苏州）有限公司
鉴于双方拟就精密传感器组件的合作进行洽谈，甲方将向乙方披露相关信息，双方达成如下协议：
第一条 保密信息……
甲方（盖章）：　　　　乙方（盖章）：`

test('reads both parties from the first page and skips the signature line', () => {
  assert.deepEqual(extractParties(NDA), [
    { label: '甲方', role: '披露方', name: '东岳电子科技股份有限公司' },
    { label: '乙方', role: '接收方', name: '星河精密制造（苏州）有限公司' },
  ])
})

test('signature block alone gives no parties; plain labels without a role still count', () => {
  assert.deepEqual(extractParties('甲方（盖章）：　　乙方（盖章）：'), [])
  assert.deepEqual(extractParties('甲方：北京某某有限公司\n乙方: 上海某某有限公司'), [
    { label: '甲方', role: '', name: '北京某某有限公司' },
    { label: '乙方', role: '', name: '上海某某有限公司' },
  ])
  assert.deepEqual(extractParties('Party A (Discloser): Acme Corp.\nParty B: Beta Ltd'), [
    { label: 'Party A', role: 'Discloser', name: 'Acme Corp.' },
    { label: 'Party B', role: '', name: 'Beta Ltd' },
  ])
})

test('option label uses the short name', () => {
  const [a, b] = extractParties(NDA)
  assert.equal(shortPartyName(b.name), '星河精密')
  assert.equal(partyOptionLabel(a), '甲方 · 东岳电子（披露方）')
  assert.equal(partyOptionLabel(b), '乙方 · 星河精密（接收方）')
})

test('hint only, never a pick: file named as the other side points to us', () => {
  const parties = extractParties(NDA)
  assert.equal(guessOurParty(parties, { fileName: '东岳电子-保密协议-对方稿.docx', projectName: 'NDA审阅' }), 1)
  assert.equal(guessOurParty(parties, { fileName: '保密协议.docx', projectName: '星河精密-NDA' }), 1)
  assert.equal(guessOurParty(parties, { fileName: '星河精密-我方稿.docx' }), 1)
  assert.equal(guessOurParty(parties, { fileName: '保密协议.docx', projectName: 'NDA审阅' }), -1)
  assert.equal(guessOurParty(parties.slice(0, 1), { fileName: '东岳电子-对方稿.docx' }), -1)
})

test('output name drops the opposing-draft suffix and counts up past existing copies', () => {
  assert.equal(reviewOutputName('东岳电子-保密协议-对方稿.docx'), '东岳电子-保密协议-我方修订v1.docx')
  assert.equal(reviewOutputName('东岳电子-保密协议-对方稿.docx', ['东岳电子-保密协议-我方修订v1.docx']), '东岳电子-保密协议-我方修订v2.docx')
  assert.equal(reviewOutputName('NDA.docx', [], 'our-redline-'), 'NDA-our-redline-v1.docx')
  assert.equal(reviewOutputName('合同（对方稿）.doc'), '合同-我方修订v1.doc')
})

test('only Word files can be the review base', () => {
  assert.equal(isReviewableDoc('a.docx'), true)
  assert.equal(isReviewableDoc('a.DOC'), true)
  assert.equal(isReviewableDoc('a.pdf'), false)
})

test('prompt names the copy, our side and the decision boundary', () => {
  const t = (k, p) => `${k}${p ? JSON.stringify(p) : ''}`
  const party = extractParties(NDA)[1]
  const suggest = buildReviewPrompt(t, { outputName: 'X-我方修订v1.docx', sourceName: 'X-对方稿.docx', party, commercial: 'suggest' })
  assert.match(suggest, /reviewPromptTarget\{"output":"X-我方修订v1.docx","source":"X-对方稿.docx"\}/)
  assert.match(suggest, /乙方星河精密制造（苏州）有限公司（接收方）/)
  assert.match(suggest, /reviewPromptCommercialSuggest\nchat\.reviewPromptDecisionReport/)
  assert.doesNotMatch(suggest, /CommercialEdit/)
  const edit = buildReviewPrompt(t, { outputName: 'a', sourceName: 'b', party, commercial: 'edit' })
  assert.match(edit, /reviewPromptCommercialEdit/)
  assert.doesNotMatch(edit, /DecisionReport/)
})

// 从 ChatInterface 里取出真正的 startReviewTask，接口换成假的跑一遍
const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
const nameTaken = (name) => Object.assign(new Error(`该文件夹下已存在同名文件/文件夹: ${name}`), { code: 1 })
async function runStart({ rename, siblings = [] }) {
  const start = chat.indexOf('    const startReviewTask = async')
  const end = chat.indexOf('\n    }\n', start) + 6
  assert.ok(start > 0 && end > start, 'startReviewTask found')
  const file = { id: '7', name: '合同.docx', parentId: 3 }
  const reviewTask = { open: true, file, outputName: reviewOutputName(file.name, siblings), busy: false, error: '', copy: null, choice: null }
  const tried = [], opened = [], reviewRuns = {}, pendingTaskMessage = { value: null }
  let sent = null
  const deps = {
    currentConversationId: { value: 'c' },
    ...reviewTaskUtils, reviewTask, reviewRuns, pendingTaskMessage,
    props: { projectId: 1 }, reviewRunSeq: 0, reviewTreeCache: [{ id: 7, name: file.name, parentId: 3 }],
    isLocalOnlyProvider: { value: false }, builtinQuickWorkflows: { value: [] }, pendingWorkflowSkillId: { value: '' },
    reviewSiblingNames: () => siblings, reviewSuffixFor: () => '我方修订',
    ensureAiAccount: async () => true, getProjectFiles: async () => [],
    batchCopyFiles: async () => ({ files: [{ id: 9, name: '【副本】合同.docx' }] }),
    renameFile: async (projectId, id, name) => { tried.push(name); return rename(name, reviewTask) },
    emit: (event, payload) => { if (event === 'open-file') opened.push(payload.name) },
    waitForActiveTab: async () => true, switchToAgentForTask: () => {}, saveReviewRuns: () => {},
    handleSubmit: async () => { sent = pendingTaskMessage.value; return 'r1' },
    t: (k, p) => `${k}${p ? JSON.stringify(p) : ''}`, console: { warn: () => {} }, errorText,
  }
  const run = new Function(...Object.keys(deps), chat.slice(start, end) + '\nreturn startReviewTask')(...Object.values(deps))
  await run({ party: { label: '甲方', name: '某某公司' }, commercial: 'suggest' })
  return { reviewTask, tried, opened, sent, reviewRuns }
}

test('a revision name held by an older file moves on to the next version, and everything after uses the real name', async () => {
  const held = ['合同-我方修订v2.docx', '合同-我方修订v3.docx']
  const r = await runStart({
    siblings: ['合同-我方修订v1.docx'],
    rename: (name) => { if (held.includes(name)) throw nameTaken(name); return { name } },
  })
  assert.deepEqual(r.tried, [...held, '合同-我方修订v4.docx'])
  assert.equal(r.reviewTask.error, '')
  assert.equal(r.reviewTask.outputName, '合同-我方修订v4.docx')
  assert.deepEqual(r.opened, ['合同-我方修订v4.docx'])
  assert.match(r.sent.prompt, /"output":"合同-我方修订v4\.docx"/)
  assert.equal(r.reviewRuns.r1.copyName, '合同-我方修订v4.docx')
})

test('renaming stops after ten taken names and reports the failure', async () => {
  const r = await runStart({ rename: (name) => { throw nameTaken(name) } })
  assert.equal(r.tried.length, 10)
  assert.equal(new Set(r.tried).size, 10)
  assert.match(r.reviewTask.error, /reviewStartFailed/)
  assert.equal(r.sent, null)
  await assert.rejects(reviewTaskUtils.renameToFreeVersion(async (name) => { throw nameTaken(name) }, 'v1', (refused) => `v${refused.length + 1}`), /v10$/)
})

test('closing the card while a rename is refused sends no further rename', async () => {
  const r = await runStart({ rename: (name, reviewTask) => { reviewTask.open = false; throw nameTaken(name) } })
  assert.equal(r.tried.length, 1)
  assert.equal(r.reviewTask.error, '')
  assert.equal(r.sent, null)
})

test('only a name that is taken moves on; any other rename failure is reported at once', async () => {
  const r = await runStart({ rename: () => { throw new Error('文件没能改名，原文件没有改动。') } })
  assert.equal(r.tried.length, 1)
  assert.match(r.reviewTask.error, /reviewStartFailed/)
})

test('the taken-name check matches both wordings the backend rename uses', () => {
  const java = readFileSync(new URL('../../../backend/src/main/java/com/checkba/service/ProjectFileService.java', import.meta.url), 'utf8')
  const body = java.slice(java.indexOf('public ProjectFile rename('))
  const [, zh, en] = body.match(/LangText\.of\("([^"]*同名[^"]*)", "([^"]*)"\) \+ finalNewName/)
  assert.equal(reviewTaskUtils.isNameTaken(new Error(zh + 'a.docx')), true)
  assert.equal(reviewTaskUtils.isNameTaken(new Error(en + 'a.docx')), true)
  assert.equal(reviewTaskUtils.isNameTaken(new Error('网络请求失败')), false)
  assert.equal(reviewTaskUtils.isNameTaken(undefined), false)
})
