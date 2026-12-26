// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 留不下修订痕迹的改动，先问律师（dev-board#2839）。
 *
 * 两个家族的执行器在**落笔之前**调 requireUntracked：律师没同意过就抛 UntrackedError，
 * 一个字都不写。hostBridge 把它变成 {ok:false, untracked:reason}，chatSession 据此在窗格里提问。
 * 命令当场回掉、不挂着等律师——后端对一条命令只等 30 秒，超时后再落笔就是改两遍。
 *
 * 回答按「文档 + 原因」记在内存里，不落盘：窗格重开、另一份文档都要重新问。
 *
 * reason：
 *   version  这个版本的 Word 没有修订接口（批注也同属 WordApi 1.4，一样没有）
 *   document 这份文档开不了修订（WPS 受限文档等）
 *   step     文档能留修订，但这一步宿主从不记（表格删行删列、页面设置）
 */
const choices = new Map()
let activeKey = ''

const keyOf = (docKey, reason) => `${docKey}|${reason}`

/** hostBridge 每次执行命令前告诉这里当前是哪份文档 */
export function setActiveDocument(docKey) { activeKey = docKey || '' }

/** @param {'direct'|'comments'} choice 认不出文档身份（空键）时不记，下次照样问 */
export function setTrackingChoice(docKey, reason, choice) {
  if (docKey) choices.set(keyOf(docKey, reason), choice)
}

/** 新对话 = 收回这份文档的回答，下次要改时重新问（改主意的出口） */
export function clearTrackingChoices(docKey) {
  for (const reason of ['version', 'document', 'step']) choices.delete(keyOf(docKey, reason))
}

/** 'direct' | 'comments' | ''（没问过） */
export function trackingChoice(reason, docKey = activeKey) {
  if (!docKey) return ''
  const own = choices.get(keyOf(docKey, reason))
  if (own || reason !== 'step') return own || ''
  // 整份文档都答过了，单独一步不再问
  return choices.get(keyOf(docKey, 'version')) || choices.get(keyOf(docKey, 'document')) || ''
}

// 下面几句只给模型看（窗格不显示），用英文；模型按对话语言回答律师。
const NOT_CHANGED_ASKING = 'NOT CHANGED: this edit cannot be recorded as a tracked change, so nothing was written. '
  + 'The task pane is asking the lawyer now whether to edit directly. Stop here: call no more tools, do not ask the same '
  + 'question yourself, do not say that anything was changed, and end with one short sentence. '
  + 'The lawyer\'s answer arrives as the next message.'
const CHANGED_MIND = ' If the lawyer now asks for direct edits, tell them to start a new chat; the pane will then ask again.'
const NOT_CHANGED_COMMENTS = 'NOT CHANGED: this edit cannot be recorded as a tracked change, and the lawyer chose not to '
  + 'edit this document directly. Put the proposed wording into a comment at the place (office_add_comment); if that fails, '
  + 'write it in your answer. Do not say that the text was changed.' + CHANGED_MIND
const UNTRACKED_NOTE = 'Written WITHOUT a tracked change. Say so in your closing summary and never call it tracked.'
const COMMENTED_NOTE = 'The lawyer chose not to edit this document directly. The proposed wording was put into a comment; '
  + 'the text itself is unchanged. Say so, and do not repeat this edit.' + CHANGED_MIND

export class UntrackedError extends Error {
  constructor(reason) {
    super(NOT_CHANGED_ASKING)
    this.untracked = reason
  }
}

/** 留不下痕迹的写入在落笔前必须过这一关 */
export function requireUntracked(reason) {
  if (trackingChoice(reason) !== 'direct') throw new UntrackedError(reason)
}

/** 一处都没写（没命中，或新旧文字相同）：既不能说「已修订」，也不能说「没留痕迹」 */
export function wroteNothing(data) {
  return !!data && (data.replaced === 0 || (data.edits === 0 && !data.fallbacks))
}

export function untrackedResult(data) {
  if (wroteNothing(data)) return { ...data, tracked: false }
  return { ...data, tracked: false, trackingNote: UNTRACKED_NOTE }
}

/** 律师选了不直接改：文字类改动变成原处的批注，其余命令如实回绝。run 是当前家族的执行器。 */
export async function commentInstead(run, places) {
  const failed = []
  let commented = 0
  for (const p of places) {
    const r = await run('add_comment', { anchorText: p.anchorText, comment: p.comment })
    if (r.ok) commented++
    else failed.push({ index: p.index, searchText: p.anchorText, error: r.error })
  }
  if (!commented) {
    return { ok: false, untracked: 'comments', error: NOT_CHANGED_COMMENTS + (failed.length ? ` (${failed[0].error})` : '') }
  }
  return { ok: true, data: { textChanged: false, commented, failed, note: COMMENTED_NOTE } }
}
