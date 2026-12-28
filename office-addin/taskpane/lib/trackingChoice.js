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
 *   commentsOnly 文档受保护、只许批注（protectedDoc.js，dev-board#2918）；答案是 'comments' 或 'none'
 *   step     文档能留修订，但这一步宿主从不记（表格删行删列、页面设置）
 */
const choices = new Map()
let activeKey = ''
let lawyerText = ''

const keyOf = (docKey, reason) => `${docKey}|${reason}`

/** hostBridge 每次执行命令前告诉这里：当前是哪份文档，律师最后一句话是什么 */
export function setActiveDocument(docKey, said = '') {
  activeKey = docKey || ''
  lawyerText = said || ''
}

/** @param {'direct'|'comments'|'none'} choice 认不出文档身份（空键）时不记，下次照样问 */
export function setTrackingChoice(docKey, reason, choice) {
  if (docKey) choices.set(keyOf(docKey, reason), choice)
}

/** 新对话 = 收回这份文档的回答，下次要改时重新问（改主意的出口） */
export function clearTrackingChoices(docKey) {
  for (const reason of ['version', 'document', 'step', 'resolve', 'commentsOnly']) choices.delete(keyOf(docKey, reason))
}

/** 'direct' | 'comments' | 'none' | ''（没问过） */
export function trackingChoice(reason, docKey = activeKey) {
  if (!docKey) return ''
  const own = choices.get(keyOf(docKey, reason))
  if (own || reason !== 'step') return own || ''
  // 整份文档都答过了，单独一步不再问
  return choices.get(keyOf(docKey, 'version')) || choices.get(keyOf(docKey, 'document')) || ''
}

// 下面几句只给模型看（窗格不显示），用英文；模型按对话语言回答律师。
const NOT_CHANGED_ASKING = 'NOT CHANGED: this edit cannot be recorded as a tracked change, so this step was not written. '
  + 'The task pane is asking the lawyer now whether to edit directly. Stop here: call no more tools, do not ask the same '
  + 'question yourself, do not say that this step was done, and end with one short sentence. '
  + 'The lawyer\'s answer arrives as the next message.'
const CHANGED_MIND = ' If the lawyer now asks for direct edits, tell them to start a new chat; the pane will then ask again.'
const NOT_CHANGED_COMMENTS = 'NOT CHANGED: this edit cannot be recorded as a tracked change, and the lawyer chose not to '
  + 'edit this document directly. Put the proposed wording into a comment at the place (office_add_comment); if that fails, '
  + 'write it in your answer. Do not say that this edit was made in the text.' + CHANGED_MIND
const UNTRACKED_NOTE = 'Written WITHOUT a tracked change. Say so in your closing summary and never call it tracked.'
const COMMENTED_NOTE = 'The lawyer chose not to edit this document directly. The proposed wording was put into a comment; '
  + 'this edit was not made in the text. Say so, and do not repeat this edit.' + CHANGED_MIND

const NOT_RESOLVED_ASKING = 'NOT DONE: this step did not accept or reject any tracked change, because that removes the marks and the lawyer '
  + 'did not ask for it in the last message. The task pane is asking the lawyer now. Stop here: call no more tools, do not ask the '
  + 'same question yourself, and end with one short sentence. The lawyer\'s answer arrives as the next message.'
const NOT_RESOLVED = 'NOT DONE: the lawyer chose to leave the tracked changes as they are. Do not accept or reject any; go on without it. If the lawyer later says to accept or reject the tracked changes, it will run.'

/**
 * 随律师的回答一起发给模型的一行现状（律师看不到：气泡只显示所选）。上一轮的工具回执不会带进下一轮，
 * 不写这行，模型只看到「要继续吗？——继续」，会以为窗格已经替它接受了修订，没做就说做了。
 * 只说停下的那一步：同一个请求里前面的步骤可能已经写进文档、已经接受过修订，不能说成整份文档都没动。
 */
