// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// TDD tests for INTERFACE.md §7 (Official AI one-time image confirmation gate, dev-board#2863):
//   - QuestionCard.vue 2-button & 3-button official_image cards (normal option style, never "已取消")
//   - Clicking "换账户 / Switch account" sends ask_user_answer + opens Settings › AI without PUT active
//   - PPT config dialog carries back officialPermit verbatim and sends it at most once
//   - Retry missing PPT pages 409 official_image_required modal + one-shot permit resend / switch account
//   - api.js 409 error propagation (reason / officialPermit / provider) + logBody suppression
//   - All 20 locales translated & exact §7.2 wording rules (never says "没有图片模型")

import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { JSDOM } from 'jsdom'
import { compileScript, compileTemplate, parse as parseSfc } from 'vue/compiler-sfc'

const sharedDom = new JSDOM('<!doctype html><html><body><div id="app"></div></body></html>')
globalThis.window = sharedDom.window
globalThis.document = sharedDom.window.document
globalThis.SVGElement = sharedDom.window.SVGElement
globalThis.Element = sharedDom.window.Element
globalThis.Node = sharedDom.window.Node
const Vue = await import('vue')
const { formatAskUserAnswer } = await import('../../src/utils/askUserAnswer.mjs')
const { ownAiProviderDisplayName } = await import('../../src/utils/ownAiAccounts.js')

const HERE = path.dirname(fileURLToPath(import.meta.url))
const SRC = path.resolve(HERE, '../../src')
const readSrc = (rel) => fs.readFileSync(path.join(SRC, rel), 'utf8')

function compileQuestionCard() {
  const relPath = 'components/AgentMessage/QuestionCard.vue'
  const source = readSrc(relPath)
  const { descriptor } = parseSfc(source, { filename: relPath })
  const compiledScript = compileScript(descriptor, { id: 'qcard-test', inlineTemplate: false })
  const tpl = compileTemplate({
    source: descriptor.template.content,
    filename: relPath,
    id: 'qcard-test',
    compilerOptions: { bindingMetadata: compiledScript.bindings },
  })
  assert.deepEqual(tpl.errors, [], 'QuestionCard template compile errors')
  const renderBody = tpl.code
    .replace(/^import \{([\s\S]*?)\} from "vue"$/m, 'const {$1} = Vue')
    .replace(/import \{([\s\S]*?)\} from "vue"/g, 'const {$1} = Vue')
    .replace(/\bas\b/g, ':')
    .replace('export function render', 'function render')
  const render = new Function('Vue', renderBody + '\nreturn render')(Vue)

  const scriptBody = compiledScript.content
    .replace(/^\s*import[\s\S]*?from\s+['"][^'"]+['"]\s*;?\s*$/gm, '')
    .replace(/export\s+default\s+/, 'return ')
  const MarkdownPreview = { name: 'MarkdownPreview', props: ['content'], template: '<div class="md-stub">{{ content }}</div>' }
  const comp = new Function(
    'computed', 'nextTick', 'ref', 'watch', 'MarkdownPreview', 'humanizeToolNames',
    scriptBody
  )(Vue.computed, Vue.nextTick, Vue.ref, Vue.watch, MarkdownPreview, (s) => s)
  comp.render = render
  return comp
}

// ---- 1. QuestionCard.vue: 2-button & 3-button official_image cards ----

test('QuestionCard: 2-button official_image card uses normal option style (not Confirm/Cancel) and never marks option #2 as 已取消', async () => {
  const QCard = compileQuestionCard()
  const root = sharedDom.window.document.createElement('div')
  sharedDom.window.document.body.appendChild(root)
  const answers = []
  const state = Vue.reactive({
    actionable: true,
    answered: false,
    answer: null,
  })
  const app = Vue.createApp({
    render() {
      return Vue.h(QCard, {
        kind: 'ask_user',
        questionId: 'ask-img-1',
        header: '图片生成',
        text: '用你自己的 OpenAI 账户，暂时不能在这里生成图片。要怎么做？',
        options: [
          '用官方 AI 做这一次（从余额扣费）',
          '换账户',
        ],
        descriptions: [
          '这次的内容会发给官方 AI；只对这一次有效',
          '打开设置，由你来选；现在什么都不会改',
        ],
        allowOther: false,
        multiSelect: false,
        confirmKind: 'official_image',
        actionable: state.actionable,
        answered: state.answered,
        answer: state.answer,
        onAnswer: (payload) => answers.push(payload),
      })
    },
  })
  app.config.globalProperties.$t = (k) => (k === 'assignments.confirmCard.cancelled' ? '已取消' : k)
  app.config.warnHandler = () => {}
  app.mount(root)
  await Vue.nextTick()

  // Must NOT render 2-button confirm-card layout
  assert.equal(root.querySelector('.q-confirm-actions'), null, '2-button official_image must use normal .q-choices layout')
  const choices = [...root.querySelectorAll('.q-choice')]
  assert.equal(choices.length, 2, 'must render both options without Other')
  assert.equal(root.querySelectorAll('.q-choice.is-chosen').length, 0, 'no option may be pre-selected on open')
  assert.equal(choices.some((c) => c.hasAttribute('autofocus')), false, 'no option may steal autofocus')
  // Pressing Enter on the card right after open must NOT submit option #1
  root.querySelector('.question-card').dispatchEvent(new sharedDom.window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))
  await Vue.nextTick()
  assert.equal(answers.length, 0, 'pressing Enter on open card must not auto-submit option #1')
  assert.match(choices[0].textContent, /这次的内容会发给官方 AI/)
  assert.match(choices[1].textContent, /打开设置，由你来选/)

  // Click option #2 ("换账户") -> emits answer with confirmKind
  choices[1].click()
  await Vue.nextTick()
  assert.equal(answers.length, 1)
  assert.equal(answers[0].confirmKind, 'official_image')
  assert.deepEqual(answers[0].selected, ['换账户'])

  // After answered with option #2: must NOT show "已取消"
  state.actionable = false
  state.answered = true
  state.answer = { selected: ['换账户'], other: '' }
  await Vue.nextTick()
  assert.ok(!root.textContent.includes('已取消'), 'option #2 on official_image must NEVER render as 已取消')
  assert.equal(root.querySelectorAll('.q-choice')[1].classList.contains('is-chosen'), true)

  app.unmount()
  root.remove()
})

