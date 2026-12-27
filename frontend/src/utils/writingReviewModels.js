// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// 自动补全的两个审读模型由后端按实际通道给出（/api/ai/config 的 writingReviewModels）。
// 面板的告知文案按它填 {reviewers}，不在前端写死：国内平台通道用的是 Qwen3.8 Max + Qwen3.8 Flash，
// 写死的「Kimi K3」曾告诉国内用户上下文交给了一个根本不用的模型（patrol 20261202-2010）。
// 配置到达前（或取不到时）列出各条通道可能用到的全部审读模型：宁可多告知，不能漏告知。

let loaded = null

export function setWritingReviewModels(names) {
  loaded = Array.isArray(names) && names.length && names.every((n) => typeof n === 'string' && n) ? [...names] : null
}

export async function loadWritingReviewModels(fetchConfig) {
  try { setWritingReviewModels((await fetchConfig())?.writingReviewModels) } catch { /* keep the site default */ }
  return loaded
}

export function writingReviewModels() {
  return loaded || ['Kimi K3', 'Grok 4.3', 'Qwen3.8 Max', 'Qwen3.8 Flash']
}

export function writingReviewersText(locale) {
  const names = writingReviewModels()
  let text
  try { text = new Intl.ListFormat(locale || 'en', { type: 'conjunction' }).format(names) } catch { return names.join(', ') }
  // Intl 的中文列表把「和」直接贴在拉丁名字上（Max和Qwen）；docs/i18n 中文规范：紧挨拉丁词或数字时空一格
  return /^zh/i.test(locale || '') ? text.replace(/([A-Za-z0-9])(?=\p{Script=Han})|(\p{Script=Han})(?=[A-Za-z0-9])/gu, '$1$2 ') : text
}
