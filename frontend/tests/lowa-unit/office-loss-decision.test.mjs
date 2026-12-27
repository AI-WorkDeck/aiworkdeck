// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { OfficeLossDecision } from '../../src/utils/officeLossDecision.js'

const lost = [{ kind: 'smartArt', count: 4 }]
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r }); return { promise, resolve } }

test('lossless exports need no dialog or recovery draft', async () => {
  const state = new OfficeLossDecision({ persistDraft() { assert.fail('unexpected draft') }, choose() { assert.fail('unexpected dialog') } })
  state.open('first')
  assert.equal(await state.check(Uint8Array.of(1), []), true)
})

test('a full draft is durable before the default-copy question can appear', async () => {
  const durable = deferred(), choice = deferred(), events = []
  const state = new OfficeLossDecision({ persistDraft: async () => { events.push('persist'); await durable.promise },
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
  const state = new OfficeLossDecision({ persistDraft: async ({ bytes }) => drafts.push([...bytes]), choose: () => { questions++; return choice.promise } })
  state.open('first')
  assert.equal(await state.check(Uint8Array.of(1), lost), false)
  assert.equal(await state.check(Uint8Array.of(2), lost), false)
  assert.equal(questions, 1)
  assert.deepEqual(drafts, [[1], [2]])
})

test('save-copy uses the latest durable draft and never authorizes replacement', async () => {
  const choice = deferred(), copies = []
  const state = new OfficeLossDecision({ persistDraft: async () => {}, choose: () => choice.promise,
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
  const state = new OfficeLossDecision({ persistDraft: async () => {}, choose: () => choices[questions++].promise,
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
  const state = new OfficeLossDecision({ persistDraft: async () => { throw new Error('full') }, choose: () => assert.fail('not protected') })
  state.open('first')
  await assert.rejects(state.check(Uint8Array.of(1), lost), /full/)
})

test('a synchronous dialog failure leaves no stuck question and reports the failure', async () => {
  const state = new OfficeLossDecision({ persistDraft: async () => {}, choose: () => { throw new Error('dialog failed') } })
  state.open('first')
  await state.check(Uint8Array.of(1), lost)
  await state.whenChoiceSettled().catch(() => {})
  assert.equal(state.question, null)
  assert.match(state.error.message, /dialog failed/)
  assert.equal(state.waiting, true)
})

test('an asynchronous retry failure is surfaced without an unhandled rejection', async () => {
  const choice = deferred()
  const state = new OfficeLossDecision({ persistDraft: async () => {}, choose: () => choice.promise,
    retrySave: async () => { throw new Error('save failed') } })
  state.open('first')
  await state.check(Uint8Array.of(1), lost)
  choice.resolve('overwrite')
  await state.whenChoiceSettled().catch(() => {})
  await Promise.resolve()
  assert.match(state.error.message, /save failed/)
})
