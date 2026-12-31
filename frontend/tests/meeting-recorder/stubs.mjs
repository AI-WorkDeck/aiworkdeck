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
