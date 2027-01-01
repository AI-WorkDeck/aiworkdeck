// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2863, from the review of the join. "Official AI this once" with the cross-border consent missing: ask,
// then send the same request with the same permit once more, or say in one sentence that nothing was made.
// The two account-switch checks are the reviewer's own: an old consent card must not change the user's own model.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import * as Vue from 'vue'
import { mayLeaveMainland } from '../../src/utils/modelProcessing.js'
import { extractOfficialImageRetryRequired, isOfficialPermitInvalid } from '../../src/utils/officialImageConfirm.js'

const chat = fs.readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
const cut = (from, to) => {
  const a = chat.indexOf(from), b = chat.indexOf(to, a)
  assert.ok(a > 0 && b > a, `cannot find ${from}`)
  return chat.slice(a, b)
}

function direct() {
  const calls = [], toasts = [], bubbles = Vue.ref([])
  const answers = []
  const send = (kind) => async (body) => {
    calls.push({ kind, permit: body.officialPermit })
    const next = answers.shift()
    if (next) throw Object.assign(new Error(next), { status: 409, reason: next, officialPermit: 'permit-1', provider: 'deepseek' })
    return { status: 'started' }
  }
  const h = new Function(
    'ref', 'reactive', 'watch', 'nextTick', 'onBeforeUnmount', 'bubbles', 'currentConversationId',
    'performPptGeneration', 'retryMissingPptPages', 'onPptGenerationResult', 'extractOfficialImageRetryRequired',
    'isOfficialPermitInvalid', 'ownAiProviderDisplayName', 'openAiAccountSettings', 't', 'uni', 'console', 'props',
    cut('    // --- PPT Config Logic ---', '    // --- Rollback Functions ---')
      + '\nreturn { pptConfigData, confirmPptGeneration, retryMissingPages, confirmOfficialImageRetry, imageConsentDialog, acceptImageConsent, declineImageConsent, invalidateOfficialImagePrompts }',
  )(
    Vue.ref, Vue.reactive, Vue.watch, Vue.nextTick, () => {}, bubbles, Vue.ref('c1'), send('deck'), send('retry'), () => {},
    extractOfficialImageRetryRequired, isOfficialPermitInvalid, (p) => p, () => {}, (k) => k,
    { showToast: (o) => toasts.push(o.title), showModal: (o) => o.success({ confirm: true }) }, { error() {}, log() {} }, {},
  )
  const texts = () => bubbles.value.map((b) => b.content)
  return { h, calls, toasts, answers, texts }
}

const CONSENT = 'cross_border_consent_required'

async function deckAsked() {
  const x = direct()
  x.answers.push(CONSENT)
  x.h.pptConfigData.value = { topic: 'a', projectId: 1, officialPermit: 'permit-1' }
  await x.h.confirmPptGeneration()
  assert.ok(x.h.imageConsentDialog.value, 'the consent is asked')
  assert.deepEqual(x.toasts, [])
  assert.equal(x.calls.length, 1)
  return x
}

test('whole deck: after agreeing the same permit is sent once more', async () => {
  const x = await deckAsked()
  await Promise.all([x.h.acceptImageConsent(), x.h.acceptImageConsent()])
  assert.deepEqual(x.calls, [{ kind: 'deck', permit: 'permit-1' }, { kind: 'deck', permit: 'permit-1' }])
  assert.deepEqual(x.texts(), ['chat.pptStarting'])
})

test('whole deck: refusing sends nothing and says so', async () => {
  const x = await deckAsked()
  x.h.declineImageConsent()
  await x.h.acceptImageConsent()
  assert.equal(x.calls.length, 1)
  assert.deepEqual(x.texts(), ['chat.officialImageConsentDeclined'])
})

test('whole deck: stopping or a new message closes the question', async () => {
  const x = await deckAsked()
  x.h.invalidateOfficialImagePrompts()
  assert.equal(x.h.imageConsentDialog.value, null)
  await x.h.acceptImageConsent()
  assert.equal(x.calls.length, 1)
})

async function pagesAsked() {
  const x = direct()
  const bubble = Vue.reactive({ pptRetry: { state: 'idle', error: '', body: { conversationId: 'c1', projectId: 1, fileId: 2 } } })
  x.answers.push('official_image_required', CONSENT)
  await x.h.retryMissingPages(bubble)
  await x.h.confirmOfficialImageRetry()
  assert.ok(x.h.imageConsentDialog.value, 'the consent is asked')
  assert.equal(bubble.pptRetry.state, 'idle')
  return { ...x, bubble }
}

test('missing pages: agreeing goes on with the same permit, refusing says nothing was made', async () => {
  const yes = await pagesAsked()
  await yes.h.acceptImageConsent()
  assert.deepEqual(yes.calls.map((c) => c.permit), [undefined, 'permit-1', 'permit-1'])
  assert.equal(yes.bubble.pptRetry.state, 'started')

  const no = await pagesAsked()
  no.h.declineImageConsent()
  assert.equal(no.calls.length, 2)
  assert.deepEqual({ state: no.bubble.pptRetry.state, error: no.bubble.pptRetry.error },
    { state: 'idle', error: 'chat.officialImageConsentDeclined' })
})

function modelPicker() {
  const models = Vue.ref([{ id: 'official-away', mainland: false }, { id: 'official-local', mainland: true }])
  const price = Vue.ref({ channel: 'platform' }), current = Vue.ref('official-local'), writes = []
  let answer
  const consent = new Promise((r) => { answer = r })
  const h = new Function(
    'ref', 'availableModels', 'modelPriceDisplay', 'mayLeaveMainland', 'getCrossBorderConsent', 'applyModelSelection',
    'persistModelId', 'noticeIfNoVision', 'uni', 't', 'refreshAiState',
    cut('    const pendingModel = ref(null)', '    let aiRefreshGeneration = 0')
      + cut('    const refreshChangedAiState =', '    const onAiConfigChanged =')
      + ';return { selectModel, switchToMainland, pendingModel, refreshChangedAiState }',
  )(Vue.ref, models, price, mayLeaveMainland, () => consent, (id) => { current.value = id },
    (id, own) => writes.push({ id, own }), () => {}, { showToast() {} }, (k) => k, () => Promise.resolve())
  return { h, models, price, current, writes, answer }
}

test('an old official consent card cannot change the model of the account the user switched to', () => {
  const x = modelPicker()
  x.price.value = { channel: 'byok' }
  x.current.value = 'own/model'
  x.models.value = [{ id: 'own/model' }]
  x.h.switchToMainland({ id: 'official-local', name: 'Official' })
  assert.equal(x.current.value, 'own/model')
  assert.deepEqual(x.writes, [])
})

test('a consent lookup still on its way is dropped when the account changes', async () => {
  const x = modelPicker()
  const picking = x.h.selectModel(x.models.value[0])
  x.h.refreshChangedAiState()
  x.price.value = { channel: 'byok' }
  x.models.value = [{ id: 'own/model' }]
  x.current.value = 'own/model'
  x.answer({})
  await picking
  assert.equal(x.h.pendingModel.value, null)
  assert.deepEqual(x.writes, [])
})
