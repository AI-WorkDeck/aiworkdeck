// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 会议录音引擎：模块级单例，挂在页面树之外。
//
// 为什么不放面板组件里：录音要横跨页面跳转（navigateTo 去别处、reLaunch 切项目）
// 持续进行，页面实例会被销毁/重建，MediaRecorder 一旦跟着实例走，切页即断录。
// 状态用 Vue reactive 暴露，面板与全局浮动指示器（utils/recordingIndicator.js）都读它。
//
// 崩溃安全：MediaRecorder 按 5s 出 chunk，chunk 顺序追加上传（X-File-Offset 协议，
// 与 FileTree 分片上传同一后端端点）；没传上的块同时存在本机（utils/recordingStore.js），
// 窗口关了或进程被杀，最多丢还没出块的最后 5 秒，下次打开按原位置接着传（dev-board#3198）。
// 录音配方（getUserMedia/pickAudioMime/轨道必须 stop）抄自 FeedbackWidget。
import { reactive } from 'vue'
import { getCloudWriteHeaders, getApiBaseUrl, createMeetingRecording, finishMeetingRecording, deleteMeetingRecording } from '@/services/api.js'
// 报错直接显示在会议录音面板里（recorderState.error 与 throw 出去的 message 都是），
// 所以文案与面板同一个命名空间。非组件模块的翻译入口是 t()，且只能在函数体内取值。
import { t } from '@/i18n'
import { resolveTrackEndedStatus, decideAutoTranscribe } from '@/utils/meetingRecorderStatus.js'
import { confirmPaidTranscription } from '@/utils/paidTranscribeGate.js'
import { errorText } from '@/utils/errorToast.js'
import { noteXhr, onServerRecovered } from '@/services/maintenance.js'
import { isDesktopHost } from '@/services/host.js'
import { getCurrentUser, onSessionChanged } from '@/utils/auth.js'
import { keepTake, leftTakes, takeOver } from '@/utils/recordingStore.js'

const CHUNK_TIMESLICE_MS = 5000
const UPLOAD_TIMEOUT_MS = 60000
const LEVEL_INTERVAL_MS = 200
// 传不上去时的再传节奏（dev-board#3198）：录音中逐次拉长、连续 10 次失败后停；停止录音或手动再传时
// 用短的一组。到上限不丢块，留在本机等下一次。最后一次失败后不再等，所以间隔比次数少一个。
const LIVE_RETRY_DELAYS_S = [5, 10, 20, 40, 60, 60, 60, 60, 60]
const FINAL_RETRY_DELAYS_S = [1, 2, 3, 4]
const MAINTENANCE_RECHECK_S = 60

export const recorderState = reactive({
  status: 'idle', // idle | starting | recording | paused | stopping
  projectId: null,
  meetingId: null,
  audioFileId: null,
  seconds: 0,
  level: 0, // 0..1 实时电平（让用户确信收音正常）
  uploadedBytes: 0,
  error: '',
  configured: null, // 后端是否已配转写凭证（create 时回报，null=未知）
  // 最近一次结束录音时没有自动提交转写的原因：null | 'too-short' | 'silent'（BUG-57）
  // | 'declined'（平台档付费确认被取消，dev-board#968）
  autoTranscribeSkipped: null,
  // 本场录音已按项目开关进了「录音自动转写并生成笔录」流水线（后端建档时打的 PENDING，dev-board#1888）：
  // 费用与授权在开启开关时确认过一次，结束录音不再逐次弹付费确认
  autoInterview: false,
  // 有录音段停在本机、不再自动上传（dev-board#3198）。面板据此给「重新上传」
  unsent: false,
  // 停下的这些段都在本机存着，关了窗口也不丢（写不进本机时为 false，只在这个窗口的内存里）
  unsentKept: false,
})

let mediaRecorder = null
let mediaStream = null
let audioContext = null
let analyser = null
let secondsTimer = null
let levelTimer = null
// 整场录音的电平峰值与电平计是否真的跑起来了（decideAutoTranscribe 的输入）
let peakLevel = 0
let meterAvailable = false

