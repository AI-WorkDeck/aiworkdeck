// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 复制、导出 AI 回答，以及 AI 直接新建文件时的可见标识「AI生成内容」（dev-board#3062）。
// 只有国内版桌面端、且官方云端模型参与过的对话才加，由后端判断；这里负责第一次的询问和复制时加那一行。
import { t } from '@/i18n'
import { getLabelledFiles, getVisibleLabel, removeVisibleLabel, setVisibleLabelOff } from '@/services/api.js'
import { showDialog } from '@/utils/dialog.js'
import { errorText } from './errorToast.js'

/** 用户刚选了「不加」：工作台接着问要不要把刚才那批文件里的也去掉 */
export const VISIBLE_LABEL_OFF_EVENT = 'awd:visible-label-off'

const body = res => (res && res.data) || res || {}
// 状态读不到时沿用这个对话上一次的结果
const known = new Map()
let asking = null
let removalDue = false

/** 选了「不加」、还没问过刚才那批文件；取走即清。工作台当时可能没开着，所以记在这里而不只发事件。 */
export function takeRemovalDue() {
  const due = removalDue
  removalDue = false
  return due
}

/** 申请不加：写清后果，勾选确认责任后才能选。返回后端的新状态，没记上时按「照旧带」算；用户选了保留 = null。 */
export async function requestNoLabel({ termsVersion, text }) {
  const answer = await showDialog({
    title: t('account.visibleLabelAskTitle', { label: text }),
    content: t('account.visibleLabelAskContent', { label: text }) + '\n\n' + t('account.visibleLabelFilesNote', { label: text }),
    checkLabel: t('account.visibleLabelAskCheck'),
    confirmText: t('account.visibleLabelAskOff'),
    cancelText: t('account.visibleLabelAskKeep'),
  })
  if (!answer.confirm) return null
  try {
    const state = body(await setVisibleLabelOff(true, termsVersion))
    if (state.off) {
      removalDue = true
      uni.$emit(VISIBLE_LABEL_OFF_EVENT)
    }
    return state
  } catch (e) {
    uni.showToast({ title: errorText(e, t('account.visibleLabelSaveFailed'), { fixed: true }), icon: 'none' })
    return { off: false }
  }
}

// 对话框开着时又要问一次：等同一个回答
function ask(state) {
  asking = asking || askOnce(state).finally(() => { asking = null })
  return asking
}

async function askOnce(state) {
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
  if (result && state.ask) result.label = await ask(state)
  known.set(conversationId, result)
  return result
}

export function withVisibleLabel(text, label) {
  return label && label.label ? `${label.text}\n${text}` : text
}

const labelled = async projectId => body(await getLabelledFiles(projectId))
const attended = () => new Promise(resolve => {
  if (document.hasFocus()) resolve()
  else window.addEventListener('focus', () => resolve(), { once: true })
})

/**
 * AI 新建的文件先按默认带标识写完，这里事后再问。窗口不在前面（手机发起、人不在）就等用户回来。
 * @param {() => boolean} idle AI 又在干活、或已经离开这个项目就不问，下一轮结束再说
 */
export async function askAfterFiles(projectId, idle) {
  try {
    if (!(await labelled(projectId)).ask) return
    await attended()
    if (!idle()) return
    const state = await labelled(projectId)
    if (state.ask && idle()) await ask(state)
  } catch (e) {
    // 读不到就下次再问；标识照样带
  }
}

/**
 * 选了「不加」之后：刚才那批文件里我们加的标识要不要也去掉。
 * @param {(id: number) => Promise<boolean>} save 文件开着时先存盘；存不下的不去动它
 * @param {(id: number) => Promise<unknown>} reload 文件开着时换成去掉后的内容
 */
export async function offerLabelRemoval(projectId, { save, reload }) {
  let state
  try { state = await labelled(projectId) } catch (e) { return }
  const files = state.files || []
  if (!files.length) return
  const names = files.slice(0, 5).map(f => f.name).join('\n') + (files.length > 5 ? '\n…' : '')
  const answer = await showDialog({
    title: t('account.visibleLabelRemoveTitle', { label: state.text }),
    content: t('account.visibleLabelRemoveContent', { label: state.text, count: files.length }) + '\n\n' + names,
    confirmText: t('account.visibleLabelRemoveYes'),
    cancelText: t('account.visibleLabelAskKeep'),
  })
  if (!answer.confirm) return
  const ready = []
  for (const f of files) if (await save(f.id)) ready.push(f.id)
  let removed = []
  try { if (ready.length) removed = body(await removeVisibleLabel(projectId, ready)).files || [] } catch (e) {}
  for (const id of removed) await reload(id)
  const left = files.length - removed.length
  uni.showToast(left ? { title: t('account.visibleLabelRemoveLeft', { count: left }), icon: 'none', duration: 4000 }
    : { title: t('account.visibleLabelRemoved', { count: removed.length }), icon: 'success' })
}
