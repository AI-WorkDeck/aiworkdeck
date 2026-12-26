// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { onBeforeUnmount, ref, watch } from 'vue'
import { requestKeepAsk, saveKeepAsk, undoKeepAsk } from '@/services/api.js'

const DISMISSED_KEY = 'awd_keep_dismissed'
const MAX_DISMISSED = 200

/** 比较用：不看标点、空白与大小写。 */
export const bareLine = (text) => String(text || '').replace(/[\s\p{P}\p{S}]+/gu, '').toLowerCase()

function dismissedLines() {
  try {
    const list = uni.getStorageSync(DISMISSED_KEY)
    return Array.isArray(list) ? list : []
  } catch { return [] }
}

/**
 * 律师说了「以后都这样」：答完以后问要不要记（dev-board#2816 第二步）。
 * 只活在这一刻：发下一条、换对话、关掉就没了，什么都不存。点了「不用」的，同一个案件里不再问同一条（只记在本机）。
 */
export function useKeepAsk({ conversationId, projectId, streaming, hold }) {
  /** null | { state: 'ask' | 'saving' | 'failed' | 'saved' | 'none', lines: [{ text, asked, here, on }], all, saved, count } */
  const ask = ref(null)
  let ticket = 0
  const reset = () => { ticket++; ask.value = null }

  const finished = async () => {
    reset()
    const mine = ticket
    const conversation = conversationId.value
    if (!conversation) return
    let question = null
    try { question = await requestKeepAsk(conversation) } catch { return } // 问不出来就不问
    if (mine !== ticket || streaming.value || conversation !== conversationId.value) return
    if (question?.none) return show({ state: 'none', lines: [], all: false, saved: [], count: 0 })
    const skip = new Set(dismissedLines())
    const lines = (question?.lines || []).filter((l) => l?.text && !skip.has(`${projectId()}:${bareLine(l.text)}`))
    if (!lines.length) return
    const value = { state: 'ask', lines: lines.map((l) => ({ text: l.text, asked: l.text, here: !!l.here, on: true })), all: !!question.allMatters, saved: [], count: 0 }
    if (!question.direct) return show(value)
    // 律师已经说清了「所有案件」：直接存，只出存好的那一行；没存成才把几条摆出来
    let after
    try { after = await store(value, conversation) } catch { after = { ...value, state: 'failed' } }
    if (mine === ticket) show(after)
  }
  // 出现时不带着正文动
  const show = (value) => hold(() => { ask.value = value })

  const kept = (l) => l.on && l.text.trim()
  const store = async (current, conversation) => {
    const lines = current.lines.filter(kept).map((l) => ({ text: l.text.trim(), here: l.here, edited: l.text.trim() !== l.asked }))
    const result = await saveKeepAsk(conversation, { lines, allMatters: current.all })
    if (!result?.saved?.length) throw new Error('nothing saved')
    // 选了所有案件、却有几条只留在本案（带本案的内容，或没能核对）：存好的那一行要说出来
    const here = current.all ? result.saved.filter((s) => s.space === 'project').length : 0
    return { ...current, state: 'saved', saved: result.saved, count: result.saved.length, here }
  }
  const save = async () => {
    const current = ask.value
    if (!current || (current.state !== 'ask' && current.state !== 'failed')) return
    if (!current.lines.some(kept)) return
    const mine = ticket
    ask.value = { ...current, state: 'saving' }
    try {
      const after = await store(current, conversationId.value)
      if (mine === ticket) ask.value = after
    } catch {
      if (mine === ticket) ask.value = { ...current, state: 'failed' }
    }
  }
  const skip = () => {
    const current = ask.value
    if (!current) return
    const now = current.lines.map((l) => `${projectId()}:${bareLine(l.text)}`)
    try { uni.setStorageSync(DISMISSED_KEY, [...now, ...dismissedLines().filter((d) => !now.includes(d))].slice(0, MAX_DISMISSED)) } catch { /* 下次再问一遍而已 */ }
    reset()
  }
  const undo = async () => {
    const current = ask.value
    if (current?.state !== 'saved' || current.undoing) return
    const mine = ticket
    ask.value = { ...current, undoing: true, undoFailed: false }
    try {
      await undoKeepAsk(conversationId.value, current.saved)
      if (mine === ticket) reset()
    } catch {
      if (mine === ticket) ask.value = { ...current, undoing: false, undoFailed: true }
    }
  }
  watch([conversationId, () => projectId()], reset)
  watch(streaming, (on) => { if (on) reset() })
  onBeforeUnmount(reset)
  return { ask, finished, save, skip, undo }
}
