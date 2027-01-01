// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// meetingRecorder.js 的依赖替身（见 stop-upload-cap.test.mjs 的模块改写）。
// 上传端点固定失败，用来模拟「鉴权过期 / 文件被后台删掉」这类永久性失败。

let finishCalls = 0

// 断言只看状态里的值，不需要真的响应式；而且 worktree 里不一定装了 node_modules，
// 依赖 vue 会让这条用例在干净检出上跑不起来。
export const reactive = (o) => o

export const getApiBaseUrl = () => 'http://127.0.0.1:0'
export const getAuthHeaders = () => ({ 'X-Test': '1' })
// 上传前取云端写入头（de712ebe9 起 meetingRecorder 改走 api.js 的 getCloudWriteHeaders）
export const getCloudWriteHeaders = async () => getAuthHeaders()
// 「录音自动转写并生成笔录」开着时后端建档就打上 PENDING（dev-board#1888）
let createdAutoInterview = null
export const setCreatedAutoInterview = (v) => { createdAutoInterview = v }
export const createMeetingRecording = async () => ({
  meeting: { id: 'm1', audioFileId: 'f1', autoInterview: createdAutoInterview }, configured: true,
})
const finishArgList = []
export const finishMeetingRecording = async (meetingId, durationMs, transcribe) => {
  finishCalls += 1
  finishArgList.push({ meetingId, durationMs, transcribe })
  return { id: 'm1', status: 'RECORDED' }
}
export const finishArgs = () => finishArgList
export const finishCallCount = () => finishCalls
// 断言里要能读出 attempt，所以把参数一起编进返回值
export const t = (key, params) => (params ? key + JSON.stringify(params) : key)
// 付费转写确认（dev-board#968）。默认「用户确认」，保持既有用例的前提不变；
// 需要模拟取消的用例用 setPaidConfirmResult(false)。
let paidConfirmResult = true
const paidConfirmArgList = []
export const confirmPaidTranscription = async (opts) => {
  paidConfirmArgList.push(opts)
  return paidConfirmResult
}
export const setPaidConfirmResult = (v) => { paidConfirmResult = v }
export const paidConfirmArgs = () => paidConfirmArgList
export const deleteMeetingRecording = async () => ({ deleted: true })

// services/maintenance.js：HTTP 回答变成的错误由用例指定；恢复通知由 serverRecovered() 触发（dev-board#3198）
let xhrError = null
export const setXhrError = (fn) => { xhrError = fn }
export const noteXhr = (url, xhr) => xhrError?.(xhr) || null
const recovered = []
export const onServerRecovered = (fn) => { recovered.push(fn) }
export const serverRecovered = () => recovered.forEach((fn) => fn())

// X-S1: utils/errorToast.js (real logic, identity translate)
export { errorText } from '../_lib/error-text.mjs'

// services/host.js、utils/auth.js：网页版；登录的人由用例换
let user = { id: 1 }
export const isDesktopHost = () => false
export const getCurrentUser = () => user
const sessionChanged = []
export const onSessionChanged = (fn) => { sessionChanged.push(fn) }
export const signIn = (id) => { user = id ? { id } : null; sessionChanged.forEach((fn) => fn()) }

// utils/recordingStore.js 的替身：「磁盘」在各个引擎实例（窗口）之间共用；锁按窗口占着，closeWindow() 放掉
// （真的 IndexedDB 与 Web Locks 见 recording-store.browser.mjs）
const disk = new Map() // id → { record, parts: Map(offset → blob) }
const locks = new Map() // id → 等着的窗口
let writable = true
export const recordingDisk = disk
export const setDiskWritable = (v) => { writable = v }
const freeLock = (id) => {
  const next = locks.get(id)?.shift()
  if (next) next(); else locks.delete(id)
}
export const closeWindow = () => { for (const id of [...locks.keys()]) freeLock(id) }
/** 关掉的窗口不再收到通知 */
export const resetListeners = () => { recovered.length = 0; sessionChanged.length = 0 }
export const resetRecordings = () => { disk.clear(); locks.clear(); writable = true; user = { id: 1 }; resetListeners() }
const kept = (id) => {
  const one = {
    ok: true,
    add: async (offset, blob, durationMs) => {
      if (!writable) one.ok = false
      if (one.ok) { disk.get(id).parts.set(offset, blob); disk.get(id).record.durationMs = durationMs }
    },
    update: async (change) => { if (one.ok && disk.has(id)) Object.assign(disk.get(id).record, change) },
    drop: async (last) => { for (const offset of [...disk.get(id).parts.keys()]) if (offset <= last) disk.get(id).parts.delete(offset) },
    release: async () => freeLock(id),
    forget: async () => { disk.delete(id); freeLock(id) },
  }
  return one
}
export const keepTake = (record) => {
  disk.set(record.id, { record: { ...record }, parts: new Map() })
  locks.set(record.id, [])
  return kept(record.id)
}
export const leftTakes = async (owner) => [...disk.values()].map((one) => one.record).filter((one) => one.owner === owner)
export const takeOver = async (id) => {
  if (locks.has(id)) await new Promise((resolve) => locks.get(id).push(resolve))
  else locks.set(id, [])
  const one = disk.get(id)
  if (!one) { freeLock(id); return null }
  return { record: { ...one.record }, parts: [...one.parts].sort((a, b) => a[0] - b[0]).map(([offset, blob]) => ({ offset, blob })), kept: kept(id) }
}
