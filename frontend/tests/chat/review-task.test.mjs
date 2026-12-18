// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { extractParties, shortPartyName, guessOurParty, reviewOutputName, partyOptionLabel, buildReviewPrompt, isReviewableDoc } from '../../src/utils/reviewTask.js'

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
