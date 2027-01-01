// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Web 插件桥 docs.* / extract.* / ai.status 的 REST 落点（dev-board#2506 PR-B）。
// 成功回 {code:0, data}，这里只返回 data；业务失败由 api.request reject，err.reason 即桥错误码。
// 一律 accountPrompt:false（插件调用不弹登录层，登录走 ai.signIn）与 logBody:false（文档内容不进控制台）。
import api, { getApiBaseUrl } from '@/services/api.js'

const json = { 'Content-Type': 'application/json' }
const enc = encodeURIComponent
const base = (pluginId, projectId) => `/api/plugins/${enc(pluginId)}/projects/${enc(projectId)}`

async function call(url, method, data, extra) {
  const options = { url, method, header: json, accountPrompt: false, logBody: false, ...(extra || {}) }
  if (data !== undefined) options.data = data
  try {
    const res = await api.request(options)
    return res && typeof res === 'object' && res.data !== undefined ? res.data : (res || {})
  } catch (err) {
    if (err && typeof err === 'object' && !err.reason) {
      if (err.maybeProcessed || err.maintenance) { // not an ordinary failure: the panel must not send it again by itself
        err.reason = err.maybeProcessed ? 'maybe_processed' : 'maintenance'
      } else if (err.data && typeof err.data.reason === 'string' && err.data.reason) {
        err.reason = err.data.reason
      } else if (err.status === 403) {
        err.reason = 'permission_denied'
      } else if (err.status === 404) {
        err.reason = 'not_found'
      } else if (err.status === 429) {
        err.reason = 'quota_exceeded'
      }
    }
    throw err
  }
}

function query(params) {
  const parts = Object.entries(params).filter(([, v]) => v !== undefined && v !== null && v !== '')
    .map(([k, v]) => `${enc(k)}=${enc(v)}`)
  return parts.length ? '?' + parts.join('&') : ''
}

export const listPluginDocs = (pluginId, projectId, kind) => call(base(pluginId, projectId) + '/docs' + query({ kind }), 'GET')
export const createPluginDoc = (pluginId, projectId, body) => call(base(pluginId, projectId) + '/docs', 'POST', body)
export const getPluginDoc = (pluginId, projectId, docId, body) => call(`${base(pluginId, projectId)}/docs/${enc(docId)}/get`, 'POST', body)
export const patchPluginDoc = (pluginId, projectId, docId, body) => call(`${base(pluginId, projectId)}/docs/${enc(docId)}/patch`, 'POST', body)
export const renamePluginDoc = (pluginId, projectId, docId, body) => call(`${base(pluginId, projectId)}/docs/${enc(docId)}/rename`, 'POST', body)
export const deletePluginDoc = (pluginId, projectId, docId) => call(`${base(pluginId, projectId)}/docs/${enc(docId)}`, 'DELETE')

export const startExtractRun = (pluginId, projectId, body) => call(base(pluginId, projectId) + '/extract/runs', 'POST', body)
export const getExtractRun = (pluginId, projectId, runId) => call(`${base(pluginId, projectId)}/extract/runs/${enc(runId)}`, 'GET')
export const getActiveExtractRun = (pluginId, projectId, tableId) => call(`${base(pluginId, projectId)}/extract/tables/${enc(tableId)}/active-run`, 'GET')
export const getExtractCells = (pluginId, projectId, tableId, { sinceSeq, limit } = {}) =>
  call(`${base(pluginId, projectId)}/extract/tables/${enc(tableId)}/cells` + query({ sinceSeq, limit }), 'GET')
export const confirmExtractRun = (pluginId, projectId, runId) => call(`${base(pluginId, projectId)}/extract/runs/${enc(runId)}/confirm`, 'POST', {})
export const cancelExtractRun = (pluginId, projectId, runId) => call(`${base(pluginId, projectId)}/extract/runs/${enc(runId)}/cancel`, 'POST', {})
export const resumeExtractRun = (pluginId, projectId, runId) => call(`${base(pluginId, projectId)}/extract/runs/${enc(runId)}/resume`, 'POST', {})
export const estimateExtractRun = (pluginId, projectId, body) => call(base(pluginId, projectId) + '/extract/estimate', 'POST', body)
export const getExtractPassage = (pluginId, projectId, body) => call(base(pluginId, projectId) + '/extract/passage', 'POST', body)
export const parseExtractDrl = (pluginId, projectId, body) => call(base(pluginId, projectId) + '/extract/parse-drl', 'POST', body, { timeout: 150000 })
export const suggestExtractColumns = (pluginId, projectId, body) => call(base(pluginId, projectId) + '/extract/suggest-columns', 'POST', body, { timeout: 120000 })
export const improveExtractPrompt = (pluginId, projectId, body) => call(base(pluginId, projectId) + '/extract/improve-prompt', 'POST', body, { timeout: 90000 })

