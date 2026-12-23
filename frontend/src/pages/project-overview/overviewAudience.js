// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 概览给谁看（dev-board#2641）。两条要求：客户看到任务的机会不能比改版前多；
// 律师不能因为等身份确认而看到一段空白。所以能在本机立刻判断的就立刻判断，判断不了才等。
//
// 零依赖纯函数（不 import Vue / uni / '@/'），单测 tests/project-home/overview-audience.test.mjs。

/**
 * 'client' | 'lawyer' | 'unknown'，按下面的次序判断。localDesktop、remembered 与 clientView 是同步可得的，
 * ownsProject 只等项目信息，其余要等身份请求：
 *   clientView   会话缓存里的角色就是客户
 *   clientRole   接口确认过是客户（用户角色，或这份案卷的成员角色）
 *   canWrite     已确认能写这份案卷（客户永远不能）
 *   localDesktop 桌面本机：用户就是这台电脑的主人，客户不经桌面端登录进案卷
 *   ownsProject  项目信息已到，项目主人就是会话缓存里的当前用户
 *   unreadable   项目或成员名单读失败。后端正是不给客户成员名单，所以按客户处理（也盖过上次的记录）
 *   remembered   同一个用户上次在这份案卷里确认过是律师一方
 *   settled      用户、项目、成员名单都读到了，没有一条说他是客户
 */
export function overviewAudience({ clientView, clientRole, canWrite, localDesktop, ownsProject, unreadable, remembered, settled }) {
  if (clientView || clientRole) return 'client'
  if (canWrite || localDesktop || ownsProject) return 'lawyer'
  if (unreadable) return 'client'
  return remembered || settled ? 'lawyer' : 'unknown'
}

/**
 * 没开标签时中栏放什么：
 *   'overview' 概览主列（身份未知时也先挂上取数，它自己在确认之前什么都不画）
 *   'quiet'    客户的首屏：一行标题，没有任务。客户自己打开左栏「项目概览」才换成概览
 */
export function overviewCenterMode({ audience, homeOpen }) {
  return audience === 'client' && !homeOpen ? 'quiet' : 'overview'
}

// ---- 上次确认过的身份：{ who, userId, edit: { [projectId]: canEdit } } ----
// who 换了人（网页端换了登录用户）整份作废；只存编号与能不能写，不存名字。
export const OVERVIEW_ACCESS_KEY = 'awd_overview_access'
const MAX_REMEMBERED = 50

/** 读一份：{ userId, canEdit }；canEdit 为 undefined = 这份案卷没确认过。who 对不上返回 null。 */
export function recallAccess(saved, who, projectId) {
  if (!who || !saved || saved.who !== who) return null
  return { userId: saved.userId, canEdit: (saved.edit || {})[String(projectId)] }
}

/** 记一份；client=true 表示确认是客户，把这份案卷的记录抹掉。 */
export function rememberAccess(saved, { who, userId, projectId, canEdit, client }) {
  const edit = { ...(saved && saved.who === who ? saved.edit : {}) }
  delete edit[String(projectId)]
  if (!client) edit[String(projectId)] = !!canEdit
  const keep = Object.keys(edit).slice(-MAX_REMEMBERED)
  return { who, userId, edit: Object.fromEntries(keep.map((k) => [k, edit[k]])) }
}
