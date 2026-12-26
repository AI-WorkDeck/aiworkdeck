// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2609：播放器「生成字幕」在平台档欠录音转写告知时，就地拉起同一个宿主告知框，
// 确认后接着提交；取消则不提交（告知本身不绕过）。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const strip = src => src.replace(/^import[\s\S]*?from ['"][^'"]+['"]\s*$/gm, '')

// ---------- ensureAsrNotice（asrNoticeGate.js） ----------
function gate({ tier = 'platform', notice = { body: '告知全文', acknowledged: false }, confirm = true, tierError = false } = {}) {
  const calls = { dialogs: [], acks: 0 }
  const dialogSrc = strip(readFileSync(new URL('../../src/utils/asrNoticeDialog.js', import.meta.url), 'utf8'))
    .replace(/export async function/g, 'async function')
  const gateSrc = strip(readFileSync(new URL('../../src/utils/asrNoticeGate.js', import.meta.url), 'utf8'))
    .replace(/export async function/g, 'async function')
  const fns = new Function('getMeetingAsrNotice', 'acknowledgeMeetingAsrNotice', 'getMeetingRecordings', 'showDialog', 't',
    `${dialogSrc}\n${gateSrc}\nreturn { ensureAsrNotice }`)(
    async () => notice,
    async () => { calls.acks++; return { ...notice, acknowledged: true } },
    async () => { if (tierError) throw new Error('offline'); return { tier } },
    async (o) => { calls.dialogs.push(o); return { confirm, cancel: !confirm } },
    key => key,
  )
  return { ensureAsrNotice: fns.ensureAsrNotice, calls }
}

test('平台档欠告知：弹出同一个宿主告知框（全文 + 勾选项），确认后落库并放行', async () => {
  const { ensureAsrNotice, calls } = gate()
  assert.equal(await ensureAsrNotice({ projectId: 1 }), true)
  assert.equal(calls.dialogs.length, 1)
  assert.equal(calls.dialogs[0].content, '告知全文')
  assert.equal(calls.dialogs[0].checkLabel, 'meeting.noticeCheckLabel')
  assert.equal(calls.acks, 1)
})

test('平台档欠告知、用户取消：返回 false，不落库（不绕过告知）', async () => {
  const { ensureAsrNotice, calls } = gate({ confirm: false })
  assert.equal(await ensureAsrNotice({ projectId: 1 }), false)
  assert.equal(calls.acks, 0)
})

test('已确认过 / 本机档 / byok 档 / 读不到状态：不弹框，直接放行', async () => {
  for (const o of [
    { notice: { body: 'x', acknowledged: true } },
    { tier: 'local' },
    { tier: 'byok' },
    { tierError: true },
  ]) {
    const { ensureAsrNotice, calls } = gate(o)
    assert.equal(await ensureAsrNotice({ projectId: 1 }), true)
    assert.equal(calls.dialogs.length, 0)
  }
})

// ---------- MediaPlayer.onCaptionClick 接线 ----------
const player = readFileSync(new URL('../../src/components/media/MediaPlayer.vue', import.meta.url), 'utf8')

function runCaption({ noticeOk }) {
  const body = player.match(/    async onCaptionClick\(\) \{\n([\s\S]*?)\n    \},\n\n    \/\/ =+ 逐字稿/)[1]
  const calls = []
  const fn = new Function('ensureAsrNotice', 'confirmPaidTranscription', 'registerMeetingFromFile', 'transcribeMeetingRecording', 'document',
    `return async function () { ${body} }`)(
    async () => { calls.push('notice'); return noticeOk },
    async () => { calls.push('paid'); return true },
    async () => { calls.push('register'); return { meeting: { id: 9, status: 'transcribing' }, submitted: true } },
    async () => { calls.push('transcribe'); return { id: 9, status: 'transcribing' } },
    { exitFullscreen: async () => {} },
  )
  const vm = {
    captionBusy: false, captionState: 'none', meeting: null, fullscreen: false, effectiveProjectId: 1, fileId: 5, durationSec: 0,
    _destroyed: false, _meetingSeq: 0, applyMeeting() {}, toast() {}, $t: k => k,
  }
  return fn.call(vm).then(() => calls)
}

test('生成字幕：先过告知闸，确认后才登记并提交转写', async () => {
  assert.deepEqual(await runCaption({ noticeOk: true }), ['notice', 'paid', 'register'])
})

test('生成字幕：告知被取消则什么都不提交', async () => {
  assert.deepEqual(await runCaption({ noticeOk: false }), ['notice'])
})