test('QuestionCard: 3-button official_image card (整份 PPT) renders all 3 options with descriptions and submits once', async () => {
  const QCard = compileQuestionCard()
  const root = sharedDom.window.document.createElement('div')
  sharedDom.window.document.body.appendChild(root)
  const answers = []
  const app = Vue.createApp({
    render() {
      return Vue.h(QCard, {
        kind: 'ask_user',
        questionId: 'ask-ppt-1',
        header: 'PPT 生成',
        text: '用你自己的 DeepSeek 账户，暂时不能在这里生成图片。制作《年度合规汇报》要怎么做？',
        options: [
          '用官方 AI 做这一次（从余额扣费）',
          '换账户',
          '让 AI 在打开的 PPT 里逐页写',
        ],
        descriptions: [
          '这次的内容会发给官方 AI；只对这一次有效',
          '打开设置，由你来选；现在什么都不会改',
          '用你自己的账户，没有 AI 配图',
        ],
        allowOther: false,
        multiSelect: false,
        confirmKind: 'official_image',
        actionable: true,
        onAnswer: (payload) => answers.push(payload),
      })
    },
  })
  app.config.globalProperties.$t = (k) => k
  app.config.warnHandler = () => {}
  app.mount(root)
  await Vue.nextTick()

  const choices = [...root.querySelectorAll('.q-choice')]
  assert.equal(choices.length, 3, 'must render all 3 deck options and no Other')
  assert.match(choices[2].textContent, /让 AI 在打开的 PPT 里逐页写/)
  assert.match(choices[2].textContent, /用你自己的账户，没有 AI 配图/)

  choices[2].click()
  choices[0].click() // second click must be ignored
  await Vue.nextTick()
  assert.equal(answers.length, 1)
  assert.deepEqual(answers[0].selected, ['让 AI 在打开的 PPT 里逐页写'])
  assert.equal(answers[0].confirmKind, 'official_image')

  app.unmount()
  root.remove()
})

// ---- 2. ChatInterface.vue: Switch account opens Settings without PUT active ----

test('ChatInterface handleQuestionAnswer: clicking Switch account on official_image sends answer and opens Settings without PUT active', async () => {
  const { isSwitchAccountChoice } = await import('../../src/utils/officialImageConfirm.js')
  const chat = readSrc('components/ChatInterface.vue')
  const start = chat.indexOf('       handleQuestionAnswer: async (option) => {')
  const blockEnd = chat.indexOf('\n       // Upload Dialog', start)
  assert.ok(start > 0 && blockEnd > start, 'must locate handleQuestionAnswer in ChatInterface.vue')
  const fnSrc = chat.slice(start + '       handleQuestionAnswer: '.length, blockEnd).replace(/,\s*$/, '')

  const sentMessages = []
  const openedSettings = []
  const putActiveCalls = []
  const bubbles = Vue.ref([
    {
      role: 'ASSISTANT',
      question: {
        kind: 'ask_user',
        id: 'ask-img-2',
        confirmKind: 'official_image',
        options: ['用官方 AI 做这一次（从余额扣费）', '换账户'],
        descriptions: ['...', '...'],
        answered: false,
        answer: null,
      },
    },
  ])

  const handler = new Function(
    'bubbles', 'formatAskUserAnswer', 'isEnglish', 'sendMessage', 'activeDocChip', 'props',
    'openAiAccountSettings', 'isSwitchAccountChoice', 't', 'confirmAssignmentCard',
    'currentConversationId', 'currentModelId', 'uni', 'emit', 'scrollToBottom', 'errorText',
    'continuationMode', 'currentSkillIds', 'setOwnAiActive',
    `return (${fnSrc})`
  )(
    bubbles, formatAskUserAnswer, () => false,
    async (payload) => { sentMessages.push(payload) },
    Vue.ref(null), { projectId: '1', activeTab: null, activeTabPane: '' },
    (p) => openedSettings.push(p ?? ''),
    isSwitchAccountChoice,
    (k) => k,
    async () => { throw new Error('must not call confirmAssignmentCard') },
    Vue.ref('conv-1'), Vue.ref('deepseek-v4-pro'),
    { showToast: () => {}, $emit: () => {} }, () => {}, () => {}, () => '',
    () => 'AGENT', () => [],
    () => { putActiveCalls.push('PUT') }
  )

  // Option #2: "换账户" -> sends ask_user_answer AND opens Settings › AI, ZERO PUT active calls
  await handler({
    kind: 'ask_user',
    id: 'ask-img-2',
    question: '用你自己的 OpenAI 账户，暂时不能在这里生成图片。',
    selected: ['换账户'],
    other: '',
    confirmKind: 'official_image',
  })
  assert.equal(sentMessages.length, 1, 'must still send <ask_user_answer> to backend')
  assert.match(sentMessages[0].prompt, /<ask_user_answer id="ask-img-2">/)
  assert.deepEqual(openedSettings, [''], 'must open Settings › AI account section')
  assert.deepEqual(putActiveCalls, [], 'must NEVER call PUT /api/ai/own-account/active')

  // Option #1: "用官方 AI 做这一次（从余额扣费）" -> sends answer, does NOT open Settings
  openedSettings.length = 0
  sentMessages.length = 0
  await handler({
    kind: 'ask_user',
    id: 'ask-img-2',
    question: '用你自己的 OpenAI 账户，暂时不能在这里生成图片。',
    selected: ['用官方 AI 做这一次（从余额扣费）'],
    other: '',
    confirmKind: 'official_image',
  })
  assert.equal(sentMessages.length, 1)
  assert.deepEqual(openedSettings, [], 'option #1 must not open Settings')
})

