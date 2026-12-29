// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import * as Vue from 'vue'
import { ownAiProviderDisplayName } from '../../src/utils/ownAiAccounts.js'
import { formatAskUserAnswer } from '../../src/utils/askUserAnswer.mjs'
import { isSwitchAccountChoice } from '../../src/utils/officialImageConfirm.js'

const SRC = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../src')
const readSrc = (p) => fs.readFileSync(path.join(SRC, p), 'utf8')

async function mountChatPptHarness() {
  const { extractOfficialImageRetryRequired, isOfficialPermitInvalid } = await import('../../src/utils/officialImageConfirm.js')
  const chat = readSrc('components/ChatInterface.vue')

  const pptStart = chat.indexOf('    // --- PPT Config Logic ---')
  const pptEnd = chat.indexOf('    // --- Rollback Functions ---', pptStart)
  assert.ok(pptStart > 0 && pptEnd > pptStart, 'must locate PPT config + retry block')
  const abortStart = chat.indexOf('    const handleAbort = () => {')
  const abortEnd = chat.indexOf('\n    }', abortStart) + 6
  assert.ok(abortStart > 0 && abortEnd > abortStart, 'must locate handleAbort')
  const sendStart = chat.indexOf('    const sendMessage = (options) => {')
  const sendEnd = chat.indexOf('\n    const refreshDecisionAssistPreference =', sendStart)
  assert.ok(sendStart > 0 && sendEnd > sendStart, 'must locate sendMessage')
  const clientActionStart = chat.indexOf('    onClientAction((action) => {')
  const clientActionEnd = chat.indexOf('\n    // Bridge Title Update Event', clientActionStart)
  assert.ok(clientActionStart > 0 && clientActionEnd > clientActionStart, 'must locate onClientAction')
  const qaStart = chat.indexOf('handleQuestionAnswer: async (option) => {')
  const qaEnd = chat.indexOf('// Upload Dialog', qaStart)
  assert.ok(qaStart > 0 && qaEnd > qaStart, 'must locate handleQuestionAnswer')

  const deckCalls = []
  const retryCalls = []
  const sentMessages = []
  let retryDeferred = null
  let clientActionCb = null
  const unmountCbs = []
  const currentConversationId = Vue.ref('conv-a')
  const isStreaming = Vue.ref(false)
  const bubbles = Vue.ref([])

  const h = new Function(
    'ref', 'reactive', 'watch', 'nextTick', 'onBeforeUnmount',
    'bubbles', 'currentConversationId', 'isStreaming', 'props',
    'performPptGeneration', 'retryMissingPptPages', 'openAiAccountSettings',
    'onPptGenerationResult', 'applyPptResult', 'getAppLanguage',
    'onClientAction', 'loadAvailableSkills', 'ocrRouteHandler', 'ocrConsentHandler',
    'componentRequiredHandler', 'closeComponentGate', 'releaseComponentClaim', 'emit',
    'sendAgentMessage', 'decisionAssistState', 'syncDecisionAssistPreference', 'lastRunMode',
    't', 'uni', 'console',
    'extractOfficialImageRetryRequired', 'isOfficialPermitInvalid', 'ownAiProviderDisplayName',
    'abort',
    'formatAskUserAnswer', 'isSwitchAccountChoice', 'isEnglish', 'activeDocChip',
    'currentModelId', 'continuationMode', 'currentSkillIds', 'scrollToBottom',
    'confirmAssignmentCard', 'errorText',
    [
      chat.slice(pptStart, pptEnd),
      chat.slice(abortStart, abortEnd),
      chat.slice(sendStart, sendEnd),
      chat.slice(clientActionStart, clientActionEnd),
      `const __qa = { ${chat.slice(qaStart, qaEnd)} };`,
      'return { showPptConfigDialog, pptConfigData, officialImageRetryDialog, confirmPptGeneration, cancelPptConfig, retryMissingPages, confirmOfficialImageRetry, handleAbort, sendMessage, handleQuestionAnswer: __qa.handleQuestionAnswer }',
    ].join('\n')
  )(
    Vue.ref, Vue.reactive, Vue.watch, Vue.nextTick, (fn) => unmountCbs.push(fn),
    bubbles, currentConversationId, isStreaming, { assistantFileOpen: false, projectId: 'p1', activeTab: null, activeTabPane: null },
    async (p) => { deckCalls.push(p); return { status: 'started' } },
    async (body) => {
      retryCalls.push(body)
      if (retryDeferred) return retryDeferred.promise
      return { status: 'started' }
    },
    () => {},
    () => {}, () => {}, () => 'zh-CN',
    (cb) => { clientActionCb = cb }, () => {}, { onAction() {} }, { onAction() {} },
    { onAction: async () => ({ duplicate: true }) }, () => {}, () => {}, () => {},
    async (opts) => { sentMessages.push(opts); return { status: 'sent', clientRequestId: opts.clientRequestId } },
    { ownerStillCurrent: () => true }, () => false, null,
    (k) => k, { showToast() {}, showModal: (o) => o.success({ confirm: true }), $emit() {} }, { error() {}, log() {} },
    extractOfficialImageRetryRequired, isOfficialPermitInvalid, ownAiProviderDisplayName,
    async () => { isStreaming.value = false },
    formatAskUserAnswer, isSwitchAccountChoice, () => false, Vue.ref(null),
    Vue.ref('deepseek-chat'), () => 'AGENT', () => [], () => {},
    async () => ({}), () => 'err'
  )

  return {
    h,
    deckCalls,
    retryCalls,
    sentMessages,
    bubbles,
    currentConversationId,
    isStreaming,
    unmountCbs,
    emitClientAction: (action) => clientActionCb(action),
  }
}

