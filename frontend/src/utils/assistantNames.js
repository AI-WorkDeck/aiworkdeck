// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 助理的模板名与默认助理的名字跟着界面语言走（dev-board#2588）。t = 组件的 $t；词条缺失时 $t 原样返回键名，那就用后端给的字。

// 后端建默认助理时写进库里的只有这两个（AssistantTemplates.DEFAULT_NAME_*）；改过名的不在这里，原样显示
const STORED_DEFAULT_NAMES = ['我的助理', 'My assistant']

const localized = (key, fallback, t) => {
  const text = t(key)
  return text && text !== key ? text : fallback
}

export const templateName = (template, t) => localized('assistants.templates.' + template.key, template.name, t)

/** 只给默认助理用：没改过名就显示当前语言的默认名。存的名字不动。 */
export const defaultAssistantName = (name, t) => STORED_DEFAULT_NAMES.includes(name) ? localized('assistants.defaultName', name, t) : name
