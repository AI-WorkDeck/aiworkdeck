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
// 案件库那份带着给客户用的 AI 助手时（dev-board#3020）：移除会连客户的提问和已发布的笔记一起删，确认框写明；
// 不移除而助手还开着时，客户仍可继续提问，删本机前再问一次要不要先停用。
// 在服务器自己的网页上删，删的就是案件库那一份：助手直接向这台服务器问，有就写明一起删。
// 案卷里有录音转写时（不论连没连案件库）也写明：转写稿只在库里，留着本地文件夹也留不住没导出的；腾讯会议同步来的逐字稿也算。
// 数据保护评估插件给这个案卷存的材料也一起删，有就写明；读不到时说「如果有」。能移除案件库那份时，那里的也问一次：老版本案件库没有这个接口，算读不到。
// 删完实际会留下的（费用记录）用一句话说明，两种网页都有。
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

/** 案件库名单里的受邀客户人数；名单读不到时为 null。 */
export function clientCount(members) {
  if (!Array.isArray(members)) return null
  return members.filter((m) => m && isClientRole(m.role)).length
}

/** 勾选项的文案与默认值：只有客户时默认勾上；有同事或名单不明时默认不勾。 */
export function libraryOption(colleagues, t) {
  if (colleagues === 0) return { label: t('projects.deleteAlsoFromLibraryClients'), checked: true }
  if (colleagues > 0) return { label: t('projects.deleteAlsoFromLibraryColleagues', { count: colleagues }), checked: false }
  return { label: t('projects.deleteAlsoFromLibrary'), checked: false }
}

/** 没勾选「同时从团队案件库移除」时显示在选项下方的提示；确知有客户、名单/角色不明、确知无客户分别措辞。 */
export function libraryUncheckedHint(clients, t) {
  if (clients === 0) return t('projects.deleteUncheckedKeepLibraryNoClients')
  if (typeof clients === 'number' && clients > 0) return t('projects.deleteUncheckedKeepLibraryClients')
  return t('projects.deleteUncheckedKeepLibraryUnknown')
}

/** 案件库那份的 AI 助手：'none' | 'open' | 'off' | 'unknown'（读不到），mine = 看的人就是发布人（付费人）。 */
export async function assistantState(projectId, getAssistant) {
  try {
    const { remote, remoteError } = (await getAssistant(projectId)) || {}
    if (!remote || remoteError) return { state: 'unknown', mine: false }
    if (!remote.exists) return { state: 'none', mine: false }
    return { state: remote.status === 'ACTIVE' ? 'open' : 'off', mine: remote.publishedByMe === true }
  } catch (e) {
    return { state: 'unknown', mine: false }
  }
}

/** 删的这份案卷在本服务器上有没有助手；电脑上没有这个接口（404），当作没有。 */
async function serverAssistantState(projectId, getServerAssistant) {
  try {
    const agent = getServerAssistant && await getServerAssistant(projectId)
    return agent && agent.exists ? 'here' : 'none'
  } catch (e) {
    return e && e.status === 404 ? 'none' : 'unknown'
  }
}

/**
 * 弹删除确认框。deps：{ getStatus(id), check(id)（在线复核，取回 myRole）, getMembers(id)（案件库名单）,
 * getAssistant(id)（案件库那份的 AI 助手，clientAgentProject）, getServerAssistant(id)（本服务器上的助手，serverClientAgent）, getProject(id)（案卷是不是用户自己选的文件夹，删案卷不动它；有录音时才问）, getMeetings(id)（本案卷的录音，getMeetingRecordings，回 { meetings }）, getAlsoDeleted(id)（会一起删的评估材料和腾讯会议逐字稿，getProjectAlsoDeleted，回 { data: { assessments, transcripts } }）, getLibraryAlsoDeleted(id)（案件库那份的评估材料，回 { data: { assessments } }）, dialog(opts) → Promise<{ confirm, option? }>, t(key, params) }。getStatus / check / getMembers 都回 { data }。
 * 本机状态里的角色是内存缓存，软件重启后要等一次在线复核才有，所以连着案件库又没有角色时先 check 一次。
 * 返回 { confirm, removeFromLibrary }，助手还开着时另带 assistantOpen: true。读不到状态时按「不连案件库」处理（照原来的确认框）。
 */
export async function confirmProjectDelete(projectId, { getStatus, check, getMembers, getAssistant, getServerAssistant, getMeetings, getAlsoDeleted, getLibraryAlsoDeleted, getProject, dialog, t }) {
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
  const inLibrary = !!(status && status.linked && !status.removed)
  const [assistant, here, members, recordings, also, libraryKey] = await Promise.all([
    getAssistant && inLibrary ? assistantState(projectId, getAssistant) : { state: 'none', mine: false },
    inLibrary ? 'none' : serverAssistantState(projectId, getServerAssistant),
    offer ? readMembers(projectId, getMembers) : null,
    hasRecordings(projectId, getMeetings),
    getAlsoDeleted ? alsoDeleted(projectId, getAlsoDeleted) : { assessments: 'none', transcripts: false },
    offer && getLibraryAlsoDeleted ? libraryAssessmentsKey(projectId, getLibraryAlsoDeleted) : '',
  ])
  if (recordings || also.transcripts) opts.content += '\n' + t(await hasOwnFolder(projectId, getProject) ? 'projects.deleteRecordingsAlso' : 'projects.deleteRecordingsHere')
  // 本机有就说一次「也会一起删除」，盖住两边；否则两边各说各的，「如果有」只说一遍。
  const assessmentKeys = also.assessments === 'some' ? ['projects.deleteAssessmentsAlso'] : [also.assessments === 'none' ? '' : 'projects.deleteAssessmentsMaybe', libraryKey]
  for (const key of new Set(assessmentKeys.filter(Boolean))) opts.content += '\n' + t(key)
  if (here !== 'none') opts.content += '\n' + t(here === 'here' ? 'projects.deleteAssistantHere' : 'projects.deleteAssistantHereMaybe')
  if (offer) {
    opts.content += '\n' + t('projects.deleteChatsAlso')
    if (assistant.state === 'unknown') opts.content += '\n' + t('projects.deleteAssistantMaybe')
    else if (assistant.state !== 'none') opts.content += '\n' + t('projects.deleteAssistantAlso')
    const option = libraryOption(colleagueCount(members), t)
    opts.optionLabel = option.label
    opts.optionChecked = option.checked
    opts.optionUncheckedHint = libraryUncheckedHint(status.myRole ? clientCount(members) : null, t)
  } else if (inLibrary) {
    opts.content += '\n' + t('projects.deleteLocalOnlyKeepsLibrary')
  }
  opts.content += '\n' + t('projects.deleteKeeps')
  const r = await dialog(opts)
  const confirm = !!(r && r.confirm)
  const result = { confirm, removeFromLibrary: confirm && offer && r.option === true }
  if (assistant.state === 'open' && (offer || assistant.mine)) result.assistantOpen = true
  return result
}

