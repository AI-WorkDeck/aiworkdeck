// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 首次引导（dev-board#2007）的纯函数：把后端 /api/vault/onboarding/* 的结果变成界面要显示的东西。
// 零依赖（不 import Vue / uni / '@/'），node --test 可直接导入。

/** 有任务就跟着任务走：进行中/暂停 → 进度；完成 → 成果展示；没有任务 → 先问「已有知识库吗」。 */
export function onboardingStage(job) {
  if (!job) return 'ask'
  return job.status === 'done' ? 'reveal' : 'progress'
}

const SYMBOLS = { CNY: '¥', USD: '$' }

/** AI 费用估算：站点币种、向上取整到分，不足 0.01 写「不到 ¥0.01」，本地模型写「不计费」，用户自己的 AI 账户不给金额（价格由那家定），单价未知（amount 为 null）说暂时无法估算。 */
export function costText(estimate, t) {
  if (!estimate) return ''
  if (estimate.channel === 'local') return t('vault.obCostFree')
  if (estimate.channel === 'own') return t('vault.obCostOwn')
  if (estimate.amount == null) return t('vault.obCostUnknown')
  const symbol = SYMBOLS[estimate.currency] || '$'
  const amount = Number(estimate.amount || 0)
  const cents = Math.ceil(amount * 100 - 1e-9)
  if (amount < 0.01) return t('vault.obCostUnder', { amount: `${symbol}0.01` })
  return t('vault.obCostAbout', { amount: `${symbol}${(cents / 100).toFixed(2)}` })
}

/** 笔记写到哪里：团队的要说清全体成员都看得到。 */
export function placeText(place, t) {
  if (!place) return ''
  return place.team ? t('vault.obPlaceTeam', { name: place.name || '' }) : t('vault.obPlacePersonal')
}

/** 目的地变了、或更早版本留下的任务没有记下目的地：继续前要问的话。 */
export function askDestination(job, t) {
  const to = placeText(job.current, t)
  return job.destination ? t('vault.obAskOther', { from: placeText(job.destination, t), to }) : t('vault.obAskUnknown', { to })
}

const KIND_ORDER = [['word', 'vault.obKindWord'], ['pdf', 'vault.obKindPdf'], ['text', 'vault.obKindText']]

export function kindRows(kinds) {
  const k = kinds || {}
  return KIND_ORDER.filter(([kind]) => k[kind] > 0).map(([kind, key]) => ({ kind, key, count: k[kind] }))
}

const REASONS = {
  unsupported: 'vault.obReasonUnsupported',
  too_large: 'vault.obReasonTooLarge',
  limit: 'vault.obReasonLimit',
  protected: 'vault.obReasonProtected',
  no_text: 'vault.obReasonNoText',
  read_failed: 'vault.obReasonReadFailed',
  ai_failed: 'vault.obReasonAiFailed',
  write_failed: 'vault.obReasonWriteFailed',
}

export function skipReasonKey(reason) {
  return REASONS[reason] || 'vault.obReasonOther'
}

/** 浏览时就排除的（格式、大小、上限、受保护）不算进要整理的份数。 */
const SCAN_SKIPS = new Set(['unsupported', 'too_large', 'limit', 'protected'])

const PHASES = {
  reading: 'vault.obPhaseReading',
  organising: 'vault.obPhaseOrganising',
  writing: 'vault.obPhaseWriting',
  done: 'vault.obPhaseWriting',
}

export function progressOf(job) {
  const items = (job && job.items) || []
  const counted = items.filter((i) => !(i.state === 'skipped' && SCAN_SKIPS.has(i.reason)))
  const total = counted.length || (job && job.total) || 0
  let done
  if (job && (job.phase === 'writing' || job.phase === 'done')) {
    done = counted.filter((i) => i.state === 'written' || i.state === 'skipped' || i.state === 'failed').length
  } else {
    done = counted.filter((i) => i.state !== 'pending').length
  }
  const pending = counted.find((i) => i.state === 'pending')
  return {
    done,
    total,
    percent: total ? Math.round((done / total) * 100) : 0,
    current: pending ? pending.name : '',
    phaseKey: PHASES[(job && job.phase) || 'reading'] || PHASES.reading,
  }
}

export function revealStats(job) {
  return {
    notes: (job && job.written) || 0,
    topics: ((job && job.folders) || []).length,
    links: (job && job.links) || 0,
  }
}

export function failedItems(job) {
  return ((job && job.items) || [])
    .filter((i) => i.state === 'skipped' || i.state === 'failed')
    .map((i) => ({ ...i, reasonKey: skipReasonKey(i.reason) }))
}

/** 「问 AI」那一步的示范问题：点名知识库里的一篇笔记，AI 会自己去查团队知识库（#1998）。 */
export function askAiPrompt(notePath, t) {
  const name = String(notePath || '').split('/').pop().replace(/\.md$/i, '')
  return name ? t('vault.obAskPrompt', { title: name }) : t('vault.obAskPromptGeneric')
}