// 一场录音的上传队列：offset 严格递增、一次只发一块。每场一份，上一场没传完也能开下一场
//   { meetingId, fileId, owner, kept, queue, recorded, offset, sent, uploading, done, held, binned, gone, attempt, wake, onSettled, durationMs, transcribe }
let take = null
// 已停止、但还有段没传上的录音，包括以前的窗口留在本机的
const heldTakes = []
// 本窗口占着或在等的那些，按本机记录的编号
const claimed = new Set()
// 本模块最近写进 recorderState.error 的那条上传提示，传通之后据此清理，不抹掉别处的报错
let uploadNotice = ''

// 桌面端每次启动的端口可能不同，本机就一个后端；网页版按服务器和登录的人分开
const currentOwner = () => isDesktopHost() ? 'desktop' : `${getCurrentUser()?.id ?? ''}@${getApiBaseUrl()}`
const mine = (one) => one.owner === currentOwner()

function letGo(one, finished) {
  claimed.delete(`${one.owner}/${one.meetingId}`)
  return finished ? one.kept.forget() : one.kept.release()
}

function pickAudioMime() {
  const candidates = ['audio/webm;codecs=opus', 'audio/webm', 'audio/ogg;codecs=opus', 'audio/mp4']
  for (const c of candidates) {
    try {
      if (MediaRecorder.isTypeSupported && MediaRecorder.isTypeSupported(c)) return c
    } catch (e) { /* ignore */ }
  }
  return ''
}

export function isRecordingActive() {
  return recorderState.status === 'recording' || recorderState.status === 'paused'
    || recorderState.status === 'starting' || recorderState.status === 'stopping'
    || recorderState.status === 'interrupted'
}

// 麦克风轨道被系统/设备中途结束（拔设备、权限被系统收回）：浏览器只让 track 的
// readyState 变 ended，既不报错也不会让 MediaRecorder 自己更新我们的状态机，计时器
// 仍按 status==='recording' 无限自增——界面照常画「录音中」，用户毫无察觉，停止时
// 写进会议记录的时长（seconds*1000）也就跟着虚增。注意：调用 track.stop() 按规范
// 不会触发 ended 事件，所以这里不需要区分"自己主动停"和"外部中断"。
function handleTrackEnded() {
  const next = resolveTrackEndedStatus(recorderState.status)
  if (!next) return
  recorderState.status = next
  recorderState.level = 0
  recorderState.error = t('meeting.deviceInterrupted')
}

/**
 * 枚举可用的麦克风输入设备。
 * 未授权过麦克风时浏览器把 label 恒置空（隐私考量）——面板据此判断要不要显示
 * 「麦克风 N」占位名，并在 startRecording 拿到一次授权后重新调用本函数刷新真实 label。
 */
export async function listAudioInputDevices() {
  if (!navigator.mediaDevices || !navigator.mediaDevices.enumerateDevices) return []
  try {
    const devices = await navigator.mediaDevices.enumerateDevices()
    return devices.filter((d) => d.kind === 'audioinput')
  } catch (e) {
    return []
  }
}

// 拿指定设备的麦克风流；deviceId 不可用时（多半是设备被拔了）回退默认设备重试一次，
// 不让用户因为选中的设备消失而彻底开不了录。
async function acquireMicStream(deviceId) {
  if (!deviceId) return navigator.mediaDevices.getUserMedia({ audio: true })
  try {
    return await navigator.mediaDevices.getUserMedia({ audio: { deviceId: { exact: deviceId } } })
  } catch (e) {
    if (e && (e.name === 'NotAllowedError' || e.name === 'PermissionDeniedError')) throw e
    recorderState.error = t('meeting.micDeviceFallback')
    return navigator.mediaDevices.getUserMedia({ audio: true })
  }
}

/**
 * 开始录音：建会议档 → 拿麦克风 → 开录。
 * 全局同一时刻只允许一场；重复调用直接抛。
 * @param {string|number} projectId
 * @param {string} [deviceId] 指定的麦克风 deviceId；不传则用浏览器默认设备
 * @returns {Promise<object>} 后端返回的 meeting
 */
