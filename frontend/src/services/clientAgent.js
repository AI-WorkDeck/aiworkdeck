// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Client Q&A Assistant (dev-board#1896). Desktop builder calls go to the local backend, which forwards the lawyer's
// actions to the case library; portal calls go straight to the case server with the client's access-code session.
import api from '@/services/api.js'
import { ddClientJson } from '@/services/ddClient.js'

const data = result => (result && typeof result.code !== 'undefined' ? result.data : result)
const builder = (path, method = 'GET', body, extra = {}) =>
  api.request({ url: `/api/client-agent-builder${path}`, method, ...(body === undefined ? {} : { data: body }), ...extra }).then(data)

export const clientAgentFolders = () => builder('/folders')
export const clientAgentProject = projectId => builder(`/projects/${projectId}`)
// The same case on this server itself (its own web pages); a computer's backend answers 404.
export const serverClientAgent = projectId => api.request({ url: `/api/projects/${projectId}/client-agent`, method: 'GET' }).then(data)
export const clientAgentUpdates = (projectId, agentId, version) => builder(`/projects/${projectId}/updates?agentId=${Number(agentId) || 0}&version=${Number(version) || 0}`)
export const saveClientAgentDraft = (projectId, definition) => builder(`/projects/${projectId}/draft`, 'PUT', definition)
export const testClientAgent = (projectId, definition, question, history) =>
  builder(`/projects/${projectId}/test`, 'POST', { definition, question, history }, { timeout: 120000 })
export const publishClientAgent = (projectId, definition) => builder(`/projects/${projectId}/publish`, 'POST', definition, { timeout: 180000 })
export const setClientAgentStatus = (projectId, status) => builder(`/projects/${projectId}/status`, 'POST', { status })
export const setClientAgentLimit = (projectId, monthlyCents) => builder(`/projects/${projectId}/limit`, 'POST', { monthlyCents })
export const deleteClientAgent = projectId => builder(`/projects/${projectId}`, 'DELETE')
export const clientAgentEscalations = projectId => builder(`/projects/${projectId}/escalations`)
export const resolveClientAgentEscalation = (projectId, id, reply) => builder(`/projects/${projectId}/escalations/${id}/resolve`, 'POST', { reply })

// Portal (case server). connectionId is the portal's 'portal-…' connection holding the client's session.
export const portalAgentInfo = connectionId => ddClientJson('/api/client-agent/portal', 'GET', undefined, connectionId)
export function portalAgentMessages(connectionId, afterId, ids = []) {
  const query = [afterId ? `afterId=${encodeURIComponent(afterId)}` : '', ...ids.map(id => `ids=${encodeURIComponent(id)}`)].filter(Boolean).join('&')
  return ddClientJson(`/api/client-agent/portal/messages${query ? `?${query}` : ''}`, 'GET', undefined, connectionId)
}
export const portalAgentAsk = (connectionId, text, clientMessageId) =>
  ddClientJson('/api/client-agent/portal/ask', 'POST', { text, clientMessageId }, connectionId)
export const portalAgentEscalate = (connectionId, messageId) =>
  ddClientJson('/api/client-agent/portal/escalate', 'POST', { messageId }, connectionId)
