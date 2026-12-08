// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Labels for the Word review margin cards and the hover card, from the locale files (patrol 1205-1150):
// `dictionary` is the app locale's editor dictionary (any of the 20, loaded by the editor page from
// ?applang=); missing keys fall back to zh-CN / en-US by the page's ?uilang=.
import editorZh from '../locales/zh-CN/editor.js'
import editorEn from '../locales/en-US/editor.js'

const pick = d => d ? {
  ...d.reviewBalloons,
  accept: d.review?.accept, reject: d.review?.reject, moveFrom: d.review?.moveFrom, moveTo: d.review?.moveTo,
  format: d.review?.typeFormat, paraFormat: d.review?.typeParaFormat, unknown: d.review?.unknownAuthor,
} : {}

export function reviewLabels(locale = 'zh', dictionary = null) {
  const fallback = pick(String(locale || 'zh').startsWith('zh') ? editorZh : editorEn)
  const own = pick(dictionary)
  const labels = {}
  for (const key of Object.keys(fallback)) labels[key] = (typeof own[key] === 'string' && own[key]) || fallback[key]
  return labels
}
