// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// AI PPT 生成的最终结果（SSE ppt_generation_result）怎么落到对话里。
// 失败要当场说清「没生成出来、为什么、能做什么」；只做出一部分时不许报成功，要列出缺哪几页，
// 并给「只重新生成缺的页」的入口。「开始生成…请留意进度条」那条提示在结果到达后一律改写，
// 不能一直挂着「正在生成」。纯函数，不碰 i18n / uni：t 与 locale 由调用方传入。

export const PPT_RESULT_EVENT = 'ppt_generation_result'

const CODES = ['IMAGES_FAILED', 'IMAGES_BUSY', 'IMAGE_MODEL_UNAVAILABLE', 'TEXT_FAILED',
  'SERVICE_UNAVAILABLE', 'COMPONENT_OUTDATED', 'NOT_CONFIGURED', 'ACCOUNT', 'SAVE_FAILED', 'UNKNOWN']

const REASON_KEY = {
  IMAGES_FAILED: 'chat.pptReasonImagesFailed',
  IMAGES_BUSY: 'chat.pptReasonImagesBusy',
  IMAGE_MODEL_UNAVAILABLE: 'chat.pptReasonImageModelUnavailable',
  TEXT_FAILED: 'chat.pptReasonTextFailed',
  SERVICE_UNAVAILABLE: 'chat.pptReasonServiceUnavailable',
  COMPONENT_OUTDATED: 'chat.pptReasonComponentOutdated',
  NOT_CONFIGURED: 'chat.pptReasonNotConfigured',
  ACCOUNT: 'chat.pptReasonAccount',
  SAVE_FAILED: 'chat.pptReasonSaveFailed',
  UNKNOWN: 'chat.pptReasonUnknown',
}

const ACTION_KEY = {
  IMAGES_FAILED: 'chat.pptActionRetryOrEditable',
  IMAGES_BUSY: 'chat.pptActionRetryOrEditable',
  IMAGE_MODEL_UNAVAILABLE: 'chat.pptActionRetryOrEditable',
  SERVICE_UNAVAILABLE: 'chat.pptActionRetryOrEditable',
  UNKNOWN: 'chat.pptActionRetryOrEditable',
  TEXT_FAILED: 'chat.pptActionRetry',
  SAVE_FAILED: 'chat.pptActionRetry',
  NOT_CONFIGURED: 'chat.pptActionOpenSettings',
  COMPONENT_OUTDATED: 'chat.pptActionUpdateComponent',
  ACCOUNT: 'chat.pptActionAccount',
}

/** 只认当前会话的结果；它不挂在流式气泡上，没有后台任务（taskId 为空）也照样处理。 */
export function isPptResultForConversation(evt, conversationId) {
  return !!evt && !!conversationId && String(evt.conversationId) === String(conversationId)
}

const count = (n) => (Number.isFinite(n) && n >= 0 ? n : null)
const pageNumbers = (list) => (Array.isArray(list) ? list.filter(n => Number.isInteger(n) && n > 0) : [])

/**
 * 页码列表用语言令牌里的分隔符连写（中文「1、2、5」）。不用 Intl.ListFormat：它在中文里给出「1、2和5」，
 * 页码列表读着别扭。
 */
export function formatPageList(pages, locale, separator = ', ') {
  return pages.map(String).join(separator || ', ')
}

/** 「只重新生成缺的页」的请求体（POST /api/agent/ppt/retry-missing）。 */
export function buildRetryMissingBody(evt, locale) {
  // 后端优先用生成时记下的语言；这里只给 0.99.0 以前生成、没记语言的文件兜底
  const lang = String(locale || '').toLowerCase()
  return {
    conversationId: evt.conversationId,
    projectId: evt.projectId,
    fileId: evt.fileId,
    exportEditable: !!evt.exportEditable,
    language: lang.startsWith('zh') ? 'zh' : lang.startsWith('ja') ? 'ja' : 'en',
  }
}

/**
 * 事件 → 要说的话（令牌 + 参数）。
 * kind：succeeded / partial / failed；lines 逐段渲染；pages 不为空时渲染方把它填进 {list}。
 */