// ---- 3. PPT Config Dialog carries officialPermit once; Retry Missing Modal handles 409 ----

test('ChatInterface PPT config dialog carries officialPermit verbatim, sends it at most once, and handles 409 official_permit_invalid', async () => {
  const { isOfficialPermitInvalid } = await import('../../src/utils/officialImageConfirm.js')
  const chat = readSrc('components/ChatInterface.vue')
  const start = chat.indexOf('    // --- PPT Config Logic ---')
  const end = chat.indexOf('    // PPT 生成结果（SSE ppt_generation_result', start)
  assert.ok(start > 0 && end > start, 'must locate PPT Config Logic block')
  const blockSrc = chat.slice(start, end)

  const performCalls = []
  const toasts = []
  let nextPerformErr = null
  const bubbles = Vue.ref([])
  const h = new Function(
    'ref', 'bubbles', 'currentConversationId', 'performPptGeneration', 'pptResultSeq', 't', 'uni', 'console', 'isOfficialPermitInvalid', 'props',
    `${blockSrc}\nreturn { showPptConfigDialog, pptConfigData, pptExportEditable, cancelPptConfig, confirmPptGeneration }`
  )(
    Vue.ref, bubbles, Vue.ref('conv-ppt'),
    async (params) => {
      performCalls.push(structuredClone(params))
      if (nextPerformErr) throw nextPerformErr
      return { status: 'started' }
    },
    0, (k) => k, { showToast: (o) => toasts.push(o.title) }, { error() {}, log() {} },
    isOfficialPermitInvalid, {}
  )

  // Rapid double-click on confirmPptGeneration -> permit sent ONLY ONCE
  h.pptConfigData.value = { action: 'ppt_config_required', topic: '合规汇报', projectId: '9', officialPermit: 'permit-deck-once' }
  h.showPptConfigDialog.value = true
  await Promise.all([h.confirmPptGeneration(), h.confirmPptGeneration()])
  assert.equal(performCalls.length, 1, 'officialPermit must be sent at most once')
  assert.equal(performCalls[0].officialPermit, 'permit-deck-once')
  assert.equal(h.pptConfigData.value, null)

  // Closing dialog discards permit and never calls backend
  performCalls.length = 0
  h.pptConfigData.value = { action: 'ppt_config_required', topic: '合规汇报', projectId: '9', officialPermit: 'permit-discarded' }
  h.showPptConfigDialog.value = true
  h.cancelPptConfig()
  assert.equal(h.pptConfigData.value, null)
  assert.equal(performCalls.length, 0)

  // 409 official_permit_invalid shows specific plain-language notice
  toasts.length = 0
  nextPerformErr = Object.assign(new Error('expired'), { status: 409, reason: 'official_permit_invalid' })
  h.pptConfigData.value = { action: 'ppt_config_required', topic: '合规汇报', projectId: '9', officialPermit: 'permit-expired' }
  await h.confirmPptGeneration()
  assert.deepEqual(toasts, ['chat.officialImagePermitInvalid'])
})

