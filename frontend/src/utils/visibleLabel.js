// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 复制、导出 AI 回答时的可见标识「AI生成内容」（dev-board#3062）。
// 只有国内版桌面端、且官方云端模型参与过的对话才加，由后端判断；这里负责第一次的询问和复制时加那一行。
import { t } from '@/i18n'
import { getVisibleLabel, setVisibleLabelOff } from '@/services/api.js'
import { showDialog } from '@/utils/dialog.js'

const body = res => (res && res.data) || res || {}
// 状态读不到时沿用这个对话上一次的结果
const known = new Map()
let asking = null

/** 申请不加：写清后果，勾选确认责任后才能选。返回后端的新状态，没记上时按「照旧带」算；用户选了保留 = null。 */
export async function requestNoLabel({ termsVersion, text }) {
  const answer = await showDialog({
    title: t('account.visibleLabelAskTitle', { label: text }),
    content: t('account.visibleLabelAskContent', { label: text }),
    checkLabel: t('account.visibleLabelAskCheck'),
    confirmText: t('account.visibleLabelAskOff'),
    cancelText: t('account.visibleLabelAskKeep'),
  })
  if (!answer.confirm) return null
  try {
    return body(await setVisibleLabelOff(true, termsVersion))
  } catch (e) {
    uni.showToast({ title: t('account.visibleLabelSaveFailed'), icon: 'none' })
    return { off: false }
  }
}

async function ask(state) {
  const changed = await requestNoLabel(state)
  if (changed) return !changed.off
  // 选了保留：记下来，这一版条款不再问。没记上只是下次再问一遍，标识照样带。
  try { await setVisibleLabelOff(false, state.termsVersion) } catch (e) {}
  return true
}

/**
 * 这个对话的回答现在复制或导出，要不要带标识；第一次先问。
 * @returns {Promise<{label: boolean, text: string}|null>} null = 与这个对话无关，照原样
 */
export async function visibleLabelFor(conversationId) {
  if (!conversationId) return null
  let state
  try {
    state = body(await getVisibleLabel(conversationId))
  } catch (e) {
    return known.get(conversationId) || null
  }
  let result = state.applies ? { label: state.label, text: state.text } : null
  if (result && state.ask) {
    // 对话框开着时又点了一次：等同一个回答
    asking = asking || ask(state).finally(() => { asking = null })
    result.label = await asking
  }
  known.set(conversationId, result)
  return result
}

export function withVisibleLabel(text, label) {
  return label && label.label ? `${label.text}\n${text}` : text
}
