// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// AI PPT (HD picture version) result in the chat: a failed run says at once that nothing was made, why, and
// what to do — the "starting / see the progress bar" note never keeps reading as "generating"; a run that made
// only some slides is not reported as success, lists the missing pages, uses the file's slide count, and offers
// "regenerate only the missing pages". The event is handled for the current conversation only, with or
// without a background task.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import {
  applyPptResult, buildRetryMissingBody, describePptResult, formatPageList, isPptResultForConversation,
} from '../../src/utils/pptGenerationResult.js'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

const zh = (await import('../../src/locales/zh-CN/chat.js')).default
const en = (await import('../../src/locales/en-US/chat.js')).default
const translator = (dict) => (key, params = {}) => {
  const id = key.replace(/^chat\./, '')
  assert.ok(id in dict, 'missing token ' + key)
  return dict[id].replace(/\{(\w+)\}/g, (_, k) => String(params[k]))
}
const tZh = translator(zh)
const tEn = translator(en)

const CODES = ['IMAGES_FAILED', 'IMAGES_BUSY', 'IMAGE_MODEL_UNAVAILABLE', 'TEXT_FAILED', 'SERVICE_UNAVAILABLE', 'COMPONENT_OUTDATED',
  'NOT_CONFIGURED', 'ACCOUNT', 'SAVE_FAILED', 'UNKNOWN']
const base = { conversationId: 'c1', taskId: 't1', projectId: 45, exportEditable: false, retryOf: false }
const startingBubble = (t) => ({ role: 'ASSISTANT', pptStarting: true, content: t('chat.pptStarting', { variant: 'x' }) })
const GENERATING = /正在生成|开始生成|进度条|Generating|progress bar/

for (const code of CODES) {
  test(`failed ${code}: "not generated" + reason + action, nothing reads as generating`, () => {
    for (const [t, notMade] of [[tZh, 'PPT 没有生成出来'], [tEn, 'was not generated']]) {
      const bubbles = [startingBubble(t)]
      const evt = { ...base, status: 'failed', code, plannedPages: 5, slideCount: null, missingPages: [], fileId: null, fileName: null }
      const desc = applyPptResult(bubbles, evt, { t, locale: 'zh-CN' })
      assert.equal(desc.kind, 'failed')
      assert.equal(desc.lines.length, 3)
      assert.equal(desc.lines[1].key.startsWith('chat.pptReason'), true)
      assert.equal(desc.lines[2].key.startsWith('chat.pptAction'), true)
      assert.equal(bubbles.length, 2)
      for (const b of bubbles) assert.ok(!GENERATING.test(b.content), 'still reads as generating: ' + b.content)
      const notice = bubbles[1]
      assert.ok(notice.content.includes(notMade), notice.content)
      assert.equal(notice.pptRetry, null, 'no retry button on a full failure')
      // full bubble shape (RootBubble dereferences these) and no fabricated file card
      for (const k of ['thinking', 'processes', 'artifacts', 'planTodos']) assert.ok(notice[k] != null, k)
      assert.deepEqual(notice.artifacts, [])
      assert.equal(notice.fileChanges, undefined)
    }
  })
}

test('failed with an unknown or missing code falls back to UNKNOWN', () => {
  assert.equal(describePptResult({ ...base, status: 'failed', code: 'WHATEVER' }).code, 'UNKNOWN')
  assert.equal(describePptResult({ ...base, status: 'nonsense' }).kind, 'failed')
})

test('NOT_CONFIGURED points to settings; image failures offer editable slides without pictures', () => {
  const text = (code) => applyPptResult([], { ...base, status: 'failed', code }, { t: tZh, locale: 'zh-CN' }).lines.map(l => tZh(l.key)).join('')
  assert.match(text('NOT_CONFIGURED'), /设置/)
  assert.match(text('IMAGES_FAILED'), /不带图片/)
  assert.match(text('IMAGES_BUSY'), /稍后再试/)
  assert.match(text('COMPONENT_OUTDATED'), /组件管理/)
})