test('ChatInterface retryMissingPages: 409 official_image_required opens modal, button 1 sends permit once, button 2 opens Settings without POST', async () => {
  const { extractOfficialImageRetryRequired, isOfficialPermitInvalid } = await import('../../src/utils/officialImageConfirm.js')
  const chat = readSrc('components/ChatInterface.vue')
  const start = chat.indexOf('    const officialImageRetryDialog = ref(null)')
  const end = chat.indexOf('    // --- Rollback Functions ---', start)
  assert.ok(start > 0 && end > start, 'must locate retryMissingPages block')
  const blockSrc = chat.slice(start, end)

  const retryCalls = []
  const openedSettings = []
  let retryHandler = null
  const h = new Function(
    'ref', 'reactive', 'watch', 'nextTick', 'uni', 't', 'retryMissingPptPages', 'openAiAccountSettings',
    'extractOfficialImageRetryRequired', 'isOfficialPermitInvalid', 'ownAiProviderDisplayName',
    `${blockSrc}\nreturn { retryMissingPages, officialImageRetryDialog, confirmOfficialImageRetry, switchAccountFromOfficialImageRetry, cancelOfficialImageRetry }`
  )(
    Vue.ref, Vue.reactive, Vue.watch, Vue.nextTick,
    { showModal: (o) => o.success({ confirm: true }), showToast: () => {} },
    (k, p) => (p ? `${k}:${JSON.stringify(p)}` : k),
    async (body) => {
      retryCalls.push(JSON.parse(JSON.stringify(body)))
      return retryHandler(body)
    },
    (p) => openedSettings.push(p ?? ''),
    extractOfficialImageRetryRequired,
    isOfficialPermitInvalid,
    ownAiProviderDisplayName
  )

  const bubble = Vue.reactive({
    pptRetry: {
      state: 'idle',
      error: '',
      body: { conversationId: 'c1', projectId: 'p1', fileId: 42, exportEditable: false },
    },
  })

  // First POST without permit -> backend returns 409 official_image_required
  retryHandler = async () => {
    throw Object.assign(new Error('official image required'), {
      status: 409,
      reason: 'official_image_required',
      officialPermit: 'permit-retry-777',
      provider: 'openai',
    })
  }
  await h.retryMissingPages(bubble)
  assert.equal(retryCalls.length, 1)
  assert.equal(retryCalls[0].officialPermit, undefined, 'first POST must NOT carry a permit')
  assert.equal(bubble.pptRetry.state, 'idle')
  assert.equal(bubble.pptRetry.error, '')
  assert.ok(h.officialImageRetryDialog.value, '409 must open the retry official-image modal')
  assert.equal(h.officialImageRetryDialog.value.officialPermit, 'permit-retry-777')
  assert.equal(h.officialImageRetryDialog.value.providerName, 'OpenAI')

  // Button 1 ("Use Official AI once") -> sends permit AT MOST ONCE even if clicked twice
  retryCalls.length = 0
  retryHandler = async () => ({ status: 'started' })
  await Promise.all([h.confirmOfficialImageRetry(), h.confirmOfficialImageRetry()])
  assert.equal(retryCalls.length, 1, 'retry permit must be sent at most once')
  assert.equal(retryCalls[0].officialPermit, 'permit-retry-777')
  assert.equal(h.officialImageRetryDialog.value, null)
  assert.equal(bubble.pptRetry.state, 'started')

  // Re-trigger 409 -> Button 2 ("Switch account") opens Settings and sends NO second POST
  bubble.pptRetry.state = 'idle'
  retryCalls.length = 0
  retryHandler = async () => {
    throw Object.assign(new Error('official image required'), {
      status: 409,
      reason: 'official_image_required',
      officialPermit: 'permit-retry-888',
      provider: 'deepseek',
    })
  }
  await h.retryMissingPages(bubble)
  retryCalls.length = 0
  h.switchAccountFromOfficialImageRetry()
  assert.equal(h.officialImageRetryDialog.value, null)
  assert.deepEqual(retryCalls, [], 'Switch account must NOT retry POST')
  assert.deepEqual(openedSettings, [''], 'Switch account must open Settings › AI')
})

