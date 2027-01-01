// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 并排开着别的案件时，文件和 AI 指令各归各的案件。这里只有判断，不发请求，也不 import，单测直接载入。
//
// 别的案件的文件是普通文件标签，另带 workspaceProjectId（它的案件号）和 matterName（案件名）。
// 助理写的文件也带 workspaceProjectId，但没有 matterName，两种不能混。

/** 是不是别的案件的文件标签 */
export const isMatterTab = tab => tab?.matterName != null
/** 别的案件的文件给它的案件号；打开着的案件、助理写的文件都是空串 */
export const matterKey = tab => isMatterTab(tab) ? String(tab.workspaceProjectId) : ''

/**
 * 文件开在哪一侧：每个案件待在自己那一侧，律师正看着的另一个案件的文件不被盖住。
 * 没开别的案件的文件时，和原来一样：分屏开在焦点那侧，不分屏开在左边。
 */
export function paneForFile({ splitMode, focusedPane, left, right }, file) {
  const at = { left, right }
  const mine = tab => !tab || matterKey(tab) === matterKey(file)
  if (!splitMode) return mine(left) ? 'left' : 'right'
  const near = focusedPane === 'right' ? 'right' : 'left'
  const far = near === 'right' ? 'left' : 'right'
  if (mine(at[near])) return near
  if (mine(at[far])) return far
  return matterKey(file) && !matterKey(at[near]) ? far : near
}

/** 能不能改这个案件的文件，与页面的 canWriteProject 同一套规则。cloud 是案件库状态，读不到时不拦。 */
export function canWriteMatter({ user, project, members, cloud }) {
  const uid = user?.id
  if (uid == null || uid === '' || !Number.isSafeInteger(Number(uid)) || Number(uid) <= 0) return false
  if (!['USER', 'ADMIN'].includes(String(user.role || '').toUpperCase()) || project?.id == null) return false
  if (project.ownerState === 'OWNERLESS') return false
  if (cloud && cloud.linked !== false && (cloud.removed || cloud.myRole === 'READ_ONLY')) return false
  if (project.userId != null && String(project.userId) === String(uid)) return true
  return (members || []).some(m => m.userId != null && String(m.userId) === String(uid) &&
    (m.role === 'ADMIN' || m.role === 'PARTICIPANT'))
}

/** 这个案件在眼前的文件标签和它所在的那一侧：焦点那侧优先；没有为 null */
export function matterFront(page, id) {
  const near = page.focusedPane === 'right' ? 'right' : 'left'
  for (const pane of [near, near === 'right' ? 'left' : 'right']) {
    const tab = pane === 'right' ? page.activeFileRight : page.activeFileLeft
    if (tab && matterKey(tab) === String(id)) return { pane, tab }
  }
  return null
}

// 下划线开头的是页面自己的记账。只有这几样是两边共用的实物，其余每个案件各记各的，
// 免得这边正在写的一段记到那边的文件上。
const SHARED = new Set(['_libreRefs', '_plainTextRefs', '_drawioRefs', '_projectVersionBusy', '_versionStatusDisposed'])

/**
 * 从一个案件的角度看这张页面：AI 指令的处理照用页面那一套（methods 传没绑定过的原函数），
 * 但「开着哪份文件、哪个编辑器、哪条对话」只看得见这个案件的。写进去的状态留在这里，不落到页面上。
 */
export function createMatterScope(page, matter, methods) {
  const id = String(matter.id)
  const only = tabs => (tabs || []).filter(tab => matterKey(tab) === id)
  const active = pane => {
    const tab = pane === 'right' ? page.activeFileRight : page.activeFileLeft
    return tab && matterKey(tab) === id ? tab.id : null
  }
  const executor = () => {
    const front = matterFront(page, id)
    return (front && page.useLibreEditor(front.tab) && page.getLibreExecutorMap()[front.pane + ':' + front.tab.id]) || null
  }
  const own = Object.create(null)
  Object.assign(own, methods, {
    projectId: id,
    assistantFileOpen: false,
    isChatMode: false,
    hasNamedProject: true,
    editorHoldsAssistantFile: () => false,
    agentOpenSelection: () => JSON.stringify([id, own.focusedPane, own.activeFileIdLeft, own.activeFileIdRight]),
    libreBootingInstances: () => page.libreBootingInstances(id),
    wakeRestingLibre: (fileId = null) => page.wakeRestingLibre?.(fileId, id),
    chatPaneFor: conversationId => page.firmPaneChat(page.firmPaneOf(conversationId)),
    openChats: () => page.firmPanes.filter(pane => String(pane.matter?.id) === id).map(pane => page.firmPaneChat(pane)).filter(Boolean),
    // AI 开的文件不抢律师正用着的那一侧
    openFile: (file, opts = {}) => page.openFile(
      { ...file, projectId: id, workspaceProjectId: id, matterName: matter.name || '' }, { ...opts, quiet: true }),
    openFileLinkTarget: target => page.openMatterFile(matter, target),
  })
  const live = {
    libreOfficeExecutor: executor,
    libreOfficeActive: () => !!executor(),
    focusedPane: () => matterFront(page, id)?.pane || 'right',
    leftFiles: () => only(page.leftFiles),
    rightFiles: () => only(page.rightFiles),
    activeFileIdLeft: () => active('left'),
    activeFileIdRight: () => active('right'),
    canWriteProject: () => !page.isClientView && page.firmMatterAccess?.[id] === true,
    $refs: () => ({ chatInterface: own.openChats()[0] }),
  }
  for (const key of Object.keys(live)) Object.defineProperty(own, key, { get: live[key], enumerable: true, configurable: true })
  return new Proxy(own, {
    has: (target, key) => key in target || key in page,
    get(target, key) {
      if (key in target) return target[key]
      if (typeof key !== 'string') return page[key]
      if (key.startsWith('_') && !SHARED.has(key) && !page.$options?.methods?.[key]) return undefined
      const value = page[key]
      return key.startsWith('$') && typeof value === 'function' ? value.bind(page) : value
    },
    set(target, key, value) {
      if (!(key in live)) target[key] = value
      return true
    },
  })
}