export async function startRecording(projectId, deviceId, options = {}) {
  const checkCancelled = () => { if (options.signal?.aborted || options.isCurrent?.() === false) throw Object.assign(new Error('Recording cancelled'), { code: 'cancelled' }) }
  checkCancelled()
  if (isRecordingActive()) {
    throw new Error(t('meeting.alreadyRecording'))
  }
  if (typeof MediaRecorder === 'undefined' || !navigator.mediaDevices) {
    throw new Error(t('meeting.recordingUnsupported'))
  }
  recorderState.status = 'starting'
  recorderState.error = ''
  // projectId 必须与 status='starting' 同步写入，不能等 getUserMedia/建档两个
  // await 都过了才赋值：面板的 recordingHere 计算属性同时判 isRecordingActive()
  // 与 recState.projectId === this.projectId，projectId 还是 null 的这段窗口期
  // 会被误判成"别的项目在录音"（新机首次要等系统麦克风授权弹窗，窗口被拉到必现）。
  recorderState.projectId = projectId
  try {
    // 先拿麦克风再建档：权限被拒时不留空会议记录
    mediaStream = await acquireMicStream(deviceId)
    checkCancelled()
    mediaStream.getTracks().forEach((track) => { track.onended = handleTrackEnded })
    const res = await createMeetingRecording(projectId)
    const meeting = res.meeting || res
    try { checkCancelled() } catch (error) {
      await deleteMeetingRecording(meeting.id).catch(() => {})
      throw error
    }
    recorderState.meetingId = meeting.id
    recorderState.audioFileId = meeting.audioFileId
    recorderState.configured = res.configured !== undefined ? !!res.configured : null
    recorderState.seconds = 0
    recorderState.uploadedBytes = 0
    recorderState.autoTranscribeSkipped = null
    recorderState.autoInterview = meeting.autoInterview === 'PENDING'
    peakLevel = 0
    meterAvailable = false
    const owner = currentOwner(), id = `${owner}/${meeting.id}`
    claimed.add(id)
    const current = take = {
      meetingId: meeting.id, fileId: meeting.audioFileId, owner, queue: [], recorded: 0, offset: 0, attempt: 0,
      kept: keepTake({ id, owner, meetingId: meeting.id, fileId: meeting.audioFileId }),
    }

    const mimeType = pickAudioMime()
    mediaRecorder = mimeType
      ? new MediaRecorder(mediaStream, { mimeType })
      : new MediaRecorder(mediaStream)
    mediaRecorder.ondataavailable = (ev) => {
      if (ev.data && ev.data.size) {
        current.queue.push(ev.data)
        current.kept.add(current.recorded, ev.data, recorderState.seconds * 1000)
        current.recorded += ev.data.size
        drain(current)
      }
    }
    mediaRecorder.onstop = () => { current.done = true; drain(current) }
    mediaRecorder.start(CHUNK_TIMESLICE_MS)

    startLevelMeter()
    secondsTimer = setInterval(() => {
      if (recorderState.status === 'recording') recorderState.seconds += 1
    }, 1000)
    recorderState.status = 'recording'
    return meeting
  } catch (e) {
    cleanupMedia()
    if (take) letGo(take, true)
    take = null
    recorderState.status = 'idle'
    if (e && (e.name === 'NotAllowedError' || e.name === 'PermissionDeniedError')) {
      throw new Error(t('meeting.micPermissionDenied'))
    }
    throw e
  }
}

export function pauseRecording() {
  if (recorderState.status !== 'recording' || !mediaRecorder) return
  try { mediaRecorder.pause() } catch (e) { /* ignore */ }
  recorderState.status = 'paused'
}

export function resumeRecording() {
  if (recorderState.status !== 'paused' || !mediaRecorder) return
  try { mediaRecorder.resume() } catch (e) { /* ignore */ }
  recorderState.status = 'recording'
}