test('partial: lists the missing pages, uses slideCount, offers the retry button, never says success', () => {
  const bubbles = [startingBubble(tZh)]
  const evt = { ...base, status: 'partial', code: 'IMAGES_FAILED', plannedPages: 5, slideCount: 2, missingPages: [1, 2, 5], fileId: 123, fileName: 'x.pptx' }
  const desc = applyPptResult(bubbles, evt, { t: tZh, locale: 'ja-JP' })
  assert.equal(desc.kind, 'partial')
  assert.deepEqual(desc.missingPages, [1, 2, 5])
  const notice = bubbles.at(-1)
  assert.ok(notice.content.includes('5 页里有 3 页没做出来：第 1、2、5 页'), notice.content)
  assert.ok(notice.content.includes('现在共 2 页'), notice.content)
  assert.ok(!/已生成，共/.test(notice.content), 'partial must not read as success')
  assert.ok(!GENERATING.test(bubbles[0].content), bubbles[0].content)
  assert.deepEqual(notice.pptRetry, { state: 'idle', error: '', body: { conversationId: 'c1', projectId: 45, fileId: 123, exportEditable: false, language: 'ja' } })
})

test('partial in English uses the locale list format and the file slide count', () => {
  const bubbles = []
  applyPptResult(bubbles, { ...base, status: 'partial', plannedPages: 5, slideCount: 2, missingPages: [1, 2, 5], fileId: 9 }, { t: tEn, locale: 'en-US' })
  assert.match(bubbles[0].content, /3 of 5 slides could not be made \(slide numbers: 1, 2, 5\)/)
  assert.match(bubbles[0].content, /Slides in the file: 2\./)
})

test('page list uses the locale separator token (zh: 1、2、5, not 1、2和5)', () => {
  assert.equal(formatPageList([1, 2, 5], 'zh-CN', '、'), '1、2、5')
  assert.equal(formatPageList([1, 2, 5], 'en-US', ', '), '1, 2, 5')
})

test('partial without a saved file has no retry button', () => {
  assert.equal(describePptResult({ ...base, status: 'partial', missingPages: [3], fileId: null }).canRetry, false)
})

test('retry request body', () => {
  assert.deepEqual(buildRetryMissingBody({ ...base, fileId: 123, exportEditable: true, extra: 1 }, 'en-US'),
    { conversationId: 'c1', projectId: 45, fileId: 123, exportEditable: true, language: 'en' })
  assert.equal(buildRetryMissingBody({ ...base, fileId: 1 }, 'zh-TW').language, 'zh')
  assert.equal(buildRetryMissingBody({ ...base, fileId: 1 }, 'ja-JP').language, 'ja')
})

test('a retry saved as a new file says the original was not changed and links the new file', () => {
  const bubbles = []
  applyPptResult(bubbles, { ...base, retryOf: true, status: 'succeeded', slideCount: 5, missingPages: [], fileId: 9,
    fileName: '汇报 (补全).pptx', savedAsNewOf: '汇报.pptx' }, { t: tZh, locale: 'zh-CN' })
  assert.match(bubbles[0].content, /缺的页已补上/)
  assert.match(bubbles[0].content, /原文件“汇报\.pptx”没有改动/)
  assert.deepEqual(bubbles[0].pptFile, { fileId: 9, fileName: '汇报 (补全).pptx' })
})

