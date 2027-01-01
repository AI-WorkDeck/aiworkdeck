// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { OfficeLossDecision, confirmOfficeDraft } from '../../src/utils/officeLossDecision.js'
import { contentSha256 } from '../../src/utils/localContentProtocol.js'

const lost = [{ kind: 'smartArt', count: 4 }]
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r }); return { promise, resolve } }

test('only a server receipt for the exact full export confirms a durable draft', async () => {
  const bytes = Uint8Array.of(1, 2, 3)
  const serverDraft = { id: 'retained', revision: 7, size: bytes.length, sha256: await contentSha256(bytes) }
  await confirmOfficeDraft({ bytes, revision: 7, serverDraft })
  await assert.rejects(confirmOfficeDraft({ bytes: Uint8Array.of(9, 2, 3), revision: 7, serverDraft }), /receipt/)
  await assert.rejects(confirmOfficeDraft({ bytes, revision: 8, serverDraft }), /receipt/)
  await assert.rejects(confirmOfficeDraft({ bytes: Uint8Array.of(1), revision: 7, serverDraft }), /receipt/)
})

test('lossless exports need no dialog or recovery draft', async () => {
  const state = new OfficeLossDecision({ confirmDraft() { assert.fail('unexpected draft') }, choose() { assert.fail('unexpected dialog') } })
  state.open('first')
  assert.equal(await state.check(Uint8Array.of(1), []), true)
})

test('a full draft is durable before the default-copy question can appear', async () => {
  const durable = deferred(), choice = deferred(), events = []
  const state = new OfficeLossDecision({ confirmDraft: async () => { events.push('persist'); await durable.promise },
    choose: options => { events.push('ask'); assert.equal(options.defaultAction, 'copy'); return choice.promise } })
  state.open('first')
  const check = state.check(Uint8Array.of(1), lost)
  await Promise.resolve()
  assert.deepEqual(events, ['persist'])
  durable.resolve()
  assert.equal(await check, false)
  assert.deepEqual(events, ['persist', 'ask'])
  assert.equal(state.waiting, true)
})

test('autosave updates the draft but never overwrites or repeats the same question', async () => {
  const choice = deferred(), drafts = []; let questions = 0
  const state = new OfficeLossDecision({ confirmDraft: async ({ bytes }) => drafts.push([...bytes]), choose: () => { questions++; return choice.promise } })
  state.open('first')
  assert.equal(await state.check(Uint8Array.of(1), lost), false)
  assert.equal(await state.check(Uint8Array.of(2), lost), false)
  assert.equal(questions, 1)
  assert.deepEqual(drafts, [[1], [2]])
})

test('save-copy uses the latest durable draft and never authorizes replacement', async () => {
  const choice = deferred(), copies = []
  const state = new OfficeLossDecision({ confirmDraft: async () => {}, choose: () => choice.promise,
    saveCopy: async ({ bytes }) => { copies.push([...bytes]); return true } })
  state.open('first')
  await state.check(Uint8Array.of(1), lost)
  await state.check(Uint8Array.of(2), lost)
  choice.resolve('copy'); await state.whenChoiceSettled()
  assert.deepEqual(copies, [[2]])
  assert.equal(await state.check(Uint8Array.of(3), lost), false)
})

test('only explicit save-anyway authorizes that finding in that open document', async () => {
  const choices = [deferred(), deferred()]; let questions = 0, retries = 0
  const state = new OfficeLossDecision({ confirmDraft: async () => {}, choose: () => choices[questions++].promise,
    retrySave: () => { retries++ } })
  state.open('first')
  await state.check(Uint8Array.of(1), lost)
  choices[0].resolve('overwrite'); await state.whenChoiceSettled()
  assert.equal(retries, 1)
  assert.equal(await state.check(Uint8Array.of(2), lost), true)
  assert.equal(await state.check(Uint8Array.of(3), [...lost, { kind: 'activeX', count: 1 }]), false)
  assert.equal(questions, 2)
  state.open('second')
  choices[1].resolve('overwrite'); await state.whenChoiceSettled()
  assert.equal(retries, 1, 'a choice from the closed document cannot trigger a save in the next one')
})