/**
 * 停止录音：等最后一个 chunk 上传完 → 通知后端 finish（凭证已配则自动转写）。
 * @returns {Promise<object|null>} finish 后的 meeting（面板据此刷新状态）
 */
export async function stopRecording() {
  if (!mediaRecorder || recorderState.status === 'idle' || recorderState.status === 'stopping') {
    return null
  }
  recorderState.status = 'stopping'
  const durationMs = recorderState.seconds * 1000
  const meetingId = recorderState.meetingId
  const decision = decideAutoTranscribe({ seconds: recorderState.seconds, peakLevel, meterAvailable })
  // 自动转写在平台档会当场预扣 Credits，提交前先确认（dev-board#968）。
  // 与收尾上传并行问：用户看弹窗的这几秒里最后几块照常落库。
  // 已开启「录音自动转写并生成笔录」的项目：开启时已一次性确认费用，这里不再问（dev-board#1888）
  const consent = !decision.transcribe ? Promise.resolve(false)
    : recorderState.autoInterview ? Promise.resolve(true)
      : confirmPaidTranscription({ durationMs, projectId: recorderState.projectId }).catch(() => false)

  const current = take
  const settled = new Promise((resolve) => { current.onSettled = resolve })
  resumeUpload(current) // 录音中已停下的，趁停止再试一次
  try {
    if (mediaRecorder.state !== 'inactive') mediaRecorder.stop()
    else { current.done = true; drain(current) }
  } catch (e) {
    current.done = true
    drain(current)
  }
  await settled // 队列全部落库，或到上限停下（见 drain）

  cleanupMedia()
  const agreed = decision.transcribe && await consent
  // 还有段没传上：先不转写，免得拿半份录音去计费；传完后 retryHeldUploads 再提交
  const transcribe = agreed && !current.held
  current.kept.update({ durationMs, transcribe: agreed, done: true })
  if (current.held) {
    Object.assign(current, { durationMs, transcribe: agreed })
    heldTakes.push(current)
  }
  take = null
  let meeting = null
  try {
    // 过短 / 全程无声 / 用户没确认付费：只不自动提交，会议留在「未转写」，用户可手动点「开始转写」
    meeting = await finishMeetingRecording(meetingId, durationMs, transcribe ? undefined : false)
    if (!current.held) letGo(current, true)
    recorderState.autoTranscribeSkipped = decision.transcribe && !agreed ? 'declined' : decision.reason
  } catch (e) {
    if (!current.held) letGo(current, false) // 收尾那一步留给恢复以后或下次打开
    console.error('[meeting] finish 失败', e)
    recorderState.error = t('meeting.finishWriteBackFailed', { message: errorText(e) })
  }
  recorderState.status = 'idle'
  recorderState.meetingId = null
  recorderState.projectId = null
  recorderState.autoInterview = false
  recorderState.level = 0
  return meeting
}

// ==================== 上传 ====================

async function drain(one) {
  if (one.uploading || one.held) return settle(one)
  one.uploading = true
  while (one.queue.length > 0 && !one.held) {
    const blob = one.queue[0]
    if (await sendWithRetry(one, blob)) {
      // 刚传上的这一块在本机多留一轮：窗口这时关掉，下次补传它就能带上总大小，把文件收完整
      if (one.sent !== undefined) one.kept.drop(one.sent)
      one.sent = one.offset
      one.offset += blob.size
      if (one === take) recorderState.uploadedBytes = one.offset
      one.queue.shift()
    }
  }
  one.uploading = false
  settle(one)
}

function settle(one) {
  if (!one.onSettled || !one.done || one.uploading || (one.queue.length > 0 && !one.held)) return
  const resolve = one.onSettled
  one.onSettled = null
  resolve()
}

function showUploadNotice(text) {
  if (!text && recorderState.error === uploadNotice) recorderState.error = ''
  if (text) recorderState.error = text
  uploadNotice = text
  // 换了人登录、或文件在回收站里的，不在这里提示
  const waiting = [take, ...heldTakes.filter(mine)].filter((one) => one?.held && !one.binned)
  recorderState.unsentKept = waiting.length > 0 && waiting.every((one) => one.kept.ok)
  recorderState.unsent = waiting.length > 0
}

