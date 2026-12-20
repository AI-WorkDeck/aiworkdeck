// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Standing instructions (交办, dev-board#2509): the AI Assistant's long-running tasks and the entries each run leaves
// in the message center. Desktop only; the backend owns scheduling, cost and the confirmation gate.
import api from '@/services/api.js'

const data = result => (result && typeof result.code !== 'undefined' ? result.data : result)
const call = (url, method = 'GET', body) =>
  api.request({ url, method, ...(body === undefined ? {} : { data: body }) }).then(data)

export const listAssignments = projectId => call(`/api/projects/${encodeURIComponent(projectId)}/assignments`)
/** patch: any of { instruction, capCents, state: 'ACTIVE' | 'PAUSED' } */
export const updateAssignment = (id, patch) => call(`/api/assignments/${encodeURIComponent(id)}`, 'PUT', patch)
export const deleteAssignment = id => call(`/api/assignments/${encodeURIComponent(id)}`, 'DELETE')
export const getAssignmentEntry = id => call(`/api/assignment-entries/${encodeURIComponent(id)}`)
export const getPendingAssignmentEntryForFile = (projectId, fileId) =>
  call(`/api/projects/${encodeURIComponent(projectId)}/assignments/pending-entry?fileId=${encodeURIComponent(fileId)}`)
/** decision: 'ACCEPTED' | 'IGNORED' | 'PENDING' */
export const decideAssignmentEntry = (id, decision) => call(`/api/assignment-entries/${encodeURIComponent(id)}/decision`, 'POST', { decision })
export const retryAssignmentEntry = id => call(`/api/assignment-entries/${encodeURIComponent(id)}/retry`, 'POST', {})
/** Deterministic confirmation-card action (dev-board#2509 Round-2 P0): zero LLM call, $0.00, idempotent. */
export const confirmAssignmentCard = ({ conversationId, projectId, questionId, decision, modelId } = {}) =>
  call('/api/assignments/confirm-card', 'POST', { conversationId, projectId, questionId, decision, ...(modelId ? { modelId } : {}) })
