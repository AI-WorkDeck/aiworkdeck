// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Clean Enterprise Build (dev-board#1941, A3 c): no Kokoro, so the read-aloud pane speaks with the operating
// system's own voices (Web Speech API). Only on-device voices (localService) are offered, so nothing leaves the
// machine. Same interface and state shape as createTtsReader; playback only, so there is never an export buffer.
import { splitTtsText } from './ttsText.js'

const emptyState = () => ({ status: 'idle', segments: [], currentIndex: -1, generated: 0, generating: false, paused: false, exportBuffer: null })

/** On-device system voices in the pane's voice shape. getVoices() is often empty until 'voiceschanged'. */
export async function listSystemVoices(synth, waitMs = 1500) {
  if (!synth || typeof synth.getVoices !== 'function') return []
  let voices = synth.getVoices() || []
  if (!voices.length && typeof synth.addEventListener === 'function') {
    voices = await new Promise(resolve => {
      const done = () => { clearTimeout(timer); synth.removeEventListener('voiceschanged', done); resolve(synth.getVoices() || []) }
      const timer = setTimeout(done, waitMs)
      synth.addEventListener('voiceschanged', done)
    })
  }
  return voices.filter(v => v && v.localService).map(v => ({ voiceId: v.voiceURI, name: v.name, gender: '', locale: v.lang || '' }))
}

export function createSystemSpeechReader({ synth, Utterance, onChange, onError }) {
  let state = emptyState()
  let rate = 1
  let voice = null
  let token = 0
  let destroyed = false
  const publish = patch => {
    state = { ...state, ...patch }
    if (!destroyed) onChange(state)
  }
  // cancel() fires onend/onerror of the utterance in flight; the token makes those stale
  const silence = () => { token++; synth.cancel() }
  const speak = index => {
    if (index >= state.segments.length) { publish({ status: 'complete', currentIndex: -1, paused: false }); return }
    const mine = ++token
    const u = new Utterance(state.segments[index].trim())
    if (voice) { u.voice = voice; u.lang = voice.lang }
    u.rate = rate
    u.onstart = () => { if (mine === token) publish({ status: 'playing', currentIndex: index, paused: false }) }
    u.onend = () => { if (mine === token) speak(index + 1) }
    u.onerror = event => {
      if (mine !== token) return
      token++
      publish({ status: 'paused', paused: true })
      onError(new Error((event && event.error) || 'speech failed'), 'playback')
    }
    publish({ status: 'buffering', currentIndex: index })
    synth.speak(u)
  }
  const stop = () => { silence(); publish(emptyState()) }
  return {
    getState: () => state,
    async start({ text, voice: voiceId, playbackRate = rate }) {
      stop()
      if (destroyed || !voiceId) return
      const segments = splitTtsText(text)
      if (!segments.length) return
      rate = playbackRate
      voice = (synth.getVoices() || []).find(v => v.voiceURI === voiceId) || null
      publish({ segments, generated: segments.length, generating: false })
      speak(0)
    },
    // speechSynthesis.pause() is unreliable in Chromium: pause = stop this segment, resume = say it again
    pause() {
      if (!['playing', 'buffering'].includes(state.status)) return
      silence()
      publish({ status: 'paused', paused: true })
    },
    resume() {
      if (!state.segments.length) return
      speak(state.status === 'complete' || state.currentIndex < 0 ? 0 : state.currentIndex)
    },
    setRate(value) { rate = value },
    stop,
    destroy() { stop(); destroyed = true }
  }
}
