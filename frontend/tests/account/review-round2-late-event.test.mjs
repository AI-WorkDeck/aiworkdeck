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
  const isStreaming = Vue.ref(true)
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

  // Turn 1 starts, then Turn 2 starts (invalidating Turn 1's clientRequestId)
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

  // Old turn's event arrives first, before the new turn emits anything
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

  // Mid-turn SSE disconnect & reconnect: conversation stays conv-a, isStreaming drops then recovers
  isStreaming.value = false
  await Vue.nextTick()
  isStreaming.value = true
  await Vue.nextTick()

  // Turn 2's replayed event after reconnect carries req-2 -> must be accepted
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

  // Mobile-initiated event (unknown clientRequestId not in invalidated set) and untagged event -> also accepted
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

  // 1. User sends original PPT request
  await h.sendMessage({ prompt: '帮我做一份年度合规汇报 PPT', mode: 'AGENT', clientRequestId: 'req-initial-ppt' })
  assert.equal(sentMessages.length, 1)
  assert.equal(sentMessages[0].clientRequestId, 'req-initial-ppt')

  // 2. Backend asks for one-time official image confirmation via QuestionCard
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

  // 3. User clicks option #1 ("Agree") on the confirmation card -> sends a new turn with a fresh clientRequestId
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

  // 4. Stray late event from the initial turn (req-initial-ppt) is rejected
  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-initial-ppt',
    topic: 'STALE_INITIAL',
    officialPermit: 'permit-stale-initial',
  })
  assert.equal(h.showPptConfigDialog.value, false, 'stale event from pre-confirmation turn must be dropped')

  // 5. Backend emits ppt_config_required with the confirmation turn's clientRequestId -> opens dialog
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

  // 6. User clicks Generate -> submits permit once
  await h.confirmPptGeneration()
  assert.equal(deckCalls.length, 1)
  assert.equal(deckCalls[0].officialPermit, 'permit-approved-deck')
})

test('Stop, conversation switch, and unmount permanently invalidate previous turn clientRequestId even after later turns', async () => {
  const { h, currentConversationId, unmountCbs, emitClientAction } = await mountChatPptHarness()

  // Stop invalidates req-stopped even after a later sendMessage re-enables pptConfigAccepting
  await h.sendMessage({ prompt: 'turn A', mode: 'AGENT', clientRequestId: 'req-stopped' })
  await h.handleAbort()
  await h.sendMessage({ prompt: 'turn B', mode: 'AGENT', clientRequestId: 'req-after-stop' })
  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-stopped',
    topic: 'STALE_STOPPED',
    officialPermit: 'permit-stopped',
  })
  assert.equal(h.showPptConfigDialog.value, false, 'stopped turn clientRequestId must stay invalidated')

  // Conversation switch invalidates req-after-stop even if switching back later
  currentConversationId.value = 'conv-b'
  await Vue.nextTick()
  currentConversationId.value = 'conv-a'
  await Vue.nextTick()
  await h.sendMessage({ prompt: 'turn C', mode: 'AGENT', clientRequestId: 'req-back-on-a' })
  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-after-stop',
    topic: 'STALE_SWITCHED',
    officialPermit: 'permit-switched',
  })
  assert.equal(h.showPptConfigDialog.value, false, 'switched-away turn clientRequestId must stay invalidated')

  // Unmount invalidates req-back-on-a
  for (const fn of unmountCbs) fn()
  emitClientAction({
    action: 'ppt_config_required',
    conversationId: 'conv-a',
    clientRequestId: 'req-back-on-a',
    topic: 'STALE_UNMOUNTED',
    officialPermit: 'permit-unmounted',
  })
  assert.equal(h.showPptConfigDialog.value, false, 'unmounted turn clientRequestId must stay invalidated')
})
