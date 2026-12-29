// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import api, { getApiBaseUrl, getCloudAccountGeneration } from '@/services/api.js'
import { getSessionId } from '@/utils/auth.js'
import { requireCloudConsent } from '@/services/cloudAiConsent.js'

export const messageCenterIdentity = () => `${getApiBaseUrl()}:${getSessionId() || ''}:${getCloudAccountGeneration()}`

export async function messageCenterRequest(action, params = {}, projectId = null) {
  // 会话助理在云端用 AI：第一次叫它时先问（dev-board#2650）；人与人的消息不受影响
  const identity = messageCenterIdentity()
  if (action === 'im' && params.action === 'agentReply') await requireCloudConsent()
  if (identity !== messageCenterIdentity()) { const error = new Error('Account changed'); error.stale = true; throw error }
  const result = await api.request({ url: '/api/message-center/action', method: 'POST',
    data: { action, params, ...(projectId ? { projectId } : {}) }, logBody: false, accountPrompt: false, timeout: 120000 })
  if (identity !== messageCenterIdentity()) { const error = new Error('Account changed'); error.stale = true; throw error }
  return result && typeof result.code !== 'undefined' ? result.data : result
}

export const messageCenterIm = (action, params = {}, projectId = null) => messageCenterRequest('im', { action, params }, projectId)
