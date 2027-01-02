// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import zh from '../../src/locales/zh-CN/version.js'
import en from '../../src/locales/en-US/version.js'

// dev-board#3087 兜底：若升级前已有项目停在「只有内部目录冲突、没有可见文件行」的 MERGING 态，
// 裁决弹窗不能只剩灰掉的确认按钮逼用户取消，必须给出看得懂的说明和可直接继续完成的出口；
// 有普通文件行时仍严格要求每行选完才能确认。
const source = readFileSync(new URL('../../src/components/version/AdoptConflictDialog.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
const body = script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return')

function makeDialog({ mode = 'session-end', sessionId = 9, draftId = null, rows = [], resolutions = {} } = {}) {
  const calls = { sessionEnd: [], cloud: [], adopt: [], emitted: [], toasts: [] }
  const opts = new Function(
    'errorText', 'resolveAdopt', 'abortAdopt', 'resolveCloudMerge', 'abortCloudMerge',
    'resolveSessionEnd', 'abortSessionEnd', 'getMergeAnalysis', 'postMergeResolveStructured',
    'showKeepBothNotes', 'isDesktopHost', 'mergeRowState', 'mergeRowText', 'resolveMergeSideNames', 'uni',
    body
  )(
    (e, f) => (e && e.message) || f,
    async (pid, did, p) => { calls.adopt.push({ pid, did, p }); return { data: {} } },
    async () => ({}),
    async (pid, p) => { calls.cloud.push({ pid, p }); return { data: {} } },
    async () => ({}),
    async (pid, sid, p) => { calls.sessionEnd.push({ pid, sid, p }); return { data: {} } },
    async () => ({}),
    async () => ({ data: {} }),
    async () => ({ data: {} }),
    () => {},
    () => true,
    () => 'legacy',
    () => '',
    () => ({}),
    { showToast: (o) => calls.toasts.push(o.title) },
  )
  const vm = {
    projectId: 7,
    mode,
    sessionId,
    draftId,
    rows,
    resolutions,
    busy: false,
    $t: (k) => k,
    $emit: (ev, val) => calls.emitted.push({ ev, val }),
    showsWholeChoice: opts.methods.showsWholeChoice,
    resolutionPayload: opts.methods.resolutionPayload,
  }
  Object.defineProperty(vm, 'hasTarget', { get: () => opts.computed.hasTarget.call(vm) })
  Object.defineProperty(vm, 'allChosen', { get: () => opts.computed.allChosen.call(vm) })
  Object.defineProperty(vm, 'canConfirm', { get: () => opts.computed.canConfirm.call(vm) })
  vm.confirm = opts.methods.confirm.bind(vm)
  return { vm, calls }
}

test('empty conflictingPaths with valid target allows continuing to finish via resolveSessionEnd({})', async () => {
  const { vm, calls } = makeDialog({ mode: 'session-end', sessionId: 9, rows: [] })
  assert.equal(vm.hasTarget, true)
  assert.equal(vm.allChosen, false)
  assert.equal(vm.canConfirm, true)
  await vm.confirm()
  assert.deepEqual(calls.sessionEnd, [{ pid: 7, sid: 9, p: {} }])
  assert.equal(calls.emitted.length, 1)
  assert.equal(calls.emitted[0].ev, 'resolved')
})

test('normal conflicting rows still block confirm until every file has a choice', async () => {
  const rows = [{ path: '合同.txt', state: 'legacy' }]
  const unpicked = makeDialog({ mode: 'session-end', sessionId: 9, rows, resolutions: {} })
  assert.equal(unpicked.vm.canConfirm, false)
  await unpicked.vm.confirm()
  assert.equal(unpicked.calls.sessionEnd.length, 0)

  const picked = makeDialog({ mode: 'session-end', sessionId: 9, rows, resolutions: { '合同.txt': 'BOTH' } })
  assert.equal(picked.vm.canConfirm, true)
  await picked.vm.confirm()
  assert.deepEqual(picked.calls.sessionEnd, [{ pid: 7, sid: 9, p: { '合同.txt': 'BOTH' } }])
})

test('template wires empty-row plain hint and continue label with jargon-free copy', () => {
  assert.match(source, /version\.conflictNoFilesHint/)
  assert.match(source, /version\.conflictContinueFinish/)
  assert.ok(zh.conflictNoFilesHint && en.conflictNoFilesHint)
  assert.ok(zh.conflictContinueFinish && en.conflictContinueFinish)
  assert.doesNotMatch(zh.conflictNoFilesHint, /\.awd|tree\.json|json|git|清单|分支|主线/i)
  assert.doesNotMatch(en.conflictNoFilesHint, /\.awd|tree\.json|json|\bgit\b|manifest|branch|mainline/i)
})
