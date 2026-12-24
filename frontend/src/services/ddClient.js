// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { getApiBaseUrl, getCloudAccountGeneration } from './api.js'
import { getAuthHeaders, getSessionId } from '@/utils/auth.js'
import { isClientPortalBuild } from '@/utils/clientPortal.js'
import { getAppLanguage } from '@/utils/appLanguage.js'
import { host } from './host.js'
import { t } from '@/i18n'
import zhDdWorkflow from '@/locales/zh-CN/ddWorkflow.js'

// Portal invitations stay inside this workspace. They never replace the full app account.
const portalConnections = new Map()
export const ddClientIdentity = () => `${getSessionId() || ''}:${getCloudAccountGeneration()}`
const base = () => getApiBaseUrl().replace(/\/$/, '')
const portalStorageKey = () => `awd:dd-portal:${base()}`
function restorePortalConnections() {
  if (!isClientPortalBuild()) return
  try {
    const rows = JSON.parse(sessionStorage.getItem(portalStorageKey()) || '[]')
    if (Array.isArray(rows)) for (const row of rows) {
      if (typeof row?.id === 'string' && row.id.startsWith('portal-') && Number.isSafeInteger(row.projectId)
          && typeof row.session === 'string' && typeof row.name === 'string') portalConnections.set(row.id, row)
    }
  } catch { /* Private browsing may deny storage; the current page still works. */ }
}
function savePortalConnections() {
  try { sessionStorage.setItem(portalStorageKey(), JSON.stringify([...portalConnections.values()])) } catch { /* Memory remains available. */ }
}
const unpack = data => data && (data.code === 0 || data.code === 200) && data.data !== undefined ? data.data : data
// Only exact system messages are translated; unfamiliar server and business text is retained.
const serverErrorKeys = new Map(Object.entries(zhDdWorkflow.client.serverErrors).map(([key, message]) => [message, key]))
// C17：界面上客户用的码统一叫「访问码」，但案件库服务端的固定报错仍是旧写法「邀请码」——按服务端原文也认，
// 否则这几句在英文等界面里不会被翻译（服务端改了措辞之后这几行可以删）
for (const [message, key] of [
  ['请输入有效的邀请码', 'invalidCode'],
  ['邀请码无效、已过期或已撤销，请核对后重试', 'invitationInvalid'],
  ['邀请已失效，请重新输入邀请码', 'invitationExpired'],
  ['受邀项目连接不可用，请重新输入邀请码', 'connectionUnavailable'],
]) if (!serverErrorKeys.has(message)) serverErrorKeys.set(message, key)
export function ddClientErrorMessage(message) {
  const key = serverErrorKeys.get(message)
  return key ? t(`ddWorkflow.client.serverErrors.${key}`) : message || t('ddWorkflow.client.errors.operationFailed')
}
function check(data, status) {
  if (status < 200 || status >= 300 || (data && data.code !== undefined && ![0, 200].includes(data.code))) {
    const error = new Error(ddClientErrorMessage(data?.message))
    error.status = status
    if (data?.reason) error.reason = data.reason
    if (data?.code !== undefined) error.code = data.code
    if (typeof data?.limitBytes === 'number') error.limitBytes = data.limitBytes
    throw error
  }
  return unpack(data)
}
function headers(connectionId) {
  if (String(connectionId || '').startsWith('portal-')) {
    const connection = portalConnections.get(connectionId)
    if (!connection) throw new Error(t('ddWorkflow.client.errors.reenterCode'))
    return { 'X-Session-Id': connection.session, 'X-App-Language': getAppLanguage() }
  }
  const { 'Content-Type': contentType, ...auth } = getAuthHeaders()
  return { ...auth, 'X-App-Language': getAppLanguage() }
}
export async function ddClientJson(path, method = 'GET', data, connectionId) {
  const identity = ddClientIdentity()
  const response = await fetch(base() + path, {
    method, headers: { ...headers(connectionId), 'Content-Type': 'application/json' },
    ...(data === undefined ? {} : { body: JSON.stringify(data) }),
  })
  const result = await response.json()
  if (identity !== ddClientIdentity()) throw new Error(t('ddWorkflow.client.errors.accountChanged'))
  return check(result, response.status)
}
export async function listDdClientConnections() {
  if (isClientPortalBuild()) { restorePortalConnections(); return [...portalConnections.values()].map(({ session, ...view }) => view) }
  return ddClientJson('/api/dd-client/connections')
}
export async function connectDdClient(code, cloudConnectionId) {
  if (!isClientPortalBuild()) return ddClientJson('/api/dd-client/connections', 'POST', { code, cloudConnectionId })
  const data = await ddClientJson('/api/auth/client-login', 'POST', { accessCode: code })
  if (!data?.sessionId || !data?.projectId) throw new Error(t('ddWorkflow.client.errors.incompleteInvitation'))
  const id = `portal-${crypto.randomUUID()}`
  const row = { id, projectId: data.projectId, name: data.projectName || t('ddWorkflow.client.fallbackProject', { id: data.projectId }), session: data.sessionId }
  portalConnections.set(id, row)
  try { const project = await ddClientJson(`/api/projects/${row.projectId}`, 'GET', undefined, id); row.name = project.name || row.name } catch { /* A name lookup does not discard a valid invitation. */ }
  savePortalConnections()
  const { session, ...view } = row
  return view
}
export async function removeDdClientConnection(id) {
  if (id.startsWith('portal-')) { portalConnections.delete(id); savePortalConnections(); return }
  await ddClientJson(`/api/dd-client/connections/${encodeURIComponent(id)}`, 'DELETE')
}
// Project chat in the client portal (B4). The case server pins an access-code client to this project's group and
// re-checks the code on every call; the portal only mirrors what the server allows.
export function portalChat(connectionId, action, params = {}) {
  return ddClientJson('/api/im/action', 'POST', { action, params }, connectionId)
}
export function ddClientPath(scope, path) {
  if (scope.connectionId && !String(scope.connectionId).startsWith('portal-')) {
    return `/api/dd-client/connections/${encodeURIComponent(scope.connectionId)}/dd${path}${scope.requestId ? `?requestId=${encodeURIComponent(scope.requestId)}` : ''}`
  }
  const remotePath = path === '/projects' ? `/projects/${scope.projectId}` : path
  return `/api/dd${remotePath}${scope.projectId ? `?projectId=${encodeURIComponent(scope.projectId)}` : ''}`
}
export const ddClientRead = (scope, path) => ddClientJson(ddClientPath(scope, path), 'GET', undefined, scope.connectionId)
export const ddClientWrite = (scope, path, data) => ddClientJson(ddClientPath(scope, path), 'POST', data, scope.connectionId)
export function ddClientUpload(scope, itemId, files, idempotencyKey, aiConsent, onProgress) {
  const form = new FormData()
  for (const file of files) form.append('files', file, file.name)
  form.append('idempotencyKey', idempotencyKey)
  form.append('aiConsent', String(aiConsent))
  const identity = ddClientIdentity()
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('POST', base() + ddClientPath(scope, `/items/${itemId}/submissions`))
    xhr.timeout = 180000
    for (const [name, value] of Object.entries(headers(scope.connectionId))) xhr.setRequestHeader(name, value)
    xhr.upload.onprogress = event => { if (event.lengthComputable && identity === ddClientIdentity()) onProgress?.(Math.round(event.loaded / event.total * 100)) }
    xhr.onload = () => {
      if (identity !== ddClientIdentity()) { reject(new Error(t('ddWorkflow.client.errors.accountChanged'))); return }
      try { resolve(check(JSON.parse(xhr.responseText), xhr.status)) }
      catch (error) { reject(error instanceof SyntaxError ? new Error(t('ddWorkflow.client.errors.uploadUnknown')) : error) }
    }
    xhr.onerror = () => reject(new Error(t('ddWorkflow.client.errors.networkInterrupted')))
    xhr.ontimeout = () => reject(new Error(t('ddWorkflow.client.errors.uploadTimeout')))
    xhr.onabort = () => reject(new Error(t('ddWorkflow.client.errors.uploadCanceled')))
    xhr.send(form)
  })
}
export async function ddClientDownload(scope, path, name = t('ddWorkflow.client.fallbackFile')) {
  const identity = ddClientIdentity()
  const response = await fetch(base() + ddClientPath(scope, path), { headers: headers(scope.connectionId) })
  if (!response.ok || (response.headers.get('content-type') || '').includes('application/json')) {
    check(await response.json(), response.status)
    throw new Error(t('ddWorkflow.client.errors.downloadFailed'))
  }
  const blob = await response.blob()
  if (identity !== ddClientIdentity()) throw new Error(t('ddWorkflow.client.errors.accountChanged'))
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url; link.download = name; link.click()
  setTimeout(() => URL.revokeObjectURL(url), 30000)
}

