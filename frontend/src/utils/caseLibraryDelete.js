// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 删除项目时一并处理团队案件库里的那一份（dev-board#2143）。
// 只删本机的话，案件库那份还在，客户的访问码照样能用——律师以为删了，客户还看得到。
// 所以：本机项目连着案件库、且看的人是负责人（只有负责人能删案件库那份）时，确认框多一个
// 「同时从团队案件库移除」的勾选项，默认勾上。勾上就先移除案件库那份（访问码随之作废），
// 移除失败则整个删除中止，本机什么都不动——不能落到「本机删了、客户还能看」的一半状态。
// 依赖全部注入，node 测试直接导入。

/**
 * 是否给出「同时从团队案件库移除」：连着案件库、案件库那份还在、看的人是负责人。
 * 角色不知道（本机缓存是空的、又连不上案件库）时也给：宁可让负责人看到这个选项、移除失败时
 * 整个删除中止，也不能悄悄只删本机、让客户继续看得到。非负责人勾了也删不掉（案件库只让负责人删）。
 */
export function offersLibraryRemoval(status) {
  return !!(status && status.linked && !status.removed && (status.myRole === 'OWNER' || !status.myRole))
}

/**
 * 弹删除确认框。deps：{ getStatus(id), check(id)（在线复核，取回 myRole）, dialog(opts) → Promise<{ confirm, option? }>, t }。
 * getStatus / check 都回 { data }。本机状态里的角色是内存缓存，软件重启后要等一次在线复核才有，
 * 所以连着案件库又没有角色时先 check 一次。返回 { confirm, removeFromLibrary }。
 * 读不到状态时按「不连案件库」处理（照原来的确认框）。
 */
export async function confirmProjectDelete(projectId, { getStatus, check, dialog, t }) {
  let status = null
  try {
    const res = await getStatus(projectId)
    status = (res && res.data) || null
  } catch (e) {
    status = null
  }
  if (status && status.linked && !status.removed && !status.myRole && check) {
    try {
      const res = await check(projectId)
      if (res && res.data) status = { ...status, ...res.data }
    } catch (e) { /* 连不上：角色仍未知，按 offersLibraryRemoval 的规则给选项 */ }
  }
  const offer = offersLibraryRemoval(status)
  const opts = {
    title: t('projects.deleteConfirmTitle'),
    content: t('projects.deleteConfirmContent'),
    cancelText: t('projects.cancel'),
    confirmText: t('projects.confirm'),
  }
  if (offer) {
    opts.optionLabel = t('projects.deleteAlsoFromLibrary')
    opts.optionChecked = true
  }
  const r = await dialog(opts)
  const confirm = !!(r && r.confirm)
  return { confirm, removeFromLibrary: confirm && offer && r.option === true }
}

/** 先移除案件库那份（失败即抛出、不往下删），再做本机删除。 */
export async function deleteProjectWithLibrary(projectId, removeFromLibrary, { removeFromCaseLibrary, deleteLocal }) {
  if (removeFromLibrary) await removeFromCaseLibrary(projectId)
  return deleteLocal(projectId)
}