test('the retry link asks for confirmation that says a new file is made', () => {
  const vue = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(vue, /uni\.showModal\(\{[\s\S]*?chat\.pptRetryConfirmBody/)
  assert.match(zh.pptRetryConfirmBody, /新文件/)
  assert.match(en.pptRetryConfirmBody, /new file/)
})

test('succeeded rewrites the starting note into a done line with the slide count, no extra bubble', () => {
  const bubbles = [startingBubble(tZh)]
  applyPptResult(bubbles, { ...base, status: 'succeeded', slideCount: 5, plannedPages: 5, missingPages: [], fileId: 1 }, { t: tZh, locale: 'zh-CN' })
  assert.equal(bubbles.length, 1)
  assert.equal(bubbles[0].content, 'PPT 已生成，共 5 页。')
})

test('succeeded and partial carry a clickable created-file line; failed never does', () => {
  const ok = [startingBubble(tZh)]
  applyPptResult(ok, { ...base, status: 'succeeded', slideCount: 5, plannedPages: 5, missingPages: [], fileId: 7, fileName: '汇报.pptx' }, { t: tZh, locale: 'zh-CN' })
  assert.deepEqual(ok[0].pptFile, { fileId: 7, fileName: '汇报.pptx' })
  const noStart = []
  applyPptResult(noStart, { ...base, status: 'succeeded', slideCount: 5, missingPages: [], fileId: 7, fileName: '汇报.pptx' }, { t: tZh, locale: 'zh-CN' })
  assert.deepEqual(noStart[0].pptFile, { fileId: 7, fileName: '汇报.pptx' })
  const partial = [startingBubble(tZh)]
  applyPptResult(partial, { ...base, status: 'partial', slideCount: 2, plannedPages: 5, missingPages: [1, 2, 5], fileId: 8, fileName: 'x.pptx' }, { t: tZh, locale: 'zh-CN' })
  assert.deepEqual(partial[1].pptFile, { fileId: 8, fileName: 'x.pptx' })
  const failed = [startingBubble(tZh)]
  applyPptResult(failed, { ...base, status: 'failed', code: 'IMAGES_FAILED', fileId: null, fileName: null }, { t: tZh, locale: 'zh-CN' })
  assert.ok(failed.every(b => !b.pptFile))
  const vue = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(vue, /v-if="msg\.pptFile"[\s\S]*?\$emit\('open-file', \{ name: msg\.pptFile\.fileName, fileId: msg\.pptFile\.fileId \}\)/)
  assert.equal(zh.pptFileCreated, '已创建：')
})

test('a retry result settles the "regenerating" row of the earlier partial bubble', () => {
  const bubbles = []
  applyPptResult(bubbles, { ...base, status: 'partial', plannedPages: 5, slideCount: 2, missingPages: [1, 2, 5], fileId: 7 }, { t: tZh, locale: 'zh-CN' })
  bubbles[0].pptRetry.state = 'running'
  applyPptResult(bubbles, { ...base, status: 'succeeded', slideCount: 5, fileId: 7, retryOf: true }, { t: tZh, locale: 'zh-CN' })
  assert.equal(bubbles[0].pptRetry.state, 'ended')
  assert.equal(bubbles[1].content, '缺的页已补上，文件现在共 5 页。')
})

test('only the current conversation counts', () => {
  assert.equal(isPptResultForConversation({ conversationId: 'c1' }, 'c1'), true)
  assert.equal(isPptResultForConversation({ conversationId: 'c2' }, 'c1'), false)
  assert.equal(isPptResultForConversation({ conversationId: 'c1' }, null), false)
})

test('stream: another conversation is ignored; no streaming bubble needed', () => {
  const { s, seen } = buildAgentStreamFactoryWithHandle()
  s.handleEvent('ppt_generation_result', JSON.stringify({ ...base, conversationId: 'other', status: 'failed', code: 'UNKNOWN' }))
  assert.equal(seen.length, 0)
})

test('stream: a result without a background task is still delivered', () => {
  const { s, seen } = buildAgentStreamFactoryWithHandle()
  s.handleEvent('ppt_generation_result', JSON.stringify({ ...base, taskId: null, status: 'failed', code: 'NOT_CONFIGURED' }))
  assert.equal(seen.length, 1)
  assert.equal(seen[0].code, 'NOT_CONFIGURED')
})

test('stream: a failed result marks its background task failed (the minimized ring must not show success)', () => {
  const { s, seen } = buildAgentStreamFactoryWithHandle()
  s.handleEvent('background_task_start', JSON.stringify({ taskId: 't1', taskType: 'PPTX_GENERATE', conversationId: 'c1' }))
  s.handleEvent('background_task_complete', JSON.stringify({ taskId: 't1', success: true }))
  s.handleEvent('ppt_generation_result', JSON.stringify({ ...base, status: 'failed', code: 'IMAGES_FAILED' }))
  assert.equal(s.backgroundTasks.value.t1.status, 'failed')
  assert.equal(seen.length, 1)
})

function buildAgentStreamFactoryWithHandle() {
  const s = buildAgentStreamFactory({ expose: 'handleEvent' })
  test.after(() => s.resetSSE())
  const seen = []
  s.onPptGenerationResult((d) => seen.push(d))
  s.currentConversationId.value = 'c1'
  return { s, seen }
}

test('the indicator does not show 100% for a failed task and expands on failure', () => {
  const src = readFileSync(new URL('../../src/components/BackgroundTaskIndicator.vue', import.meta.url), 'utf8')
  assert.match(src, /hasFailedTasks && activeTaskCount === 0" class="percentage-text is-failed"/)
  assert.match(src, /isMinimized\.value = false/)
})
