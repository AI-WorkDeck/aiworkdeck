// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「助理」接口（dev-board#2588）。契约：docs/superpowers/specs/2026-12-22-assistants-api-contract.md。
// 只有桌面本机后端注册这些路由；每个助理的对话走现有对话接口，projectId 用它的 homeProjectId。
import api from '@/services/api.js'

const data = result => (result && typeof result.code !== 'undefined' ? result.data : result)
const call = (path, method = 'GET', body) =>
  api.request({ url: '/api/assistants' + path, method, ...(body === undefined ? {} : { data: body }) }).then(data)
const one = id => '/' + encodeURIComponent(id)

/** { assistants, pendingTotal }；首次调用时后端建好默认助理 */
export const listAssistants = () => call('')
export const listAssistantTemplates = () => call('/templates')
export const createAssistant = draft => call('', 'POST', draft)
/** 详情比列表多一个 persona */
export const getAssistant = id => call(one(id))
/** patch: any of { name, avatar, persona } */
export const updateAssistant = (id, patch) => call(one(id), 'PUT', patch)
export const deleteAssistant = id => call(one(id), 'DELETE')

/** { coversAll, matters: [{ projectId, name, covered }] }；改范围的回包另带 movedAssignments / movedTo（转走的交办数与接手的助理名） */
export const getAssistantMatters = id => call(one(id) + '/matters')
export const updateAssistantMatters = (id, scope) => call(one(id) + '/matters', 'PUT', scope)

/** 把助理写的一份文件复制进它负责的一个案件 → { fileId, name, projectId, projectName }（新文件） */
export const saveAssistantFileToMatter = (id, fileId, projectId) => call(`${one(id)}/files${one(fileId)}/save-to-matter`, 'POST', { projectId })

export const listAssistantMemories = id => call(one(id) + '/memories')
export const addAssistantMemory = (id, text) => call(one(id) + '/memories', 'POST', { text })
export const updateAssistantMemory = (id, memoryId, text) => call(one(id) + '/memories' + one(memoryId), 'PUT', { text })
export const deleteAssistantMemory = (id, memoryId) => call(one(id) + '/memories' + one(memoryId), 'DELETE')

export const listAssistantAssignments = id => call(one(id) + '/assignments')
/** status: 'pending' | 'handled' | 'all' → { pendingCount, entries } */
export const listAssistantEntries = (id, status = 'pending', limit = 50) =>
  call(`${one(id)}/entries?status=${encodeURIComponent(status)}&limit=${limit}`)
