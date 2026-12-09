// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 删除项目时一并处理团队案件库里的那一份（dev-board#2143）。
// 只删本机的话，案件库那份还在，客户的访问码照样能用——律师以为删了，客户还看得到。
// 所以：本机项目连着案件库、且看的人是负责人（只有负责人能删案件库那份）时，确认框多一个
// 「同时从团队案件库移除」的勾选项。默认值看案件库里还有谁（lead 2026-12-09）：
//   · 只有客户（没有别的同事）→ 默认勾上：删本机就该连带收回客户的访问；
//   · 有同事 → 默认不勾，并写明「N 位同事和客户将无法再访问」：一个人整理本机项目，不能默认把同事
//     正在办的案卷整份删掉；
//   · 名单读不到 → 默认不勾，用笼统的说法。
// 勾上就先移除案件库那份（访问码随之作废）；移除失败（如连不上）不悄悄中止，说明原因并让律师选
// 「重试」或「仅删除本机」，取消则什么都不删。
// 依赖全部注入，node 测试直接导入。

const isClientRole = (role) => typeof role === 'string' && role.startsWith('CLIENT')

/**
 * 是否给出「同时从团队案件库移除」：连着案件库、案件库那份还在、看的人是负责人。
 * 角色不知道（本机缓存是空的、又连不上案件库）时也给（默认不勾，见 libraryOption）；
 * 非负责人勾了也删不掉（案件库只让负责人删）。
 */
export function offersLibraryRemoval(status) {
  return !!(status && status.linked && !status.removed && (status.myRole === 'OWNER' || !status.myRole))
}

/** 案件库名单里除负责人以外的同事人数；名单读不到时为 null。 */
export function colleagueCount(members) {
  if (!Array.isArray(members)) return null
  return members.filter((m) => m && m.owner !== true && m.role !== 'OWNER' && !isClientRole(m.role)).length
}

/** 勾选项的文案与默认值：只有客户时默认勾上；有同事或名单不明时默认不勾。 */
export function libraryOption(colleagues, t) {
  if (colleagues === 0) return { label: t('projects.deleteAlsoFromLibraryClients'), checked: true }
  if (colleagues > 0) return { label: t('projects.deleteAlsoFromLibraryColleagues', { count: colleagues }), checked: false }
  return { label: t('projects.deleteAlsoFromLibrary'), checked: false }
}

/**
 * 弹删除确认框。deps：{ getStatus(id), check(id)（在线复核，取回 myRole）, getMembers(id)（案件库名单）,
 * dialog(opts) → Promise<{ confirm, option? }>, t(key, params) }。getStatus / check / getMembers 都回 { data }。
 * 本机状态里的角色是内存缓存，软件重启后要等一次在线复核才有，所以连着案件库又没有角色时先 check 一次。
 * 返回 { confirm, removeFromLibrary }。读不到状态时按「不连案件库」处理（照原来的确认框）。
 */
export async function confirmProjectDelete(projectId, { getStatus, check, getMembers, dialog, t }) {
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
    let members = null
    try {
      const res = getMembers ? await getMembers(projectId) : null
      members = (res && res.data && res.data.members) || null
    } catch (e) {
      members = null
    }
    const option = libraryOption(colleagueCount(members), t)
    opts.optionLabel = option.label
    opts.optionChecked = option.checked
  }
  const r = await dialog(opts)
  const confirm = !!(r && r.confirm)
  return { confirm, removeFromLibrary: confirm && offer && r.option === true }
}

/**
 * 先移除案件库那份，再做本机删除。移除失败时弹选项表（原因写在标题里）：「重试」/「仅删除本机」；
 * 取消（含 Esc、点遮罩）什么都不删，返回 false。deps：{ removeFromCaseLibrary, deleteLocal, sheet, t, reasonOf }。
 */
export async function deleteProjectWithLibrary(projectId, removeFromLibrary, { removeFromCaseLibrary, deleteLocal, sheet, t, reasonOf }) {
  while (removeFromLibrary) {
    try {
      await removeFromCaseLibrary(projectId)
      break
    } catch (e) {
      const r = await sheet({
        title: t('projects.libraryRemoveFailed', { reason: String(reasonOf(e) || '').replace(/[。．.!！\s]+$/u, '') }),
        itemList: [t('projects.libraryRemoveRetry'), t('projects.libraryDeleteLocalOnly')],
      })
      const choice = r && r.tapIndex
      if (choice === 1) break
      if (choice !== 0) return false
    }
  }
  return deleteLocal(projectId)
}