// Translate only server-owned notification prefixes; document and checklist names stay verbatim.
export function ddClientNotificationText(row) {
  const prefixes = row.kind === 'PUBLISHED' ? [['律师已发送尽调清单：', 'published']]
    : row.kind === 'REVIEW' ? [['律师已确认：', 'approved'], ['律师已退回：', 'rejected'], ['律师已撤回审核：', 'withdrawn']] : []
  const title = row.title || ''
  const match = prefixes.find(([prefix]) => title.startsWith(prefix))
  return match ? t(`ddWorkflow.client.notifications.${match[1]}`, { name: title.slice(match[0].length) }) : title
}

// Shared by the always-mounted shell and the portal. A poll never asks for permission.
let notificationScope = ''
const notified = new Set()
let polling = null
export function ddNotificationPermission() {
  return typeof window !== 'undefined' && window.Notification ? window.Notification.permission : 'unavailable'
}
export async function enableDdNotifications() {
  if (ddNotificationPermission() === 'default') await window.Notification.requestPermission()
  return ddNotificationPermission()
}
// C51: `skip` = connections already known to be revoked (not polled again); the result's `revoked` lists the ones
// the case library just answered ACCESS_REVOKED for, so the open page can switch to the revoked state at once.
export function pollDdClientNotifications({ onOpen, skip = [] } = {}) {
  if (polling) return polling
  polling = (async () => {
    const identity = ddClientIdentity()
    if (notificationScope !== identity) { notificationScope = identity; notified.clear() }
    const connections = await listDdClientConnections()
    const notifications = []
    const revoked = []
    for (const connection of connections) {
      if (skip.includes(connection.id)) continue
      try {
        const rows = await ddClientRead({ connectionId: connection.id, projectId: connection.projectId }, '/notifications')
        if (identity !== ddClientIdentity()) return { unread: 0, notifications: [], revoked: [] }
        for (const row of rows) {
          if (row.readAt) continue
          const title = ddClientNotificationText(row)
          notifications.push({ ...row, title, connectionId: connection.id })
          const key = `${connection.id}:${row.id}`
          if (!notified.has(key) && ddNotificationPermission() === 'granted') {
            notified.add(key)
            try {
              const notification = new window.Notification(t('ddWorkflow.client.notificationTitle'), { body: title, tag: `dd-${key}` })
              notification.onclick = () => { window.focus(); host.app?.focusWindow?.(); onOpen?.({ ...row, connectionId: connection.id }); notification.close() }
            } catch { /* The unread inbox remains available when the OS blocks notifications. */ }
          }
        }
      } catch (e) {
        // An expired invitation must not stop notifications from other projects; a revoked one is reported.
        if (e?.reason === 'ACCESS_REVOKED') revoked.push(connection.id)
      }
    }
    return { unread: notifications.length, notifications, revoked }
  })().finally(() => { polling = null })
  return polling
}