test('Independent R2: late old event must not replace fresh permit after new message', async () => {
  const { h, deckCalls, emitClientAction } = await mountChatPptHarness()

  // Turn 1 starts and ends (isStreaming=false), then Turn 2 starts (truly new turn)
  await h.sendMessage({ prompt: 'old turn', mode: 'AGENT', clientRequestId: 'req-old-turn' })
  await h.sendMessage({ prompt: 'new turn', mode: 'AGENT', clientRequestId: 'req-current-turn' })

  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-current-turn',
    topic: 'CURRENT',
    officialPermit: 'current-valid-permit',
  })
  assert.equal(h.pptConfigData.value?.officialPermit, 'current-valid-permit')

  // A buffered event from the previous turn in the SAME conversation arrives late.
  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-old-turn',
    topic: 'STALE',
    officialPermit: 'revoked-old-permit',
  })
  await h.confirmPptGeneration()
  assert.equal(deckCalls.length, 1)
  assert.equal(deckCalls[0].officialPermit, 'current-valid-permit', 'late event must not overwrite a valid current confirmation')
})

test('Independent R2: fresh approval still submits exactly once', async () => {
  const { h, deckCalls, emitClientAction } = await mountChatPptHarness()

  await h.sendMessage({ prompt: 'new turn', mode: 'AGENT', clientRequestId: 'req-fresh' })
  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-fresh',
    topic: 'CURRENT',
    officialPermit: 'current-valid-permit',
  })
  await Promise.all([h.confirmPptGeneration(), h.confirmPptGeneration()])
  assert.equal(deckCalls.length, 1)
  assert.equal(deckCalls[0].officialPermit, 'current-valid-permit')
})

test('Only late old event arriving first after new message must NOT open config dialog', async () => {
  const { h, deckCalls, emitClientAction } = await mountChatPptHarness()

  await h.sendMessage({ prompt: 'old turn', mode: 'AGENT', clientRequestId: 'req-old-only' })
  await h.sendMessage({ prompt: 'new turn', mode: 'AGENT', clientRequestId: 'req-new-only' })

  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-old-only',
    topic: 'STALE_FIRST',
    officialPermit: 'revoked-old-permit',
  })
  assert.equal(h.showPptConfigDialog.value, false, 'stale event arriving first must not open dialog')
  assert.equal(h.pptConfigData.value, null, 'stale event arriving first must not store permit')

  await h.confirmPptGeneration()
  assert.equal(deckCalls.length, 0)
})

