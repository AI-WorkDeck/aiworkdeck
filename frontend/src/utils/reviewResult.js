// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「审合同并修订」结果卡（dev-board#2460 方案 B 流程一第 3–4 步）的纯逻辑：
// 从最终汇报里取出「需要你定」各项、数改动、拼「采纳建议」与「先问客户」的文字、导出文件名。

const BAR = '｜'
const LEAD_NOW = /^(?:现在(?:的写法)?|現在(?:的寫法)?|now|currently)\s*[:：]?\s*/i
const LEAD_SUGGEST = /^(?:建议(?:改为|改成)?|建議(?:改為|改成)?|suggest(?:ed|ion)?|change to)\s*[:：]?\s*/i
const BULLET = /^\s*(?:[-*•·]|\d+[.、)）])\s*/

/** 一行是不是「条款｜现在｜建议｜理由」。 */
function itemOf(line) {
  const body = line.replace(BULLET, '').trim()
  const parts = body.split(BAR).map(s => s.trim().replace(/^\*\*|\*\*$/g, '').trim())
  if (parts.length !== 4 || parts.some(p => !p)) return null
  const [clause, now, suggest, reason] = parts
  // 卡片上已经有「现在」「建议」两个字，模型自己再写一遍就去掉（「建议建议改为…」）
  return { clause, now: now.replace(LEAD_NOW, '') || now, suggest: suggest.replace(LEAD_SUGGEST, '') || suggest, reason }
}

/**
 * 从最终汇报里找「需要你定」。返回 { items, text }：items 各项；text 是去掉这些行（以及紧挨在前面的小标题）
 * 之后的汇报——结果卡已经逐项列出，回答里不再重复一遍。找不到就 items 为空、text 原样。
 */
export function parseDecisions(answer) {
  const lines = String(answer || '').split('\n')
  const items = []
  const drop = new Set()
  lines.forEach((line, i) => {
    const item = itemOf(line)
    if (!item) return
    items.push(item)
    drop.add(i)
  })
  if (!items.length) return { items, text: String(answer || '') }
  const first = Math.min(...drop)
  for (let i = first - 1; i >= 0; i--) {
    const l = lines[i].trim()
    if (!l) continue
    // 紧挨着的小标题（「需要你定（仅建议，均未改文档）」「### Needs your decision」）
    if (l.length <= 40 && !l.includes(BAR)) drop.add(i)
    break
  }
  const text = lines.filter((_, i) => !drop.has(i)).join('\n').replace(/\n{3,}/g, '\n\n').trim()
  return { items, text }
}

const EDIT_TOOL = /^\s*(doc_replace_at_anchor|doc_modify_paragraph|doc_find_replace|doc_replace_selection|doc_insert_at_cursor|doc_insert_under_heading|doc_delete_selection|doc_table_set_cell)\s*\(/

/** 这一轮成功的改字操作数（不含批注、格式）。 */
export function countEdits(processes = []) {
  let n = 0
  for (const process of processes || []) for (const item of process.items || []) {
    if (item.type === 'tool' && item.status === 'success' && EDIT_TOOL.test(item.code || '')) n++
  }
  return n
}

export function formatDuration(t, ms) {
  const total = Math.max(1, Math.round((Number(ms) || 0) / 1000))
  const m = Math.floor(total / 60)
  const s = total % 60
  return m > 0 ? t('chat.reviewDurationMin', { m, s }) : t('chat.reviewDurationSec', { s })
}

/** 「采纳建议」发给模型的话：只改这一条。 */
export function adoptPrompt(t, item, output) {
  return t('chat.reviewAdoptPrompt', { output, clause: item.clause, now: item.now, suggest: item.suggest, reason: item.reason })
}

/** 「复制这 N 项，先问客户」：给客户看的纯文本。 */
export function clientText(t, items) {
  const lines = items.map((it, i) => `${i + 1}. ${it.clause}\n   ${t('chat.reviewDecisionNow')}：${it.now}\n   ${t('chat.reviewDecisionSuggest')}：${it.suggest}\n   ${it.reason}`)
  return `${t('chat.reviewClientIntro', { count: items.length })}\n\n${lines.join('\n\n')}`
}

/** 对外稿文件名：修订稿沿用我方修订稿的名字；清洁稿 = 去掉「-我方修订vN」再加「-清洁稿」。 */
export function exportNames(copyName, cleanSuffix) {
  const name = String(copyName || '')
  const dot = name.lastIndexOf('.')
  const stem = dot > 0 ? name.slice(0, dot) : name
  const ext = dot > 0 ? name.slice(dot) : '.docx'
  const base = stem.replace(/[-_\s]*(?:我方修订|our-redline-?)v\d+$/i, '') || stem
  return { redline: `${stem}${ext}`, clean: `${base}-${cleanSuffix}${ext}` }
}
