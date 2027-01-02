// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { request } from '../adapters/bridge.js'
export const voice = (operation, params = {}, options) => request('voice', operation, params, options)
// These can start the local speech service (up to 60 s), and a reading then loads the model (the backend waits
// 180 s for it, dev-board#2226). The plugin channel gives up after 60 s by default and allows 300 s at most.
export const TTS_TIMEOUT_MS = 270000
export const getTtsVoices = () => voice('voices', {}, { timeoutMs: TTS_TIMEOUT_MS })
export const generateTtsAudio = (params, options) => voice('synthesize', params, { timeoutMs: TTS_TIMEOUT_MS, ...options })
export const promptFeatureNotConfigured = () => {
  let isEn = false
  try {
    if (typeof document !== 'undefined' && document.documentElement?.lang === 'en-US') isEn = true
    else if (typeof localStorage !== 'undefined' && localStorage.getItem('checkba_app_language') === 'en-US') isEn = true
  } catch (_) { /* ignore */ }
  return window.awd.ui.toast(isEn ? 'Speech component is not ready yet. Please check again.' : '语音组件尚未就绪，请重新检测。')
}
export const getMeetingRecordings = () => voice('list')
export const getMeetingRecording = id => voice('get', { id })
export const transcribeMeetingRecording = id => voice('transcribe', { id }, { timeoutMs: 120000 })
export const updateMeetingRecording = (id, payload) => voice('update', { id, payload })
export const exportMeetingTranscript = id => voice('export', { id })
export const getMeetingMinutesPrompt = id => voice('minutes', { id })
export const deleteMeetingRecording = id => voice('delete', { id })
export const getPlatformServices = () => voice('tier')
export const setPlatformServiceProvider = (_service, provider) => voice('setTier', { provider })
export const getMeetingAsrNotice = () => voice('notice')
export const acknowledgeMeetingAsrNotice = () => voice('acknowledgeNotice')
export const probeLocalAsr = () => voice('probe')
// 宿主弹费用确认后才写开关（dev-board#1888）；projectId 由宿主取当前项目，不信面板传参
export const setMeetingAutoInterview = (_projectId, enabled) => voice('setAutoInterview', { enabled: !!enabled })
export const getApiBaseUrl = () => { throw new Error('Direct network access is unavailable in plugins') }