test('Reconnect in the same turn (and mobile/untagged events) still receives ppt_config_required normally', async () => {
  const { h, deckCalls, isStreaming, emitClientAction } = await mountChatPptHarness()

  await h.sendMessage({ prompt: 'turn 1', mode: 'AGENT', clientRequestId: 'req-1' })
  await h.sendMessage({ prompt: 'turn 2', mode: 'AGENT', clientRequestId: 'req-2' })

  isStreaming.value = true
  await Vue.nextTick()
  isStreaming.value = false
  await Vue.nextTick()
  isStreaming.value = true
  await Vue.nextTick()

  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-2',
    topic: 'RECONNECTED_TURN',
    officialPermit: 'permit-reconnected-turn-2',
  })
  assert.equal(h.showPptConfigDialog.value, true, 'reconnected same-turn event must open dialog')
  assert.equal(h.pptConfigData.value?.officialPermit, 'permit-reconnected-turn-2')
  await h.confirmPptGeneration()
  assert.equal(deckCalls.length, 1)
  assert.equal(deckCalls[0].officialPermit, 'permit-reconnected-turn-2')

  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-mobile-99',
    topic: 'MOBILE_TURN',
    officialPermit: 'permit-mobile-99',
  })
  assert.equal(h.showPptConfigDialog.value, true, 'mobile-initiated event must be accepted')
  assert.equal(h.pptConfigData.value?.officialPermit, 'permit-mobile-99')
  h.cancelPptConfig()

  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    topic: 'UNTAGGED_TURN',
    officialPermit: 'permit-untagged',
  })
  assert.equal(h.showPptConfigDialog.value, true, 'untagged event must still be accepted when not stopped')
  assert.equal(h.pptConfigData.value?.officialPermit, 'permit-untagged')
})

test('Confirmation card flow: send message -> click Agree -> receive ppt_config_required -> dialog opens -> generate', async () => {
  const { h, deckCalls, sentMessages, bubbles, emitClientAction } = await mountChatPptHarness()

  await h.sendMessage({ prompt: '帮我做一份年度合规汇报 PPT', mode: 'AGENT', clientRequestId: 'req-initial-ppt' })
  assert.equal(sentMessages.length, 1)
  assert.equal(sentMessages[0].clientRequestId, 'req-initial-ppt')

  bubbles.value.push({
    role: 'ASSISTANT',
    question: {
      kind: 'ask_user',
      id: 'q-official-ppt-1',
      confirmKind: 'official_image',
      options: [
        '用官方 AI 做这一次（从余额扣费）',
        '换账户',
        '让 AI 在打开的 PPT 里逐页写',
      ],
      answered: false,
    },
  })

  await h.handleQuestionAnswer({
    kind: 'ask_user',
    id: 'q-official-ppt-1',
    confirmKind: 'official_image',
    selected: ['用官方 AI 做这一次（从余额扣费）'],
    other: '',
  })
  assert.equal(sentMessages.length, 2)
  const approvalClientRequestId = sentMessages[1].clientRequestId
  assert.ok(approvalClientRequestId, 'confirmation turn must carry a non-empty clientRequestId')
  assert.notEqual(approvalClientRequestId, 'req-initial-ppt', 'confirmation turn must use a fresh clientRequestId')

  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-initial-ppt',
    topic: 'STALE_INITIAL',
    officialPermit: 'permit-stale-initial',
  })
  assert.equal(h.showPptConfigDialog.value, false, 'stale event from pre-confirmation turn must be dropped')

  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: approvalClientRequestId,
    topic: '年度合规汇报',
    projectId: 'p1',
    officialPermit: 'permit-approved-deck',
  })
  assert.equal(h.showPptConfigDialog.value, true, 'confirmation turn event must NOT be mistakenly invalidated')
  assert.equal(h.pptConfigData.value?.officialPermit, 'permit-approved-deck')

  await h.confirmPptGeneration()
  assert.equal(deckCalls.length, 1)
  assert.equal(deckCalls[0].officialPermit, 'permit-approved-deck')
})