const heldText = (one) => t(one.kept.ok ? 'meeting.uploadHeldKept' : 'meeting.uploadHeld')

/** Sends one part until the server has it (true), or the retries run out and it waits here (false). */
async function sendWithRetry(one, blob) {
  for (;;) {
    try {
      await uploadChunk(one, blob, one.done && one.queue.length === 1)
      one.attempt = 0
      showUploadNotice('')
      return true
    } catch (e) {
      if (one !== take && (e.gone || e.binned)) {
        Object.assign(one, { held: true, gone: e.gone, binned: e.binned })
        showUploadNotice('')
        return false
      }
      const live = one === take && recorderState.status !== 'stopping'
      const delays = live ? LIVE_RETRY_DELAYS_S : FINAL_RETRY_DELAYS_S
      // The server is down for maintenance: it has not taken the part, so waiting for it uses up no attempt
      const waiting = live && !!e.maintenance
      if (!waiting && (one.attempt += 1) > delays.length) {
        one.held = true
        showUploadNotice(heldText(one))
        return false
      }
      showUploadNotice(waiting ? e.message : t('meeting.uploadStalled', { attempt: one.attempt }))
      const seconds = waiting ? MAINTENANCE_RECHECK_S : delays[one.attempt - 1]
      await new Promise((resolve) => {
        const timer = setTimeout(resolve, seconds * 1000)
        one.wake = () => { clearTimeout(timer); resolve() }
      })
      one.wake = null
    }
  }
}

/** A fresh set of attempts, starting now: recording stopped, "Upload again" was pressed, or the server is back. */
function resumeUpload(one) {
  one.attempt = 0
  one.held = false
  showUploadNotice('')
  if (one.wake) one.wake()
  else drain(one)
}

let retrying = null
/** Sends the parts that stayed on this computer; resolves true once none are left. */
export function retryHeldUploads() {
  retrying ||= (async () => {
    if (take && (take.held || take.wake)) resumeUpload(take)
    for (const one of heldTakes.filter(mine)) {
      const settled = new Promise((resolve) => { one.onSettled = resolve })
      resumeUpload(one)
      await settled
      if (one.held && !one.gone) continue
      heldTakes.splice(heldTakes.indexOf(one), 1)
      showUploadNotice('')
      if (one.gone) { letGo(one, true); continue }
      try {
        const meeting = await finishMeetingRecording(one.meetingId, one.durationMs, one.transcribe ? undefined : false)
        letGo(one, true)
        try { uni.$emit('awd:meeting-recording-stopped', meeting) } catch (e) { /* ignore */ }
      } catch (e) {
        letGo(one, false)
        recorderState.error = t('meeting.finishWriteBackFailed', { message: errorText(e) })
      }
    }
    return !recorderState.unsent
  })().finally(() => { retrying = null })
  return retrying
}

/** Picks up the recordings an earlier window left on this computer and sends the rest of them. */
export async function resumeLeftTakes() {
  for (const { id } of await leftTakes(currentOwner())) {
    if (claimed.has(id)) continue
    claimed.add(id)
    // 别的窗口还占着时一直等到它关掉
    takeOver(id).then(async (left) => {
      if (!left) { claimed.delete(id); return }
      const { record, parts, kept } = left
      const one = {
        ...record, kept, queue: parts.map((part) => part.blob), offset: parts[0]?.offset ?? 0, attempt: 0, done: true,
      }
      if (!parts.length) { letGo(one, true); return }
      heldTakes.push(one)
      if (retrying) await retrying
      retryHeldUploads()
    }).catch(() => { claimed.delete(id) })
  }
}

function pickUp() {
  if (take || heldTakes.length) retryHeldUploads()
  resumeLeftTakes()
}
onServerRecovered(pickUp)
onSessionChanged(() => { showUploadNotice(''); pickUp() })

