// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 模型在哪里处理（dev-board#2650）。`mainland` 由后端按官网名单给出；名单为空时后端不给这个字段，界面照旧不分组。
 * 有名单而某个模型没有标记，按「可能离开」算。
 */
export function hasProcessingLabels(models) {
  return (models || []).some(m => typeof m.mainland === 'boolean')
}

export function mayLeaveMainland(model, models) {
  return !!model && model.id !== 'auto' && hasProcessingLabels(models) && model.mainland !== true
}

/** 按处理地点分两组，组标题就是标记；空的一组不出。没有标记返回 null，由调用方按厂商分组。 */
export function processingGroups(models, t) {
  if (!hasProcessingLabels(models)) return null
  return [
    { key: 'stay', vendor: t('chat.modelsStayMainland'), processing: true, models: models.filter(m => m.mainland === true) },
    { key: 'leave', vendor: t('chat.modelsMayLeaveMainland'), processing: true, models: models.filter(m => m.mainland !== true) },
  ].filter(g => g.models.length)
}