test('Steer while turn is running: both with officialPermit and without officialPermit keep dialog & accept running turn event', async () => {
  // 1) With officialPermit
  {
    const { h, isStreaming, emitClientAction } = await mountChatPptHarness()
    await h.sendMessage({ prompt: '做 PPT', mode: 'AGENT', clientRequestId: 'req-run-1' })
    isStreaming.value = true

    // User sends steer while turn is still running -> must NOT invalidate req-run-1
    await h.sendMessage({ prompt: '补充一页时间线', mode: 'AGENT', submissionMode: 'steer', clientRequestId: 'req-steer-1' })
    emitClientAction({
      action: 'ppt_config_required',
      conversationId: 'conv-a',
      clientRequestId: 'req-run-1',
      topic: 'WITH_PERMIT_STEER',
      officialPermit: 'permit-steer-valid',
    })
    assert.equal(h.showPptConfigDialog.value, true, 'steer must NOT drop running turn permit event')
    assert.equal(h.pptConfigData.value?.officialPermit, 'permit-steer-valid')

    // Another steer while permit dialog is already open -> must NOT close open dialog
    await h.sendMessage({ prompt: '再加一页附录', mode: 'AGENT', submissionMode: 'steer', clientRequestId: 'req-steer-2' })
    assert.equal(h.showPptConfigDialog.value, true, 'steer must NOT close already-open permit dialog')
    assert.equal(h.pptConfigData.value?.officialPermit, 'permit-steer-valid')
  }

  // 2) Without officialPermit (Official AI user)
  {
    const { h, isStreaming, emitClientAction } = await mountChatPptHarness()
    await h.sendMessage({ prompt: '做 PPT', mode: 'AGENT', clientRequestId: 'req-off-1' })
    isStreaming.value = true
    await h.sendMessage({ prompt: '补充一句', mode: 'AGENT', submissionMode: 'steer', clientRequestId: 'req-off-steer' })
    emitClientAction({
      action: 'ppt_config_required',
      conversationId: 'conv-a',
      clientRequestId: 'req-off-1',
      topic: 'OFFICIAL_STEER',
    })
    assert.equal(h.showPptConfigDialog.value, true, 'Official AI steer must show config dialog')
    assert.equal(h.pptConfigData.value?.topic, 'OFFICIAL_STEER')
  }
})

test('Queue while turn is running: both with officialPermit and without officialPermit keep dialog & accept running turn event', async () => {
  // 1) With officialPermit
  {
    const { h, isStreaming, emitClientAction } = await mountChatPptHarness()
    await h.sendMessage({ prompt: '做 PPT', mode: 'AGENT', clientRequestId: 'req-q-run' })
    isStreaming.value = true

    // User queues a follow-up while req-q-run is still running -> must NOT invalidate req-q-run
    await h.sendMessage({ prompt: '做完后发摘要', mode: 'AGENT', submissionMode: 'queue', clientRequestId: 'req-q-next' })
    emitClientAction({
      action: 'ppt_config_required',
      conversationId: 'conv-a',
      clientRequestId: 'req-q-run',
      topic: 'WITH_PERMIT_QUEUE',
      officialPermit: 'permit-queue-valid',
    })
    assert.equal(h.showPptConfigDialog.value, true, 'queue must NOT drop running turn permit event')
    assert.equal(h.pptConfigData.value?.officialPermit, 'permit-queue-valid')

    // Another queued message while dialog is open -> must NOT close open dialog
    await h.sendMessage({ prompt: '第三步', mode: 'AGENT', submissionMode: 'queue', clientRequestId: 'req-q-third' })
    assert.equal(h.showPptConfigDialog.value, true, 'queue must NOT close already-open permit dialog')
    assert.equal(h.pptConfigData.value?.officialPermit, 'permit-queue-valid')
  }

  // 2) Without officialPermit (Official AI user)
  {
    const { h, isStreaming, emitClientAction } = await mountChatPptHarness()
    await h.sendMessage({ prompt: '做 PPT', mode: 'AGENT', clientRequestId: 'req-off-q-run' })
    isStreaming.value = true
    await h.sendMessage({ prompt: '排队消息', mode: 'AGENT', submissionMode: 'queue', clientRequestId: 'req-off-q-next' })
    emitClientAction({
      action: 'ppt_config_required',
      conversationId: 'conv-a',
      clientRequestId: 'req-off-q-run',
      topic: 'OFFICIAL_QUEUE',
    })
    assert.equal(h.showPptConfigDialog.value, true, 'Official AI queue must show config dialog')
    assert.equal(h.pptConfigData.value?.topic, 'OFFICIAL_QUEUE')
  }
})

