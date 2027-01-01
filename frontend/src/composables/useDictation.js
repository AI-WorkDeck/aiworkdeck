// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 输入框的语音输入：点一下开始说，再点一下停，说的话写进输入框。只用本机识别，录音不离开这台电脑。
// 依赖全部由调用方给，这里不 import 接口与界面，方便单测。
import { ref } from 'vue'

export const MAX_SECONDS = 300
/** 比这还短的是误点，不拿去识别。 */
const MIN_MS = 500
const MIMES = ['audio/webm;codecs=opus', 'audio/webm', 'audio/ogg;codecs=opus', 'audio/mp4']

const pickMime = () => MIMES.find(type => MediaRecorder.isTypeSupported?.(type)) || ''
const formatOf = type => (/ogg/.test(type) ? 'ogg' : /mp4/.test(type) ? 'm4a' : 'webm')

async function toBase64(blob) {
  const bytes = new Uint8Array(await blob.arrayBuffer())
  let text = ''
  for (let i = 0; i < bytes.length; i += 0x8000) text += String.fromCharCode(...bytes.subarray(i, i + 0x8000))
  return btoa(text)
}

const MAC = typeof navigator !== 'undefined' && /Mac/.test(navigator.platform || '')
export const DICTATION_KEYS = MAC ? '⌘E' : 'Ctrl+E'
/** 是不是语音输入那组键；选字途中不算。 */
export const isDictationKey = (e, mac = MAC) => (/^[a-z]$/i.test(e.key) ? e.key.toLowerCase() === 'e' : e.code === 'KeyE') && !e.altKey && !e.shiftKey && !e.isComposing && !e.repeat
  && (mac ? e.metaKey && !e.ctrlKey : e.ctrlKey && !e.metaKey)

// 中日韩、泰文词与词之间不空格，其余文字接着写要空一格
const NO_SPACE = /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Thai}\u3000-\u303f\uff00-\uffef]/u
/** 接在 before 后面时，要不要先空一格。 */
export function spaced(before, text) {
  const last = [...String(before || '')].at(-1)
  const first = [...text][0]
  if (!last || !first || /\s/.test(last) || /[([{“‘«]/.test(last)) return text
  return NO_SPACE.test(last) || NO_SPACE.test(first) ? text : ' ' + text
}

/**
 * @param probe        本机识别装好了没有，返回 {status}
 * @param transcribe   ({audioBase64, format}) → {text}；没转成就抛错
 * @param confirm      ({title, content, confirmText, cancelText}) → 点了确定为 true
 * @param say          一句提示
 * @param conversation 现在这条对话的标识；说完时不是开始那一条，先问再写
 * @param insert       写进输入框
 * @param install      去装本机识别
 * @param allowMic     去系统设置里打开麦克风
 */
export function useDictation({ probe, transcribe, confirm, say, t, conversation, insert, install, allowMic }) {
  const state = ref('idle') // idle | starting | recording | transcribing
  let alive = true
  let stream = null
  let recorder = null
  let timer = null

  // 轨道不停的话，系统状态栏会一直亮着录音指示
  const release = () => {
    clearTimeout(timer)
    stream?.getTracks().forEach(track => track.stop())
    stream = recorder = null
  }

  async function start() {
    state.value = 'starting'
    const from = conversation()
    try {
      const { status } = await probe()
      if (!alive) return
      if (status === 'RUNTIME_MISSING' || status === 'MODEL_MISSING') {
        state.value = 'idle'
        if (await confirm({ title: t('chat.dictationInstallTitle'), content: t('chat.dictationInstallContent'), confirmText: t('chat.dictationInstallGo') })) install()
        return
      }
      const opened = await navigator.mediaDevices.getUserMedia({ audio: true })
      stream = opened
      if (!alive) return release()
      const mimeType = pickMime()
      const chunks = []
      const startedAt = Date.now()
      recorder = new MediaRecorder(opened, { ...(mimeType && { mimeType }), audioBitsPerSecond: 32000 })
      recorder.ondataavailable = ({ data }) => { if (data?.size) chunks.push(data) }
      // 拔掉麦克风也会走到这里：已经说的照样转
      recorder.onstop = () => {
        const type = recorder?.mimeType || mimeType || 'audio/webm'
        release()
        if (!alive) return
        if (!chunks.length || Date.now() - startedAt < MIN_MS) { state.value = 'idle'; return }
        void send(new Blob(chunks, { type }), formatOf(type), from)
      }
      recorder.start()
      timer = setTimeout(stop, MAX_SECONDS * 1000)
      state.value = 'recording'
    } catch (error) {
      release()
      state.value = 'idle'
      if (!alive) return
      if (error?.name === 'NotAllowedError') {
        if (await confirm({ title: t('chat.dictationMicOffTitle'), content: t('chat.dictationMicOffContent'), confirmText: t('chat.dictationMicOffGo') })) allowMic()
      } else say(t(error?.name === 'NotFoundError' ? 'chat.dictationNoMic' : 'chat.dictationNotStarted'))
    }
  }

  function stop() {
    if (recorder && recorder.state !== 'inactive') recorder.stop()
  }

  // 没转成时录音留着：说过的话不能因为一次出错就没了
  async function send(blob, format, from) {
    state.value = 'transcribing'
    try {
      const audioBase64 = await toBase64(blob)
      let text = null
      while (text === null) {
        try {
          text = String((await transcribe({ audioBase64, format }))?.text || '').trim()
        } catch (error) {
          if (!alive) return
          const again = await confirm({
            title: t('chat.dictationFailedTitle'), content: error?.message || t('chat.dictationFailedContent'),
            confirmText: t('chat.dictationRetry'), cancelText: t('chat.dictationDiscard'),
          })
          if (!alive || !again) return
        }
      }
      if (!alive) return
      if (!text) { say(t('chat.dictationNothing')); return }
      if (conversation() !== from && !(await confirm({
        title: t('chat.dictationMovedTitle'), content: text.length > 120 ? text.slice(0, 120) + '…' : text,
        confirmText: t('chat.dictationMovedOk'), cancelText: t('chat.dictationDiscard'),
      }))) return
      if (alive) insert(text)
    } finally {
      state.value = 'idle'
    }
  }

  return {
    state,
    toggle() {
      if (state.value === 'idle') void start()
      else if (state.value === 'recording') stop()
    },
    dispose() {
      alive = false
      if (recorder && recorder.state !== 'inactive') recorder.stop()
      release()
    },
  }
}