test('Retry missing modal: both options use neutral styling, Cancel gets initial focus, and pressing Enter right after open sends 0 permit requests', async () => {
  const chat = readSrc('components/ChatInterface.vue')
  const modalStart = chat.indexOf('<!-- Official AI one-time image confirmation modal')
  const modalEnd = chat.indexOf('<!-- 1. Header Actions', modalStart)
  assert.ok(modalStart > 0 && modalEnd > modalStart, 'must locate retry modal template')
  const modalTemplate = chat.slice(modalStart, modalEnd)

  // Both options must share neutral styling (no is-primary green pre-highlight on option #1)
  assert.ok(!modalTemplate.includes('is-primary'), 'option #1 must NOT have is-primary pre-highlight styling')
  assert.match(modalTemplate, /ref="officialImageRetryCancelBtn"/, 'Cancel button must carry ref for initial focus')

  // Compile and mount the real modal template + real focus/cancel/confirm logic in JSDOM
  const cleanTpl = modalTemplate
    .replace(/v-awd-modal="[^"]*"/g, '')
    .replace(/<view\b/g, '<div')
    .replace(/<\/view>/g, '</div>')
    .replace(/<text\b/g, '<span')
    .replace(/<\/text>/g, '</span>')
    .replace(/@tap\.stop\b/g, '@click.stop')
    .replace(/@tap=/g, '@click=')
  const tpl = compileTemplate({ source: cleanTpl, filename: 'retry-modal.vue', id: 'retry-modal-test' })
  assert.deepEqual(tpl.errors, [], 'retry modal template compile errors')
  const renderBody = tpl.code
    .replace(/^import \{([\s\S]*?)\} from "vue"$/m, 'const {$1} = Vue')
    .replace(/import \{([\s\S]*?)\} from "vue"/g, 'const {$1} = Vue')
    .replace(/\bas\b/g, ':')
    .replace('export function render', 'function render')
  const render = new Function('Vue', renderBody + '\nreturn render')(Vue)

  const { extractOfficialImageRetryRequired, isOfficialPermitInvalid } = await import('../../src/utils/officialImageConfirm.js')
  const start = chat.indexOf('    const officialImageRetryDialog = ref(null)')
  const end = chat.indexOf('    // --- Rollback Functions ---', start)
  const blockSrc = chat.slice(start, end)

  const permitRequests = []
  const h = new Function(
    'ref', 'reactive', 'watch', 'nextTick', 'uni', 't', 'retryMissingPptPages', 'openAiAccountSettings',
    'extractOfficialImageRetryRequired', 'isOfficialPermitInvalid', 'ownAiProviderDisplayName',
    `${blockSrc}\nreturn { retryMissingPages, officialImageRetryDialog, officialImageRetryCancelBtn, confirmOfficialImageRetry, switchAccountFromOfficialImageRetry, cancelOfficialImageRetry }`
  )(
    Vue.ref, Vue.reactive, Vue.watch, Vue.nextTick,
    { showModal: (o) => o.success({ confirm: true }), showToast: () => {} },
    (k) => k,
    async (body) => {
      if (body && body.officialPermit) permitRequests.push(body)
      throw Object.assign(new Error('need official'), { status: 409, reason: 'official_image_required', officialPermit: 'permit-enter-test', provider: 'openai' })
    },
    () => {},
    extractOfficialImageRetryRequired,
    isOfficialPermitInvalid,
    ownAiProviderDisplayName
  )

  const root = sharedDom.window.document.createElement('div')
  sharedDom.window.document.body.appendChild(root)
  const app = Vue.createApp({
    setup() { return h },
    render,
  })
  app.config.globalProperties.$t = (k) => k
  app.config.warnHandler = () => {}
  app.mount(root)

  const bubble = Vue.reactive({ pptRetry: { state: 'idle', error: '', body: { fileId: 1 } } })
  await h.retryMissingPages(bubble)
  await Vue.nextTick()
  await Vue.nextTick()

  // Cancel button must be the activeElement immediately after opening
  const cancelBtn = root.querySelector('[data-official-image-action="cancel"]')
  assert.ok(cancelBtn, 'Cancel button must render')
  assert.equal(sharedDom.window.document.activeElement, cancelBtn, 'initial focus must land on Cancel')

  // Simulate pressing Enter on the focused element (native button activation on Enter triggers click)
  const enterEvt = new sharedDom.window.KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true })
  sharedDom.window.document.activeElement.dispatchEvent(enterEvt)
  if (!enterEvt.defaultPrevented && sharedDom.window.document.activeElement.tagName === 'BUTTON') {
    sharedDom.window.document.activeElement.click()
  }
  await Vue.nextTick()

  assert.equal(permitRequests.length, 0, 'pressing Enter right after opening modal must send 0 permit requests')
  assert.equal(h.officialImageRetryDialog.value, null, 'pressing Enter on focused Cancel closes the modal safely')

  // Reopen and verify pressing Esc also closes safely with 0 permit requests
  await h.retryMissingPages(bubble)
  await Vue.nextTick()
  await Vue.nextTick()
  assert.ok(h.officialImageRetryDialog.value, 'modal should reopen')
  const mask = root.querySelector('.awd-dialog-mask')
  mask.dispatchEvent(new sharedDom.window.KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
  await Vue.nextTick()
  assert.equal(permitRequests.length, 0, 'pressing Esc right after opening modal must send 0 permit requests')
  assert.equal(h.officialImageRetryDialog.value, null, 'pressing Esc closes the modal safely')

  app.unmount()
  root.remove()
})

// ---- 4. api.js: 409 reason/officialPermit/provider propagation & no permit logging ----

test('api.js performPptGeneration and retryMissingPptPages propagate 409 reason/officialPermit/provider and suppress logBody for permits', async () => {
  const api = readSrc('services/api.js')
  const start = api.indexOf('function pptErrorMeta(err)')
  const end = api.indexOf('/**\n * 停止一个正在跑的后台任务', start)
  assert.ok(start > 0 && end > start)
  const snippet = api.slice(start, end).replaceAll('export function', 'function')

  const calls = []
  let nextReject = null
  const requestStub = async (opts) => {
    calls.push(opts)
    if (nextReject) throw nextReject
    return { status: 'started' }
  }
  const { performPptGeneration, retryMissingPptPages } = new Function(
    'request',
    `${snippet}\nreturn { performPptGeneration, retryMissingPptPages }`
  )(requestStub)

  // Suppress logBody when officialPermit is present
  await performPptGeneration({ topic: 'T', officialPermit: 'secret-permit-1' })
  assert.equal(calls[0].logBody, false, 'officialPermit must never be logged by request()')

  // 409 official_permit_invalid on performPptGeneration
  nextReject = Object.assign(new Error('invalid'), { status: 409, data: { status: 'error', reason: 'official_permit_invalid', message: 'invalid' } })
  await assert.rejects(
    () => performPptGeneration({ topic: 'T', officialPermit: 'expired' }),
    (err) => err.status === 409 && err.reason === 'official_permit_invalid'
  )

  // 409 official_image_required on retryMissingPptPages
  nextReject = Object.assign(new Error('need official'), {
    status: 409,
    data: { reason: 'official_image_required', officialPermit: 'permit-xyz', provider: 'openai' },
  })
  await assert.rejects(
    () => retryMissingPptPages({ fileId: 1 }),
    (err) => err.status === 409 && err.reason === 'official_image_required' && err.officialPermit === 'permit-xyz' && err.provider === 'openai'
  )
})