test('Switch away and switch back: still-running turn without open dialog still opens on return (both with & without officialPermit), while open permit dialog is closed & invalidated', async () => {
  // 1) With officialPermit — still running, NO dialog opened before switching away -> return receives dialog!
  {
    const { h, currentConversationId, isStreaming, emitClientAction } = await mountChatPptHarness()
    await h.sendMessage({ prompt: '做 PPT', mode: 'AGENT', clientRequestId: 'req-switch-running' })
    isStreaming.value = true

    // Switch away to conv-b, then switch back to conv-a without sending a new message
    currentConversationId.value = 'conv-b'
    await Vue.nextTick()
    currentConversationId.value = 'conv-a'
    await Vue.nextTick()

    emitClientAction({
      action: 'ppt_config_required',
      conversationId: 'conv-a',
      clientRequestId: 'req-switch-running',
      topic: 'RETURNED_RUNNING_PERMIT',
      officialPermit: 'permit-after-switch-back',
    })
    assert.equal(h.showPptConfigDialog.value, true, 'switching away and back while turn still running must accept permit event')
    assert.equal(h.pptConfigData.value?.officialPermit, 'permit-after-switch-back')

    // Now dialog IS open -> switching away MUST close it and invalidate its clientRequestId
    currentConversationId.value = 'conv-b'
    await Vue.nextTick()
    assert.equal(h.showPptConfigDialog.value, false, 'switching away while permit dialog is open must close it')
    assert.equal(h.pptConfigData.value, null)

    currentConversationId.value = 'conv-a'
    await Vue.nextTick()
    emitClientAction({
      action: 'ppt_config_required',
      conversationId: 'conv-a',
      clientRequestId: 'req-switch-running',
      topic: 'REPLAY_CLOSED_DIALOG',
      officialPermit: 'permit-after-switch-back',
    })
    assert.equal(h.showPptConfigDialog.value, false, 'already-opened permit dialog invalidated by switch must stay dropped')
  }

  // 2) Without officialPermit (Official AI user) — switch away & back (and even Stop) never blocks or closes non-permit dialog
  {
    const { h, currentConversationId, emitClientAction } = await mountChatPptHarness()
    await h.sendMessage({ prompt: '做 PPT', mode: 'AGENT', clientRequestId: 'req-off-switch' })
    currentConversationId.value = 'conv-b'
    await Vue.nextTick()
    currentConversationId.value = 'conv-a'
    await Vue.nextTick()

    emitClientAction({
      action: 'ppt_config_required',
      conversationId: 'conv-a',
      clientRequestId: 'req-off-switch',
      topic: 'OFFICIAL_SWITCH_BACK',
    })
    assert.equal(h.showPptConfigDialog.value, true, 'Official AI switch-back must show config dialog')
    assert.equal(h.pptConfigData.value?.topic, 'OFFICIAL_SWITCH_BACK')

    // Even Stop must leave non-permit dialog untouched (exact master behavior)
    await h.handleAbort()
    assert.equal(h.showPptConfigDialog.value, true, 'Official AI non-permit dialog must not be closed by Stop')
  }
})

test('Stop, truly new turn, and unmount still reject old permits (including untagged permit between Stop and next send)', async () => {
  const { h, isStreaming, unmountCbs, emitClientAction } = await mountChatPptHarness()

  // Stop invalidates req-stopped and drops untagged permit until next send
  await h.sendMessage({ prompt: 'turn A', mode: 'AGENT', clientRequestId: 'req-stopped' })
  isStreaming.value = true
  await h.handleAbort()
  assert.equal(isStreaming.value, false)

  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    topic: 'UNTAGGED_AFTER_STOP',
    officialPermit: 'permit-untagged-stopped',
  })
  assert.equal(h.showPptConfigDialog.value, false, 'untagged permit event between Stop and next send must be dropped')

  // Next truly new turn starts -> req-stopped stays permanently invalidated, while untagged/fresh events work again
  await h.sendMessage({ prompt: 'turn B', mode: 'AGENT', clientRequestId: 'req-after-stop' })
  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-stopped',
    topic: 'STALE_STOPPED',
    officialPermit: 'permit-stopped',
  })
  assert.equal(h.showPptConfigDialog.value, false, 'stopped turn clientRequestId must stay invalidated even after new turn')

  // Unmount invalidates req-after-stop and blocks late permit events
  for (const fn of unmountCbs) fn()
  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-after-stop',
    topic: 'STALE_UNMOUNTED',
    officialPermit: 'permit-unmounted',
  })
  assert.equal(h.showPptConfigDialog.value, false, 'unmounted turn clientRequestId must stay invalidated')
})