// 只认后端自己的回答：文件已删，或在回收站里。路上的代理回的 404 不算
function refused(xhr) {
  let body = null
  try { body = JSON.parse(xhr.responseText) } catch (e) { /* not ours */ }
  return Object.assign(new Error('HTTP ' + xhr.status), {
    gone: xhr.status === 404 && body?.code === -1,
    binned: xhr.status === 409 && body?.reason === 'FILE_IN_RECYCLE_BIN',
  })
}

async function uploadChunk({ fileId, offset }, blob, isLast) {
  const url = `${getApiBaseUrl()}/api/files/${fileId}/upload`
  const headers = await getCloudWriteHeaders(url)
  return new Promise((resolve, reject) => {
    // #ifdef H5
    const xhr = new XMLHttpRequest()
    const timer = setTimeout(() => { try { xhr.abort() } catch (e) { /* ignore */ } }, UPLOAD_TIMEOUT_MS)
    xhr.open('POST', url)
    for (const key in headers) xhr.setRequestHeader(key, headers[key])
    xhr.setRequestHeader('Content-Type', 'application/octet-stream')
    xhr.setRequestHeader('X-File-Offset', String(offset))
    if (isLast) {
      // 最后一块才报总大小：后端以此更新 fileSize 并触发完成侧副作用
      xhr.setRequestHeader('X-File-Total-Size', String(offset + blob.size))
    }
    xhr.onload = () => {
      clearTimeout(timer)
      if (xhr.status >= 200 && xhr.status < 300) resolve()
      else reject(noteXhr(url, xhr, 'POST') || refused(xhr))
    }
    xhr.onerror = () => { clearTimeout(timer); reject(new Error(t('meeting.uploadNetworkError'))) }
    xhr.onabort = () => { clearTimeout(timer); reject(new Error(t('meeting.uploadTimeout'))) }
    xhr.send(blob)
    // #endif
    // #ifndef H5
    reject(new Error(t('meeting.uploadPlatformUnsupported')))
    // #endif
  })
}

// ==================== 电平与清理 ====================

function startLevelMeter() {
  try {
    const Ctx = window.AudioContext || window.webkitAudioContext
    if (!Ctx) return
    audioContext = new Ctx()
    const source = audioContext.createMediaStreamSource(mediaStream)
    analyser = audioContext.createAnalyser()
    analyser.fftSize = 256
    source.connect(analyser)
    const buf = new Uint8Array(analyser.frequencyBinCount)
    meterAvailable = true
    levelTimer = setInterval(() => {
      if (!analyser || recorderState.status === 'paused') { recorderState.level = 0; return }
      analyser.getByteTimeDomainData(buf)
      let sum = 0
      for (let i = 0; i < buf.length; i++) {
        const v = (buf[i] - 128) / 128
        sum += v * v
      }
      // RMS 放大到肉眼可见的范围，封顶 1
      recorderState.level = Math.min(1, Math.sqrt(sum / buf.length) * 4)
      if (recorderState.level > peakLevel) peakLevel = recorderState.level
    }, LEVEL_INTERVAL_MS)
  } catch (e) {
    // 电平只是视觉反馈，拿不到不影响录音
  }
}

function cleanupMedia() {
  // 轨道不停的话 macOS 状态栏会一直亮着录音指示灯
  try { (mediaStream || { getTracks: () => [] }).getTracks().forEach(t => t.stop()) } catch (e) { /* ignore */ }
  try { if (audioContext) audioContext.close() } catch (e) { /* ignore */ }
  if (secondsTimer) clearInterval(secondsTimer)
  if (levelTimer) clearInterval(levelTimer)
  secondsTimer = null
  levelTimer = null
  mediaRecorder = null
  mediaStream = null
  audioContext = null
  analyser = null
}

export function formatSeconds(total) {
  const h = Math.floor(total / 3600)
  const m = Math.floor((total % 3600) / 60)
  const s = total % 60
  const mm = String(m).padStart(2, '0')
  const ss = String(s).padStart(2, '0')
  return h > 0 ? `${h}:${mm}:${ss}` : `${mm}:${ss}`
}
