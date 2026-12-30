// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 云端功能（手机采集整理、会话助理、客户问答助手）用 AI 的单独同意，dev-board#2650。
// 第一次用到时问一次，不在启动时问；说过「暂不同意」的人再用到时，还是这个框，换成一句「需要你同意」。
import { t } from '@/i18n/index.js'

export const CLOUD_CONSENT_ASK_EVENT = 'awd:cloud-consent-ask'
export const CLOUD_CONSENT_CHANGED_EVENT = 'awd:cloud-consent-changed'

/** @returns {Promise<{state:'ask'|'blocked'|'ok', answer:'yes'|'no'|''}>} */
export async function cloudConsent(method = 'GET') {
  const { default: api } = await import('@/services/api.js')
  const res = await api.request({ url: '/api/ai/cloud-consent', method, accountPrompt: false })
  const status = (res && (res.data || res)) || {}
  if (method !== 'GET') uni.$emit(CLOUD_CONSENT_CHANGED_EVENT, status)
  return status
}

/**
 * 用云端功能前调一次。能用就返回；这次没有得到同意就抛出一句话，由那个功能原样显示。
 * opening：只是打开这个功能——没问过就问；说过不的人不再弹框，由页面里那句话和「同意」承接。
 * 查不到（没连账户、没网、网页版没有这个接口）时不拦：真正的闸在服务器上。
 */
export async function requireCloudConsent({ opening = false, read = cloudConsent, ask = askInDialog } = {}) {
  let status
  try { status = await read() } catch (e) { return }
  if (status.state !== 'ask' && status.state !== 'blocked') return
  if (!(opening && status.state === 'blocked') && await ask(status) === true) return
  throw new Error(t('cloudConsent.needed'))
}

let open = null
function askInDialog(status) {
  // 两个地方同时要用：同一个框，同一个回答
  open = open || new Promise(done => uni.$emit(CLOUD_CONSENT_ASK_EVENT, { blocked: status.state === 'blocked', done })).finally(() => { open = null })
  return open
}