const EARLIER = 'Earlier steps of the same request may already be in the document: look at the document before you repeat one.'
/** left：发出前从文档正文里读到的修订数；null = 读不出（dev-board#2851，不许不看就说「还在」） */
export function answerStatus(reason, choice, left = null) {
  if (reason === 'commentsOnly') {
    const stopped = 'Status: this document is protected and only allows comments at that place. The step that stopped has not been written, and the task pane does not write it itself.'
    return choice === 'comments'
      ? `${stopped} Call the same edit tool again: the task pane then puts the proposed wording into a comment at the place. ${EARLIER} Only say that a comment was written after a tool has reported success.`
      : `${stopped} The lawyer chose to leave it as it is: do not edit it and do not write comments, put the proposed wording in your answer. ${EARLIER}`
  }
  if (reason !== 'resolve') return `Status: the step that stopped has not been written, and the task pane does not write it itself. ${EARLIER} Only say that this step was done after a tool has reported success.`
  return choice === 'direct'
    ? `Status: the accept or reject step that stopped has not been done, and the task pane does not do it itself. Call the accept or reject tool again now, then go on with the rest of the request. ${EARLIER} Only say that it was done after the tool has reported success.`
    : `Status: the accept or reject step that stopped was not done. ${leftStatus(left)} ${EARLIER}`
}
const ELSEWHERE = 'This does not cover headers, footers, footnotes, endnotes, or text boxes. They were not checked: unless a tool receipt shows it, say nothing about tracked changes there.'
function leftStatus(left) {
  if (left === null) return `The task pane could not read how many tracked changes are in the main text. Leave any that are there as they are, and go on with the rest of the request. Do not say whether tracked changes remain in the main text unless a tool has shown it. ${ELSEWHERE}`
  if (left === 0) return `Before continuing, the task pane found no tracked changes in the main text. This was so at that time, not after later edits. So do not say that the marks of earlier edits to the main text can still be accepted or rejected. Continue with the rest of the request, and describe any later edits using their tool receipts. After a tracked edit, do not say that the document has no tracked changes. Do not give a current total unless a later count confirms it. ${ELSEWHERE}`
  const some = left === 1 ? '1 tracked change' : `${left} tracked changes`
  return `Before continuing, the task pane counted ${some} in the main text. This is the count at that time, not a current total after later edits. Leave those changes untouched. Continue with the rest of the request, and describe any later edits using their tool receipts. Do not give a current total unless a later count confirms it. This count does not cover headers, footers, footnotes, endnotes, or text boxes.`
}
/** 随回答一起发、正文却没读出来时加的一句：以前几轮的正文不能当成现状 */
export const TEXT_UNREAD_NOTE = 'The text of the document could not be read for this message, so its current state is unknown. Read it with a tool before you rely on it, and do not take text from earlier messages as current.'

/**
 * 律师最后一句话是不是自己下了「接受 / 拒绝修订」这道命令（中英文；其余语言一律先问）。
 *
 * **整条消息必须只有命令**（外加「好的」「谢谢」这类客套），不是「话里提到接受」，也不是「有一个分句是命令」：
 * 旁边那半句会改掉意思（「对方律师来信说，接受全部修订」「接受全部修订，算了」「第三条，接受修订」）。
 * 认不出的就问——多问一次只是多点一下，认错了痕迹就没了。只许加完整的命令句式，不许改成找词。
 * 点名了某一处的（第三处、clause 3）不能放行「全部」。
 */
