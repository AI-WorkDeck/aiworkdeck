// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

export const STARTUP_ENTRY_MODE_KEY = 'awd_startup_entry_mode'
export const VIEW_MODE_STORAGE_KEY = 'awd_last_view_mode'
export const LAYOUT_DEFAULT_KEY = 'awd_layout_default'
export const LAYOUT_NUDGED_KEY = 'awd_firm_nudged'
/** 存着其中任何一样，就是用过的人：最近打开过的项目、启动偏好、上次的布局、首次任务 */
export const USED_BEFORE_KEYS = ['checkba_last_project_id', 'checkba_recent_projects', STARTUP_ENTRY_MODE_KEY, VIEW_MODE_STORAGE_KEY, 'awd_first_tasks']

/** 新用户默认事务所，老用户保留原启动偏好和布局；判过的照旧（fresh = 这次才判，要存下来） */
export function resolveLayoutDefault({ stored, used } = {}) {
  if (stored === 'firm' || stored === 'ide') return { value: stored, fresh: false }
  return { value: used ? 'ide' : 'firm', fresh: true }
}

export function normalizeViewMode(mode) {
  return mode === 'chat' || mode === 'firm' ? mode : 'ide'
}

export function normalizeStartupEntryMode(mode) {
  return mode === 'chat' || mode === 'firm' || mode === 'last' ? mode : 'welcome'
}

export function resolveInitialViewMode({ queryMode, startupEntryMode, lastViewMode, layoutDefault } = {}) {
  if (queryMode === 'chat' || queryMode === 'firm' || queryMode === 'ide') return queryMode
  const startup = normalizeStartupEntryMode(startupEntryMode)
  if (startup === 'chat' || startup === 'firm') return startup
  if (startup === 'last') return normalizeViewMode(lastViewMode)
  if (!startupEntryMode && lastViewMode === 'chat') return 'chat'
  // 用着事务所的人重开还是事务所；默认就是事务所的人，换过别的布局则照上次的
  if (lastViewMode === 'firm') return 'firm'
  if (layoutDefault === 'firm') return lastViewMode ? normalizeViewMode(lastViewMode) : 'firm'
  return 'ide'
}

export function isScratchProject(project) {
  return Boolean(project && project.projectType === 'SCRATCH')
}

/** 有没有能放进右侧画布的标签。事务所布局里助理占的是中间，不算画布里的。 */
export function hasNonWelcomeOpenTabs(openTabs, viewMode) {
  return Array.isArray(openTabs) && openTabs.some((tab) => tab && tab.tabType !== 'welcome' && !(viewMode === 'firm' && tab.tabType === 'assistant'))
}

export function shouldShowChatCanvas({ viewMode, chatCanvasOpen, openTabs } = {}) {
  return Boolean(normalizeViewMode(viewMode) !== 'ide' && chatCanvasOpen && hasNonWelcomeOpenTabs(openTabs))
}

export function buildCrossProjectContextItem(file, project) {
  return {
    id: file.id,
    name: file.name,
    isDir: Boolean(file.isFolder),
    fileType: file.fileType || (file.name && file.name.includes('.') ? file.name.split('.').pop().toLowerCase() : ''),
    projectId: project ? project.id : file.projectId,
    projectName: project ? project.name : (file.projectName || ''),
    readOnly: true,
  }
}

export function flattenProjectFileTree(nodes, parentPath = '') {
  if (!Array.isArray(nodes)) return []
  const byId = new Map()
  const hasNestedChildren = nodes.some((node) => Array.isArray(node?.children))
  if (!hasNestedChildren) {
    nodes.forEach((node) => {
      if (node && node.id != null) byId.set(String(node.id), node)
    })
  }
  const result = []
  const visited = new Set()
  const walk = (node, basePath) => {
    if (!node || visited.has(node)) return
    visited.add(node)
    const relativePath = [basePath, node.name || ''].filter(Boolean).join('/')
    if (!node.isFolder && !node.isDeleted) result.push({ ...node, relativePath })
    let children = Array.isArray(node.children) ? node.children : []
    if (!children.length && !hasNestedChildren && node.id != null) {
      children = nodes.filter((candidate) => candidate && String(candidate.parentId ?? '') === String(node.id))
    }
    children.forEach((child) => walk(child, relativePath))
  }
  const roots = hasNestedChildren ? nodes : nodes.filter((node) => {
    if (!node || node.parentId == null || node.parentId === 0 || node.parentId === '0') return true
    return !byId.has(String(node.parentId))
  })
  roots.forEach((node) => walk(node, parentPath))
  nodes.forEach((node) => walk(node, parentPath))
  return result
}

/** 后端给临时项目起的默认名（ProjectService：LangText.of("临时项目", "Temporary project")，繁中经转换）。 */
const SCRATCH_DEFAULT_NAMES = ['临时项目', '臨時項目', '臨時專案', 'Temporary project']

/**
 * 「整体转为新项目」弹窗预填的名字（问题 19）：当前对话的标题优先；取不到回落项目名；
 * 项目名只是临时项目的默认名时留空，让占位提示说话，不再预填「临时项目」。
 */
export function promoteScratchDefaultName({ conversationTitle, projectName, extraDefaultNames = [] } = {}) {
  const title = String(conversationTitle || '').trim()
  if (title) return title
  const name = String(projectName || '').trim()
  if (!name || SCRATCH_DEFAULT_NAMES.includes(name) || extraDefaultNames.includes(name)) return ''
  return name
}