export function describePptResult(evt) {
  const status = evt && ['succeeded', 'partial', 'failed'].includes(evt.status) ? evt.status : 'failed'
  const slideCount = count(evt?.slideCount)
  const planned = count(evt?.plannedPages)
  const missingPages = pageNumbers(evt?.missingPages)
  const retryOf = !!evt?.retryOf

  if (status === 'succeeded') {
    const key = slideCount == null
      ? (retryOf ? 'chat.pptRetryDoneNoCount' : 'chat.pptResultDoneNoCount')
      : (retryOf ? 'chat.pptRetryDone' : 'chat.pptResultDone')
    const lines = [{ key, params: { count: slideCount } }]
    if (evt?.savedAsNewOf) lines.push({ key: 'chat.pptRetrySavedAsNew', params: { original: evt.savedAsNewOf } })
    return { kind: 'succeeded', code: null, retryOf, missingPages: [], canRetry: false, lines }
  }

  if (status === 'partial') {
    const missing = missingPages.length || (planned != null && slideCount != null ? Math.max(planned - slideCount, 0) : 0)
    let head
    if (missingPages.length && planned != null) head = { key: 'chat.pptPartialMissingPages', params: { planned, missing } }
    else if (missingPages.length) head = { key: 'chat.pptPartialMissingPagesNoTotal', params: { missing } }
    else if (missing && planned != null) head = { key: 'chat.pptPartialMissingCount', params: { planned, missing } }
    else head = { key: 'chat.pptPartialSomeMissing', params: {} }
    const lines = [head]
    if (slideCount != null) lines.push({ key: 'chat.pptPartialSaved', params: { count: slideCount } })
    if (evt?.savedAsNewOf) lines.push({ key: 'chat.pptRetrySavedAsNew', params: { original: evt.savedAsNewOf } })
    const canRetry = evt?.fileId != null && evt?.projectId != null
    return { kind: 'partial', code: evt?.code || null, retryOf, missingPages, canRetry, lines }
  }

  const code = CODES.includes(evt?.code) ? evt.code : 'UNKNOWN'
  return {
    kind: 'failed', code, retryOf, missingPages, canRetry: false,
    lines: [
      { key: retryOf ? 'chat.pptRetryFailedTitle' : 'chat.pptFailedTitle', params: {} },
      { key: REASON_KEY[code], params: {} },
      { key: ACTION_KEY[code], params: {} },
    ],
  }
}

export function renderPptResult(desc, t, locale) {
  const list = desc.missingPages.length
    ? formatPageList(desc.missingPages, locale, t('chat.pptPageListSeparator'))
    : ''
  return desc.lines.map(({ key, params }) => t(key, { ...params, list })).join('\n\n')
}

/** 与 useAgentStream.createAssistantBubble 同形：RootBubble 对这些字段裸解引用，少一个整条气泡渲染成空。 */
export function noticeBubble(content, extra = {}) {
  return {
    role: 'ASSISTANT',
    thinking: { status: 'done', content: '', duration: 0 },
    title: '',
    planTodos: [],
    processes: [],
    artifacts: [],
    walkthrough: '',
    question: null,
    isStreaming: false,
    content,
    timestamp: new Date().toLocaleTimeString(),
    ...extra,
  }
}

/**
 * 把一次结果落进气泡列表（原地改）：
 * - 还挂着的「开始生成」提示改写成结束语（成功时就是完成语，不再另加一条）；
 * - 「正在重新生成缺的页」（请求中 / 已开始）的那一行收成「已结束」；
 * - 失败 / 部分成功（以及没有开始提示可改写的成功）追加一条结果气泡，部分成功带重试入口。
 * 有文件（成功、部分成功）时挂 pptFile，渲染成「已创建：文件名」可点开的一行；失败时没有文件，不挂。
 */
export function applyPptResult(bubbles, evt, { t, locale }) {
  const desc = describePptResult(evt)
  const text = renderPptResult(desc, t, locale)
  const starting = [...bubbles].reverse().find(b => b && b.pptStarting && !b.pptSettled)
  // 有文件就给一行「已创建：文件名」，点文件名打开它（只出现在文件树里不够）
  const pptFile = evt && evt.fileId != null && desc.kind !== 'failed'
    ? { fileId: evt.fileId, fileName: evt.fileName || '' } : null
  if (starting) {
    starting.pptSettled = true
    starting.content = desc.kind === 'succeeded' ? text : t('chat.pptResultEndedSeeBelow')
    if (desc.kind === 'succeeded' && pptFile) starting.pptFile = pptFile
  }
  for (const b of bubbles) {
    if (b && b.pptRetry && (b.pptRetry.state === 'running' || b.pptRetry.state === 'started')) b.pptRetry = { ...b.pptRetry, state: 'ended', error: '' }
  }
  if (desc.kind === 'succeeded' && starting) return desc
  bubbles.push(noticeBubble(text, {
    pptResult: { kind: desc.kind, code: desc.code },
    pptFile,
    pptRetry: desc.canRetry ? { state: 'idle', error: '', body: buildRetryMissingBody(evt, locale) } : null,
  }))
  return desc
}
