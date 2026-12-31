// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 项目里除了本人还有没有别的成员（记忆页「项目成员都能看到这里的内容」那句提示用）。
 *
 * 算谁：本机成员表与案件库成员表合并去重后的律师成员（负责人、管理员、协作人、只读成员）。
 * 客户不算：客户读不到项目记忆（记忆页的项目空间对客户不可用），他们的 AI 也不用它。
 * 已注销的账户不算。本人总在名单里，所以「多于一人」就是有别人。
 */
import { mergeMembers } from './mergeMembers.js'

/** 广播名：成员名单可能变了（加人、移人、案件库那边的名单版本变了）。载荷 { projectId }。 */
export const PROJECT_MEMBERS_CHANGED = 'awd:project-members-changed'

const isClient = (m) => String((m && m.role) || '').toUpperCase().startsWith('CLIENT')

export function hasOtherMembers(local, cloud) {
  const people = mergeMembers(local, cloud).filter((m) => m && !m.deleted && !isClient(m))
  return people.length > 1
}

/**
 * 现读一次。api 传入 { getProjectMembers, checkCloud, getCloudMembers }。
 * 本机名单读不到时按没有别人算（不显示提示）；案件库读不到时只用本机名单。
 */
export async function readProjectSharing(projectId, api) {
  if (projectId == null || projectId === '') return false
  let local
  try {
    const res = await api.getProjectMembers(projectId)
    local = Array.isArray(res && res.data) ? res.data : null
  } catch (e) {
    local = null
  }
  if (!local) return false
  let cloud = []
  try {
    const state = await api.checkCloud(projectId)
    if (state && state.data && state.data.linked) {
      const res = await api.getCloudMembers(projectId)
      cloud = (res && res.data && res.data.members) || []
    }
  } catch (e) {
    cloud = []
  }
  return hasOtherMembers(local, cloud)
}
