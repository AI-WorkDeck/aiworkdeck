// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览的共享取数缓存（dev-board#2641），形制照 utils/taskStore.js。
//
// 左栏的案件信息 / 动态（ProjectHomePane）与中间的「下一步」（ProjectNextPane）读同一份：
// 谁先挂载谁触发请求，另一个复用在途的那一个，同一份数据不取两遍。任务不在这里，走 taskStore。
//
// 缓存形状：overviewStore.byProject[projectId][part] = { data, at, error }
//   profile        GET /api/projects/{id}/profile            → 字段数组
//   conversations  GET /api/projects/{id}/conversations      → { rows(≤5), more }
//   files          GET /api/projects/{id}/files?tree=true    → summarizeFiles 的结果（不留整棵树）
//   stats          GET /api/projects/{id}/overview/stats     → 参与人数、后台任务
//   versions       GET /api/projects/{id}/version/timeline   → 版本数组
//   template       GET /api/files/{id}/text                  → 模板画像四个数；没有画像文件就不发
//
// 纪律：不起定时器；**绝不调版本状态接口**——它在开启时会跑两次 git add，并与工作台争 per-project 锁。
// 客户身份不许取 files（后端也会拒），由调用方按身份决定传哪些 part。
import { markRaw, reactive, toRaw } from 'vue'
import {
  getProjectProfile,
  saveProjectProfileField,
  getProjectConversations,
  getProjectFiles,
  getProjectOverviewStats,
  getVersionTimeline,
  getFileText,
} from '@/services/api.js'
import { onSessionChanged } from '@/utils/auth.js'
import { taskStore } from '@/utils/taskStore.js'
import { GROUP_LIMIT, summarizeFiles, summarizeConversations } from '@/components/project-home/overviewNext.js'
import { summarizeTemplateProfile } from '@/utils/projectHomeFormat.js'

export const overviewStore = reactive({ byProject: {} })

/**
 * 工作台的资源管理器打开项目时本来就要拉整棵树，概览等它那一次、不再自己发。
 * fn(projectId) 返回 Promise<文件数组 | null>；没有资源管理器（左栏收起、直链页）时返回 null，才自己取。
 */
let treeSource = null
export function setProjectTreeSource(fn) {
  treeSource = fn
}
/** 只摘自己挂的那一个：页面栈里可能已经换了新的工作台实例。 */
export function clearProjectTreeSource(fn) {
  if (treeSource === fn) treeSource = null
}

/** 两块面板先后挂载、切面板来回：这段时间内的数据算新的，不重复取。 */
const FRESH_MS = 3000
/**
 * 等这么久还没回来就先按失败处理，给出可重试的错误行；迟到的响应回来仍会接上，错误行自己消失。
 * 取 15 秒：与外壳「仍在启动」的提示同一个点（shellBoot.js），正常启动不到 10 秒；
 * 不动 request() 自己的超时（uni 缺省 60 秒），桌面端冷启动时请求被暂扣着，掐断了就得用户自己重试。
 */
export const SLOW_MS = 15000
const inflight = new Map()
const seq = {}

const dataOf = (res) => (res && res.data) || {}

const LOADERS = {
  profile: async (pid) => dataOf(await getProjectProfile(pid)).fields || [],
  conversations: async (pid) => summarizeConversations(dataOf(await getProjectConversations(pid, { limit: GROUP_LIMIT + 1 })).conversations),
  files: async (pid, current) => {
    const tree = treeSource && await treeSource(pid)
    // 等的时候已经有更新的一份（资源管理器那次响应由 adoptProjectFiles 直接写进来了）：不再扫一遍，也不另发请求
    if (!current()) return null
    const all = tree || await getProjectFiles(pid, null, true)
    // 不是一份清单就当取失败：不许把它当成「没有文件」
    if (!Array.isArray(all)) throw new Error('project files: not a list')
    return summarizeFiles(toRaw(all))
  },
  stats: async (pid) => dataOf(await getProjectOverviewStats(pid)),
  versions: async (pid) => dataOf(await getVersionTimeline(pid, GROUP_LIMIT + 1)).versions || [],
  // 没学过模板、画像读坏了都是常态：返回 null，整行不渲染
  template: async (pid) => {
    const files = overviewPart(pid, 'files')
    const fileId = files && files.data && files.data.templateFileId
    if (!fileId) return null
    const res = await getFileText(fileId)
    try {
      return summarizeTemplateProfile(JSON.parse(typeof (res && res.data) === 'string' ? res.data : ''))
    } catch (e) {
      return null
    }
  },
}

/** 某一份的缓存（没取过为 undefined）。组件在 computed 里读它。 */
export function overviewPart(projectId, part) {
  const entry = overviewStore.byProject[String(projectId)]
  return entry && entry[part]
}