test('R1: both PPT endpoints suppress request/response body logs (including first 409 permit) while keeping error metadata in memory', async () => {
  const api = readSrc('services/api.js')
  const requestBlock = api.slice(api.indexOf('async function request(options) {'), api.indexOf('// 查询公司基础信息'))
  const retryStart = api.indexOf('export function retryMissingPptPages(')
  const retryEnd = api.indexOf('\n}\n', retryStart) + 3
  const functions = api.slice(api.indexOf('function pptErrorMeta('), retryEnd).replaceAll('export function', 'function')

  const logs = []
  const consoleStub = Object.fromEntries(['log', 'warn', 'error'].map((k) => [k, (...v) => logs.push(v)]))
  let nextResponse = null
  const uni = {
    request: (opts) => {
      queueMicrotask(() => {
        if (nextResponse.fail) opts.fail(nextResponse.fail)
        else opts.success(nextResponse)
      })
      return {}
    },
  }
  const { performPptGeneration, retryMissingPptPages } = new Function(
    'noteAnswer', 'uni', 'console', 'getCloudAccountGeneration', 'getApiBaseUrl', 'getAuthHeaders', 'needsCloudEpoch', 't',
    `${requestBlock}\n${functions}\nreturn { performPptGeneration, retryMissingPptPages }`
  )(() => null, uni, consoleStub, () => 1, () => 'http://localhost:9999', () => ({}), () => false, (k) => k)

  // 1) First retryMissingPptPages (NO officialPermit in request) gets 409 carrying issued permit
  nextResponse = {
    statusCode: 409,
    data: {
      reason: 'official_image_required',
      officialPermit: 'SYNTHETIC_RETRY_409_PERMIT',
      provider: 'deepseek',
      message: 'Confirm once',
    },
    header: {},
  }
  await assert.rejects(
    retryMissingPptPages({ conversationId: 'SYNTHETIC_RETRY_CONV', projectId: 100, fileId: 555 }),
    (e) => e.status === 409 && e.reason === 'official_image_required' && e.officialPermit === 'SYNTHETIC_RETRY_409_PERMIT' && e.provider === 'deepseek'
  )
  const logTextAfterRetry = JSON.stringify(logs)
  assert.equal(logTextAfterRetry.includes('SYNTHETIC_RETRY_409_PERMIT'), false, 'first 409 response permit must NEVER be logged')
  assert.equal(logTextAfterRetry.includes('SYNTHETIC_RETRY_CONV'), false, 'retry request body must NEVER be logged')

  // 2) performPptGeneration (without permit AND with permit) must also never log request or response body
  logs.length = 0
  nextResponse = {
    statusCode: 409,
    data: {
      reason: 'official_image_required',
      officialPermit: 'SYNTHETIC_DECK_409_PERMIT',
      provider: 'openai',
      message: 'Confirm once',
    },
    header: {},
  }
  await assert.rejects(
    performPptGeneration({ topic: 'SYNTHETIC_DECK_TOPIC', projectId: 100 }),
    (e) => e.status === 409 && e.reason === 'official_image_required' && e.officialPermit === 'SYNTHETIC_DECK_409_PERMIT'
  )
  const logTextAfterDeck = JSON.stringify(logs)
  assert.equal(logTextAfterDeck.includes('SYNTHETIC_DECK_409_PERMIT'), false, 'deck 409 response permit must NEVER be logged')
  assert.equal(logTextAfterDeck.includes('SYNTHETIC_DECK_TOPIC'), false, 'deck request body must NEVER be logged')
})

