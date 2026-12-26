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
 *   resolve  接受 / 拒绝修订：做完痕迹就没有了；律师这句话里自己说了要接受或拒绝的，不问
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
  for (const reason of ['version', 'document', 'step', 'resolve']) choices.delete(keyOf(docKey, reason))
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

const NOT_RESOLVED_ASKING = 'NOT DONE: no tracked change was accepted or rejected, because that removes the marks and the lawyer '
  + 'did not ask for it in the last message. The task pane is asking the lawyer now. Stop here: call no more tools, do not ask the '
  + 'same question yourself, and end with one short sentence. The lawyer\'s answer arrives as the next message.'
const NOT_RESOLVED = 'NOT DONE: the lawyer chose to leave the tracked changes as they are. Do not accept or reject any; go on without it.'

const RESOLVE_VERBS = {
  accept_revision: /接受|(?:去掉|去除|清除|清理|消除)[^，。]{0,6}(?:修[订訂]|痕[迹跡])|\baccept\b/i,
  reject_revision: /拒[绝絕]|\breject\b/i
}
/** 说的是修订本身，或「全部接受」这样光说动作的短句；「我方不能接受这一条」不算 */
const ABOUT_REVISIONS = /修[订訂]|痕[迹跡]|\b(?:changes?|revisions?|edits?|redlines?|mark-?ups?)\b/i
const BARE_ORDER = /^\s*(?:请|請|please\s+)?(?:(?:全部|都|一[并併]|all\s+)?(?:接受|拒[绝絕])(?:全部|所有|吧|它们|它們)?|(?:accept|reject)(?:\s+(?:all|them|it))*(?:\s+please)?)\s*[。.！!]?\s*$/i
/** 否定、发问、条件、合同语气：拿不准就问 */
const NOT_AN_ORDER = /不|别|別|勿|未|没|沒|吗|嗎|是否|哪|如果|若|应|應|[甲乙]方|[?？]|\b(?:not|never|no|without|cannot|whether|if|unless|before|which|should|shall)\b|n['’]t\b/i

/** 律师最后一句话是不是自己要求了这一步（中英文；其余语言一律先问） */
export function asksToResolve(command, text) {
  const verb = RESOLVE_VERBS[command]
  const clauses = String(text || '').match(/[^，,。；;！!？?\n.]+[，,。；;！!？?\n.]?/g) || []
  return clauses.some((c) => verb.test(c) && !NOT_AN_ORDER.test(c) && (ABOUT_REVISIONS.test(c) || BARE_ORDER.test(c)))
}

/** 接受 / 拒绝修订之前的一关：放行回 null，否则回给模型的结果（什么都没动） */
export function resolveRefusal(command, lawyerText) {
  if (!RESOLVE_VERBS[command] || asksToResolve(command, lawyerText)) return null
  const choice = trackingChoice('resolve')
  if (choice === 'direct') return null
  return choice ? { ok: false, untracked: 'comments', error: NOT_RESOLVED + CHANGED_MIND_RESOLVE }
    : { ok: false, untracked: 'resolve', error: NOT_RESOLVED_ASKING }
}
const CHANGED_MIND_RESOLVE = ' If the lawyer later says to accept or reject the tracked changes, it will run.'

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