async function readMembers(projectId, getMembers) {
  try {
    const res = getMembers ? await getMembers(projectId) : null
    return (res && res.data && res.data.members) || null
  } catch (e) {
    return null
  }
}

/** 读不到就当没有：不为一句提醒拦住删除。 */
async function hasRecordings(projectId, getMeetings) {
  try {
    const { meetings } = (getMeetings && await getMeetings(projectId)) || {}
    return Array.isArray(meetings) && meetings.length > 0
  } catch (e) {
    return false
  }
}

/** 这个案卷的评估材料（'some' | 'none' | 'unknown' 读不到）和有没有腾讯会议逐字稿（读不到当没有，同 hasRecordings）。 */
async function alsoDeleted(projectId, getAlsoDeleted) {
  try {
    const { assessments, transcripts } = (await getAlsoDeleted(projectId)).data
    return { assessments: typeof assessments !== 'boolean' ? 'unknown' : assessments ? 'some' : 'none', transcripts: transcripts === true }
  } catch (e) {
    return { assessments: 'unknown', transcripts: false }
  }
}

/** 移除案件库那份时，关于那里的评估材料要说的那句（文案键）；没有就是空串。 */
export async function libraryAssessmentsKey(projectId, getLibraryAlsoDeleted) {
  const state = (await alsoDeleted(projectId, getLibraryAlsoDeleted)).assessments
  if (state === 'none') return ''
  return state === 'some' ? 'projects.deleteAssessmentsInLibrary' : 'projects.deleteAssessmentsMaybe'
}

/** 读不到就不提文件夹。 */
async function hasOwnFolder(projectId, getProject) {
  try {
    const project = getProject && await getProject(projectId)
    return !!(project && project.localRoot)
  } catch (e) {
    return false
  }
}

const reasonText = (e, reasonOf) => String(reasonOf(e) || '').replace(/[。．.!！\s]+$/u, '')

/**
 * 先移除案件库那份，再做本机删除。移除失败时弹选项表（原因写在标题里）：「重试」/「仅删除本机」；
 * 取消（含 Esc、点遮罩）什么都不删，返回 false。案件库那份留着而助手还开着（assistantOpen）时，删本机前再问一次：
 * 「停用再删」/「不停用」；停用失败说明原因，可再选。
 * deps：{ removeFromCaseLibrary, deleteLocal, sheet, t, reasonOf, assistantOpen, turnOffAssistant }。
 */
export async function deleteProjectWithLibrary(projectId, removeFromLibrary, { removeFromCaseLibrary, deleteLocal, sheet, t, reasonOf, assistantOpen, turnOffAssistant }) {
  let kept = !removeFromLibrary
  while (removeFromLibrary) {
    try {
      await removeFromCaseLibrary(projectId)
      break
    } catch (e) {
      const r = await sheet({
        title: t('projects.libraryRemoveFailed', { reason: reasonText(e, reasonOf) }),
        itemList: [t('projects.libraryRemoveRetry'), t('projects.libraryDeleteLocalOnly')],
      })
      const choice = r && r.tapIndex
      if (choice === 1) { kept = true; break }
      if (choice !== 0) return false
    }
  }
  let title = t('projects.assistantStillOpen')
  while (kept && assistantOpen) {
    const r = await sheet({ title, itemList: [t('projects.assistantOffAndDelete'), t('projects.assistantKeepOpen')] })
    const choice = r && r.tapIndex
    if (choice === 1) break
    if (choice !== 0) return false
    try {
      await turnOffAssistant(projectId)
      break
    } catch (e) {
      title = t('projects.assistantOffFailed', { reason: reasonText(e, reasonOf) })
    }
  }
  return deleteLocal(projectId)
}

/**
 * 删案卷。案卷已删、但插件为它存的文件当时没清掉时（dev-board#3032，后端稍后自动再清），先告诉用户，点了「知道了」再往下走。
 * deps：{ deleteProject(id), dialog, t }。
 */
export async function deleteProjectAndTell(projectId, { deleteProject, dialog, t }) {
  const res = await deleteProject(projectId)
  if (res && res.data && res.data.pluginFilesLater) {
    await dialog({ title: t('projects.deleteSuccess'), content: t('projects.deletePluginFilesLater'), showCancel: false, confirmText: t('workbench.gotIt') })
  }
  return true
}