test('R2: Stop, conversation switch, new message, and unmount clear both dialogs/permits and block late client_action and late 409 responses', async () => {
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

  const deckCalls = []
  const retryCalls = []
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
    [
      chat.slice(pptStart, pptEnd),
      chat.slice(abortStart, abortEnd),
      chat.slice(sendStart, sendEnd),
      chat.slice(clientActionStart, clientActionEnd),
      'return { showPptConfigDialog, pptConfigData, officialImageRetryDialog, confirmPptGeneration, retryMissingPages, confirmOfficialImageRetry, handleAbort, sendMessage }',
    ].join('\n')
  )(
    Vue.ref, Vue.reactive, Vue.watch, Vue.nextTick, (fn) => unmountCbs.push(fn),
    bubbles, currentConversationId, isStreaming, { assistantFileOpen: false },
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
    async () => ({ status: 'sent' }), { ownerStillCurrent: () => true }, () => false, null,
    (k) => k, { showToast() {}, showModal: (o) => o.success({ confirm: true }), $emit() {} }, { error() {}, log() {} },
    extractOfficialImageRetryRequired, isOfficialPermitInvalid, ownAiProviderDisplayName,
    async () => { isStreaming.value = false }
  )

  const makeDeferred = () => {
    let reject
    const promise = new Promise((_, rej) => { reject = rej })
    return { promise, reject }
  }
  const makeRetry409 = (permit) => Object.assign(new Error('need official'), {
    status: 409, reason: 'official_image_required', officialPermit: permit, provider: 'deepseek',
  })

  // --- Scenario A: Stop (handleAbort) ---
  h.pptConfigData.value = { action: 'ppt_config_required', topic: 'T', projectId: 1, officialPermit: 'permit-stop-deck' }
  h.showPptConfigDialog.value = true
  h.officialImageRetryDialog.value = { msg: Vue.reactive({ pptRetry: { state: 'idle', body: { fileId: 1 } } }), retry: { body: { fileId: 1 } }, officialPermit: 'permit-stop-retry' }
  // Also start an in-flight retryMissingPages whose 409 will arrive AFTER Stop
  const bubbleStop = Vue.reactive({ pptRetry: { state: 'idle', error: '', body: { conversationId: 'conv-a', fileId: 11 } } })
  retryDeferred = makeDeferred()
  const pendingStopRetry = h.retryMissingPages(bubbleStop)
  await Vue.nextTick()

  await h.handleAbort()
  assert.equal(h.showPptConfigDialog.value, false, 'Stop must close PPT config dialog')
  assert.equal(h.pptConfigData.value, null, 'Stop must discard PPT config permit')
  assert.equal(h.officialImageRetryDialog.value, null, 'Stop must close retry modal and discard permit')

  // Calling confirm handlers after Stop must send 0 permit requests
  await h.confirmPptGeneration()
  await h.confirmOfficialImageRetry()
  assert.equal(deckCalls.length, 0, 'Stop must prevent PPT config permit submission')
  assert.equal(retryCalls.filter((c) => c.officialPermit).length, 0, 'Stop must prevent retry permit submission')

  // Late client_action after Stop must NOT re-open config dialog
  clientActionCb({ action: 'ppt_config_required', topic: 'Late', officialPermit: 'permit-late-stop' })
  assert.equal(h.showPptConfigDialog.value, false, 'late client_action after Stop must not re-open config dialog')
  assert.equal(h.pptConfigData.value, null, 'late client_action after Stop must not store permit')

  // Late 409 after Stop must NOT re-open retry modal
  retryDeferred.reject(makeRetry409('permit-late-409-stop'))
  await pendingStopRetry
  assert.equal(h.officialImageRetryDialog.value, null, 'late 409 after Stop must not re-open retry modal')
  assert.equal(bubbleStop.pptRetry.state, 'idle')

  // --- Scenario B: New message (sendMessage) ---
  // Re-open via new turn first: sendMessage clears stale dialogs & re-allows new turn's client_action
  h.pptConfigData.value = { action: 'ppt_config_required', topic: 'Old', officialPermit: 'permit-old-msg' }
  h.showPptConfigDialog.value = true
  h.officialImageRetryDialog.value = { msg: bubbleStop, retry: { body: { fileId: 11 } }, officialPermit: 'permit-old-retry' }
  const bubbleMsg = Vue.reactive({ pptRetry: { state: 'idle', error: '', body: { conversationId: 'conv-a', fileId: 12 } } })
  retryDeferred = makeDeferred()
  const pendingMsgRetry = h.retryMissingPages(bubbleMsg)
  await Vue.nextTick()

  await h.sendMessage({ prompt: 'new turn', mode: 'AGENT' })
  assert.equal(h.showPptConfigDialog.value, false, 'sendMessage must close stale PPT config dialog')
  assert.equal(h.pptConfigData.value, null, 'sendMessage must discard stale PPT config permit')
  assert.equal(h.officialImageRetryDialog.value, null, 'sendMessage must close stale retry modal')

  // Late 409 from before sendMessage must NOT open retry modal
  retryDeferred.reject(makeRetry409('permit-late-409-msg'))
  await pendingMsgRetry
  assert.equal(h.officialImageRetryDialog.value, null, 'late 409 from before sendMessage must not open retry modal')

  // Legitimate client_action from the NEW turn MUST work
  clientActionCb({ action: 'ppt_config_required', topic: 'Fresh Turn', officialPermit: 'permit-fresh-turn' })
  assert.equal(h.showPptConfigDialog.value, true, 'new turn client_action must open PPT config dialog')
  assert.equal(h.pptConfigData.value?.officialPermit, 'permit-fresh-turn')

  // --- Scenario C: Conversation switch ---
  h.officialImageRetryDialog.value = { msg: bubbleMsg, retry: { body: { fileId: 12 } }, officialPermit: 'permit-switch-retry' }
  const bubbleSwitch = Vue.reactive({ pptRetry: { state: 'idle', error: '', body: { conversationId: 'conv-a', fileId: 13 } } })
  retryDeferred = makeDeferred()
  const pendingSwitchRetry = h.retryMissingPages(bubbleSwitch)
  await Vue.nextTick()

  currentConversationId.value = 'conv-b'
  await Vue.nextTick()
  assert.equal(h.showPptConfigDialog.value, false, 'switching conversation must close PPT config dialog')
  assert.equal(h.pptConfigData.value, null, 'switching conversation must discard PPT config permit')
  assert.equal(h.officialImageRetryDialog.value, null, 'switching conversation must close retry modal')

  // Late client_action & late 409 from conv-a after switching to conv-b must NOT open dialogs
  clientActionCb({ action: 'ppt_config_required', conversationId: 'conv-a', topic: 'Stale Conv A', officialPermit: 'permit-late-switch' })
  assert.equal(h.showPptConfigDialog.value, false, 'late client_action after conversation switch must not open config dialog')
  retryDeferred.reject(makeRetry409('permit-late-409-switch'))
  await pendingSwitchRetry
  assert.equal(h.officialImageRetryDialog.value, null, 'late 409 after conversation switch must not open retry modal')

  // --- Scenario D: Page close / unmount (onBeforeUnmount) ---
  await h.sendMessage({ prompt: 'turn on conv-b', mode: 'AGENT' })
  clientActionCb({ action: 'ppt_config_required', topic: 'Before Close', officialPermit: 'permit-unmount-deck' })
  assert.equal(h.showPptConfigDialog.value, true)
  h.officialImageRetryDialog.value = { msg: bubbleSwitch, retry: { body: { fileId: 13 } }, officialPermit: 'permit-unmount-retry' }
  const bubbleUnmount = Vue.reactive({ pptRetry: { state: 'idle', error: '', body: { conversationId: 'conv-b', fileId: 14 } } })
  retryDeferred = makeDeferred()
  const pendingUnmountRetry = h.retryMissingPages(bubbleUnmount)
  await Vue.nextTick()

  for (const fn of unmountCbs) fn()
  assert.equal(h.showPptConfigDialog.value, false, 'unmount must close PPT config dialog')
  assert.equal(h.pptConfigData.value, null, 'unmount must discard PPT config permit')
  assert.equal(h.officialImageRetryDialog.value, null, 'unmount must close retry modal')

  clientActionCb({ action: 'ppt_config_required', topic: 'After Close', officialPermit: 'permit-late-unmount' })
  assert.equal(h.showPptConfigDialog.value, false, 'late client_action after unmount must not open config dialog')
  retryDeferred.reject(makeRetry409('permit-late-409-unmount'))
  await pendingUnmountRetry
  assert.equal(h.officialImageRetryDialog.value, null, 'late 409 after unmount must not open retry modal')

  await h.confirmPptGeneration()
  await h.confirmOfficialImageRetry()
  assert.equal(deckCalls.length, 0, 'no deck permit request should have been sent across all invalidated scenarios')
  assert.equal(retryCalls.filter((c) => c.officialPermit).length, 0, 'no retry permit request should have been sent across all invalidated scenarios')
})

