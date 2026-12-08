// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { isContactIdentifier, isPlaceholderAuthor } from './editorAuthor.js'
// 头像占位符首字母：ASCII 字母统一转大写；中文等非 ASCII 文本取第一个字符原样
// （中文没有大小写概念，转 toUpperCase 是空操作，写出来只是为了显式说明两种口径）。
export function getInitial(name) {
  if (!name) return ''
  const first = String(name).charAt(0)
  return /[a-zA-Z]/.test(first) ? first.toUpperCase() : first
}

/**
 * 头像占位：只取真名的首字。邮箱、手机号（含打码的 138****8000）和免登占位名（本机用户 / Local user）
 * 都不是名字，返回空串，由调用方画中性人像图标——以前一律回落成 'U' 或手机号的 '1'（item 6）。
 */
export function avatarInitial(name) {
  const v = String(name == null ? '' : name).trim()
  if (!v || isContactIdentifier(v) || isPlaceholderAuthor(v)) return ''
  return getInitial(v)
}