export const askTabularTable = (pluginId, projectId, tableId, body) =>
  call(`${base(pluginId, projectId)}/tabular/${enc(tableId)}/ask`, 'POST', body, { timeout: 180000 })
export const previewTabularBatch = (pluginId, projectId, tableId, body) =>
  call(`${base(pluginId, projectId)}/tabular/${enc(tableId)}/batch/preview`, 'POST', body, { timeout: 180000 })
export const applyTabularBatch = (pluginId, projectId, tableId, body) =>
  call(`${base(pluginId, projectId)}/tabular/${enc(tableId)}/batch/apply`, 'POST', body)
export const undoTabularBatch = (pluginId, projectId, tableId, body) =>
  call(`${base(pluginId, projectId)}/tabular/${enc(tableId)}/batch/undo`, 'POST', body)
export const generateTabularDdReport = (pluginId, projectId, tableId, body) =>
  call(`${base(pluginId, projectId)}/tabular/${enc(tableId)}/dd-report`, 'POST', body, { timeout: 180000 })

export const getPluginAiStatus = (pluginId) => call(`/api/plugins/${enc(pluginId)}/ai/status`, 'GET')

export const listTabularMembers = (pluginId, projectId) => call(base(pluginId, projectId) + '/tabular/members', 'GET')
export const listTabularAssignments = (pluginId, projectId, tableId) =>
  call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/assignments`, 'GET')
export const assignTabularRows = (pluginId, projectId, tableId, body) =>
  call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/assignments`, 'POST', body)
export const getTabularCommentCounts = (pluginId, projectId, tableId) =>
  call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/comments/counts`, 'GET')
export const listTabularComments = (pluginId, projectId, tableId, { fileId, columnId } = {}) =>
  call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/comments` + query({ fileId, columnId }), 'GET')
export const addTabularComment = (pluginId, projectId, tableId, body) =>
  call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/comments`, 'POST', body)
export const resolveTabularComment = (pluginId, projectId, tableId, commentId, body) =>
  call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/comments/${enc(commentId)}/resolve`, 'POST', body)
export const recordTabularAudit = (pluginId, projectId, tableId, body) =>
  call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/audit`, 'POST', body)
export const listTabularAudit = (pluginId, projectId, tableId, { fileId, columnId, limit, after } = {}) =>
  call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/audit/page` + query({ fileId, columnId, limit, after }), 'GET')
export const listTabularNotifications = (pluginId, projectId, page) =>
  call(`${base(pluginId, projectId)}/tabular/notifications` + query({ page }), 'GET')
export const readTabularNotification = (pluginId, projectId, id) =>
  call(`${base(pluginId, projectId)}/tabular/notifications/${enc(id)}/read`, 'POST', {})
export const listTabularShares = (pluginId, projectId, tableId) =>
  call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/shares`, 'GET')
export const createTabularShare = async (pluginId, projectId, tableId, body) => {
  const data = await call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/shares`, 'POST', body)
  if (data && typeof data === 'object' && typeof data.sharePath === 'string' && !data.shareUrl) {
    try {
      const origin = String(getApiBaseUrl() || globalThis.location?.origin || '').replace(/\/+$/, '')
      if (origin) {
        const host = new URL(origin).hostname
        if (host && host !== 'localhost' && host !== '127.0.0.1' && host !== '[::1]' && host !== '::1') {
          return { ...data, shareUrl: origin + data.sharePath }
        }
      }
    } catch (_) { /* ignore */ }
  }
  return data
}
export const revokeTabularShare = (pluginId, projectId, tableId, shareId) =>
  call(`${base(pluginId, projectId)}/tabular/tables/${enc(tableId)}/shares/${enc(shareId)}/revoke`, 'POST', {})

export const listTabularTemplates = (pluginId, projectId) =>
  call(base(pluginId, projectId) + '/tabular/templates', 'GET')
export const saveTabularTemplate = (pluginId, projectId, body) =>
  call(base(pluginId, projectId) + '/tabular/templates', 'POST', body)
export const deleteTabularTemplate = (pluginId, projectId, templateId) =>
  call(`${base(pluginId, projectId)}/tabular/templates/${enc(templateId)}`, 'DELETE')