function write(projectId, part, value) {
  const key = String(projectId)
  if (!overviewStore.byProject[key]) overviewStore.byProject[key] = {}
  // 整份换、不就地改：数据本身不做深层响应式（根目录有几百个名字时，那是几百项代理）
  if (value.data && typeof value.data === 'object') markRaw(value.data)
  overviewStore.byProject[key][part] = value
}

/**
 * 取一份并写进缓存；失败时保留旧数据、只记 error，不抛（概览的任何一份失败都不该挡住其余的）。
 *   默认：在途的复用，刚取过的（FRESH_MS 内）不重取；
 *   force：无视新鲜度，仍复用在途的；
 *   restart：数据刚被改过，在途的那次可能拿到旧值，作废它重新取。
 */
export function loadOverviewPart(projectId, part, { force = false, restart = false } = {}) {
  if (projectId == null || projectId === '') return Promise.resolve()
  const key = String(projectId) + ':' + part
  const cached = overviewPart(projectId, part)
  if (!restart) {
    if (inflight.has(key)) return inflight.get(key)
    if (!force && cached && cached.at && Date.now() - cached.at < FRESH_MS) return Promise.resolve()
  }
  const mine = (seq[key] = (seq[key] || 0) + 1)
  const slow = setTimeout(() => {
    if (seq[key] !== mine) return
    inflight.delete(key) // 重试要能真的再发一次
    write(projectId, part, { data: cached ? cached.data : null, at: 0, error: new Error('timeout') })
  }, SLOW_MS)
  const run = (async () => {
    let data = cached ? cached.data : null
    let error = null
    try {
      data = await LOADERS[part](projectId, () => seq[key] === mine)
    } catch (e) {
      error = e || new Error('overview')
    }
    clearTimeout(slow)
    // 乱序护栏：后发的请求（或直接写入）已经更新过，这次的响应——成功或失败——都作废
    if (seq[key] !== mine) return
    inflight.delete(key)
    write(projectId, part, { data, at: Date.now(), error })
  })()
  inflight.set(key, run)
  return run
}

export function loadOverview(projectId, parts, options) {
  return Promise.all(parts.map((part) => loadOverviewPart(projectId, part, options)))
}

/** 直接写入一份（保存成功后的回值、文件树刚拉到的整棵树），并作废在途的旧请求。 */
export function putOverviewPart(projectId, part, data) {
  const key = String(projectId) + ':' + part
  seq[key] = (seq[key] || 0) + 1
  inflight.delete(key)
  write(projectId, part, { data, at: Date.now(), error: null })
}

/**
 * 换了身份：上一个人取来的一概不留（网页端退出登录不刷新页面，内存还在），在途的响应也作废。
 * 任务缓存一起清：概览直接画它。
 */
export function clearOverviewStore() {
  for (const key of Object.keys(seq)) seq[key]++
  inflight.clear()
  overviewStore.byProject = {}
  taskStore.byProject = {}
  taskStore.global = { list: [], summary: null, loadedAt: 0, ranges: [] }
}
onSessionChanged(clearOverviewStore)

/** 资源管理器刚拉完整棵树：直接用它，不再为概览多取一次。 */
export function adoptProjectFiles(projectId, allFiles) {
  // toRaw：资源管理器的清单是深层响应式的，隔着代理读几百个文件要慢一个量级
  putOverviewPart(projectId, 'files', summarizeFiles(toRaw(allFiles)))
}

/** 下次有人要用时重取（现在没人在看，不发请求）。 */
export function expireOverviewPart(projectId, part) {
  const cached = overviewPart(projectId, part)
  if (cached) cached.at = 0
}

export function profileField(projectId, fieldKey) {
  const part = overviewPart(projectId, 'profile')
  const field = part && Array.isArray(part.data) ? part.data.find((f) => f && f.fieldKey === fieldKey) : null
  return (field && field.fieldValue) || ''
}

/** 保存一个档案字段并就地更新缓存；失败抛出，由调用方回滚。 */
export async function saveProfileField(projectId, fieldKey, value) {
  const res = await saveProjectProfileField(projectId, fieldKey, value)
  const row = res && res.data
  const part = overviewPart(projectId, 'profile')
  const fields = (part && part.data) || []
  if (row && row.fieldKey) putOverviewPart(projectId, 'profile', fields.map((f) => (f.fieldKey === row.fieldKey ? row : f)))
  return row
}

/** 绕过缓存重读一次档案（撤销前确认没人改过），读到的顺手写进缓存；失败抛出。 */
export async function rereadProfile(projectId) {
  const fields = await LOADERS.profile(projectId)
  putOverviewPart(projectId, 'profile', fields)
  return fields
}