test('draft storage failure stops the save before asking for an overwrite choice', async () => {
  const state = new OfficeLossDecision({ confirmDraft: async () => { throw new Error('full') }, choose: () => assert.fail('not protected') })
  state.open('first')
  await assert.rejects(state.check(Uint8Array.of(1), lost), /full/)
})

test('a superseded draft cannot become the copy offered by the question', async () => {
  const state = new OfficeLossDecision({ confirmDraft: async () => false, choose: () => assert.fail('draft was not retained') })
  state.open('first')
  await assert.rejects(state.check(Uint8Array.of(1), lost), /superseded/)
  assert.equal(state.durable, null)
})

test('new input during export defers the question until its full draft is durable', async () => {
  const retained = []; let questions = 0
  const state = new OfficeLossDecision({ confirmDraft: async ({ bytes }) => retained.push([...bytes]),
    choose: async () => { questions++; return null } })
  state.open('first')
  await state.check(Uint8Array.of(1), lost, {}, { allowQuestion: false })
  assert.equal(questions, 0)
  assert.deepEqual(retained, [[1]])
  await state.check(Uint8Array.of(1, 2), lost)
  await state.whenChoiceSettled()
  assert.equal(questions, 1)
  assert.deepEqual(retained, [[1], [1, 2]])
})

test('a synchronous dialog failure leaves no stuck question and reports the failure', async () => {
  const state = new OfficeLossDecision({ confirmDraft: async () => {}, choose: () => { throw new Error('dialog failed') } })
  state.open('first')
  await state.check(Uint8Array.of(1), lost)
  await state.whenChoiceSettled().catch(() => {})
  assert.equal(state.question, null)
  assert.match(state.error.message, /dialog failed/)
  assert.equal(state.waiting, true)
})

test('an asynchronous retry failure is surfaced without an unhandled rejection', async () => {
  const choice = deferred()
  const state = new OfficeLossDecision({ confirmDraft: async () => {}, choose: () => choice.promise,
    retrySave: async () => { throw new Error('save failed') } })
  state.open('first')
  await state.check(Uint8Array.of(1), lost)
  choice.resolve('overwrite')
  await state.whenChoiceSettled().catch(() => {})
  await Promise.resolve()
  assert.match(state.error.message, /save failed/)
})

test('review: autosaves across changing loss counts show no dialog or copies', async () => {
  let dialogs = 0, copies = 0
  const decision = new OfficeLossDecision({ confirmDraft: async () => {}, choose: async () => { dialogs++; return 'copy' }, saveCopy: async () => { copies++ } })
  decision.open('review')
  for (let n = 1; n <= 6; n++) await decision.check(Uint8Array.of(1), [{ kind: 'revisions', count: n, fingerprint: 'same-kind' }], {}, { allowQuestion: false })
  await decision.whenChoiceSettled()
  assert.equal(dialogs, 0); assert.equal(copies, 0); assert.equal(decision.waiting, true)
})

test('review: accepting a kind once covers later counts but not a new kind', async () => {
  let dialogs = 0
  const decision = new OfficeLossDecision({ confirmDraft: async () => {}, choose: async () => { dialogs++; return 'overwrite' }, retrySave: async () => {} })
  decision.open('review')
  for (let n = 1; n <= 6; n++) {
    await decision.check(Uint8Array.of(1), [{ kind: 'revisions', count: n, fingerprint: 'same-kind' }])
    await decision.whenChoiceSettled()
  }
  assert.equal(dialogs, 1)
  await decision.check(Uint8Array.of(1), [{ kind: 'comments', count: 1, fingerprint: 'new-kind' }])
  await decision.whenChoiceSettled(); assert.equal(dialogs, 2)
})