// ---- 5. Copy & 20-locale guardrail ----

test('all 20 locales define officialImage* chat keys with real translations and exact INTERFACE.md §7.2 wording', () => {
  const localesRoot = path.join(SRC, 'locales')
  const locales = fs.readdirSync(localesRoot).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d)).sort()
  assert.equal(locales.length, 20)
  const keys = [
    'officialImageRetryTitle',
    'officialImageRetryBody',
    'officialImageUseOnceLabel',
    'officialImageUseOnceDesc',
    'officialImageSwitchLabel',
    'officialImageSwitchDesc',
    'officialImagePermitInvalid',
  ]
  const loadChat = (loc) => {
    const s = fs.readFileSync(path.join(localesRoot, loc, 'chat.js'), 'utf8').replace(/^\s*export\s+default\s*/m, 'return ')
    return new Function(s)()
  }
  const zh = loadChat('zh-CN')
  const en = loadChat('en-US')

  // Exact §7.2 button text verbatim
  assert.equal(zh.officialImageUseOnceLabel, '用官方 AI 做这一次（从余额扣费）')
  assert.equal(en.officialImageUseOnceLabel, 'Use Official AI once (charged to balance)')
  assert.equal(zh.officialImageSwitchLabel, '换账户')
  assert.equal(en.officialImageSwitchLabel, 'Switch account')
  // Wording rule: never claim provider "has no image model" (OpenAI has one, we just didn't wire it)
  assert.match(zh.officialImageRetryBody, /用你自己的 \{provider\} 账户，暂时不能在这里生成图片/)
  assert.doesNotMatch(zh.officialImageRetryBody, /没有图片模型/)

  for (const loc of locales) {
    const dict = loadChat(loc)
    for (const k of keys) {
      assert.ok(dict[k], `${loc}/chat.js missing ${k}`)
      if (loc !== 'en-US') {
        assert.notEqual(dict[k], en[k], `${loc}/chat.js.${k} must not remain untranslated English`)
      }
    }
  }
})