const ZH_LEAD = '(?:请|請|麻烦|麻煩|帮我|幫我|然后|然後|最后|最後|现在|現在|直接|再)*'
const ZH_MARKS = '(?:修[订訂]痕[迹跡]|修[订訂]|痕[迹跡])'
const ZH_ALL = '(?:全部|所有|全文|文中|文档里|文件裡|的)*'
const ZH_ONE = '(?:这些|這些|对方的?|對方的?|我方的?|第?[0-9一二三四五六七八九十、和到至-]+[处條条段个個](?:的)?)+'
const EN_LEAD = '(?:(?:please|then|now|and) )*'
const EN_MARKS = '(?:(?:tracked )?(?:changes|revisions|edits)|redlines|markups?)'
const EN_MARK = '(?:(?:tracked )?(?:changes?|revisions?|edits?)|redlines?)'
const EN_END = '(?: please)?'
const zhOrder = (verb, which) => [
  `${ZH_LEAD}${verb}${which}${ZH_MARKS}`,
  `${ZH_LEAD}[把将將]${which}${ZH_MARKS}(?:全部|都|全都|全)?${verb}(?:掉|了)?`
]
const enOrder = (verb, which, where, marks = EN_MARKS) => `${EN_LEAD}${verb} ${which}${marks}${where}${EN_END}`
const wholeClause = (forms) => new RegExp(`^(?:${forms.join('|')})$`, 'i')
const orders = (zh, en, extra = []) => ({
  all: wholeClause([
    ...zhOrder(zh, ZH_ALL), `${ZH_LEAD}(?:全部|都|全都)${zh}`, `${ZH_LEAD}${zh}(?:全部|所有)`,
    enOrder(en, '(?:(?:all|the|of) )*', '(?: in (?:the|this) (?:document|contract|file))?'),
    `${EN_LEAD}${en} (?:all|them all|all of them|everything)${EN_END}`, ...extra
  ]),
  one: wholeClause([
    ...zhOrder(zh, ZH_ONE + ZH_ALL), enOrder(en, '(?:(?:all|the|these|those|their|our|this|that|first|second|third|last) )*',
      '(?: [0-9]+)?(?: in (?:clause|section|article|paragraph) [0-9.]+)?', EN_MARK)
  ])
})
const RESOLVE_ORDERS = {
  accept_revision: orders('接受', 'accept', zhOrder('(?:去掉|去除|清除)', ZH_ALL)),
  reject_revision: orders('拒[绝絕]', 'reject')
}
const COURTESY = /^(?:好|好的|可以|行|定稿|[谢謝]{2}|ok|okay|yes|thanks|thank you)$/i

export function asksToResolve(command, text, all = true) {
  const forms = RESOLVE_ORDERS[command]
  if (!forms) return false
  const clauses = String(text || '').split(/[，,。；;！!\n]+|\.(?=\s|$)/)
    .map((part) => part.trim().replace(/吧$/, '').replace(/\s+/g, ' '))
    .filter((clause) => clause && !COURTESY.test(clause))
  return clauses.length > 0 && clauses.every((clause) => forms.all.test(clause) || (!all && forms.one.test(clause)))
}

/** 接受 / 拒绝修订之前必须过这一关；没过就抛错，什么都没动 */
export function requireResolve(command, args) {
  if (asksToResolve(command, lawyerText, !!args.all)) return
  const choice = trackingChoice('resolve')
  if (choice === 'direct') return
  throw choice ? new UntrackedError('comments', NOT_RESOLVED) : new UntrackedError('resolve', NOT_RESOLVED_ASKING)
}

export class UntrackedError extends Error {
  constructor(reason, message = NOT_CHANGED_ASKING) {
    super(message)
    this.untracked = reason
  }
}

/** 留不下痕迹的写入在落笔前必须过这一关 */
export function requireUntracked(reason) {
  if (trackingChoice(reason) !== 'direct') throw new UntrackedError(reason)
}

/** 一处都没写（没命中，或新旧文字相同）：既不能说「已修订」，也不能说「没留痕迹」 */
export function wroteNothing(data) {
  return !!data && (data.replaced === 0 || (data.edits === 0 && !data.fallbacks && data.via !== 'fullReplace'))
}

export function untrackedResult(data) {
  if (wroteNothing(data)) return { ...data, tracked: false }
  return { ...data, tracked: false, trackingNote: UNTRACKED_NOTE }
}

/** 正文不改：文字类改动变成原处的批注，其余命令如实回绝。run 是当前家族的执行器，notes 是给模型的说明。 */
export async function commentInstead(run, places, notes = { failed: NOT_CHANGED_COMMENTS, done: COMMENTED_NOTE }) {
  const failed = []
  let commented = 0
  for (const p of places) {
    const r = await run('add_comment', { anchorText: p.anchorText, comment: p.comment })
    if (r.ok) commented++
    else failed.push({ index: p.index, searchText: p.anchorText, error: r.error })
  }
  if (!commented) {
    return { ok: false, untracked: 'comments', error: notes.failed + (failed.length ? ` (${failed[0].error})` : '') }
  }
  return { ok: true, data: { textChanged: false, commented, failed, note: notes.done } }
}
