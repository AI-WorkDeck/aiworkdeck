// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/** 思考深度：哪个模型有哪几档由 GET /api/ai/models 的 efforts 说了算；空 = 自动，由后端定。 */
export const EFFORT_KEY = 'ai_reasoning_effort'

/** 当前模型能选的几档；「智能」、清单外的模型、后端没给的都没有 */
export function modelEfforts(models, modelId) {
  const hit = (models || []).find(model => model.id === modelId)
  return Array.isArray(hit?.efforts) ? hit.efforts : []
}

/** 真正带出去的那一档：选的这一档现在的模型没有，就当自动 */
export function usableEffort(efforts, picked) {
  return efforts.includes(picked) ? picked : ''
}
