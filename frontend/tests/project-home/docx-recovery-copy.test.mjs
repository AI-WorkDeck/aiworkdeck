// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
const stepwise = {
  'zh-CN': '逐步', 'zh-TW': '逐步', 'en-US': 'one by one', 'ar-SA': 'واحدًا تلو الآخر',
  'de-DE': 'nacheinander', 'el-GR': 'μία προς μία', 'es-ES': 'una a una', 'fr-FR': 'une par une',
  'hi-IN': 'एक-एक करके', 'id-ID': 'satu per satu', 'it-IT': 'una alla volta', 'ja-JP': '一つずつ',
  'ko-KR': '하나씩', 'ms-MY': 'satu demi satu', 'nl-NL': 'één voor één', 'pt-BR': 'uma a uma',
  'ru-RU': 'по одному', 'th-TH': 'ทีละรายการ', 'tr-TR': 'tek tek', 'vi-VN': 'từng bước',
}
for (const [locale, phrase] of Object.entries(stepwise)) test(locale + ' explains successive undo attempts', async () => {
  const { default: messages } = await import('../../src/locales/' + locale + '/editor.js')
  assert.ok(messages.invalidDocxSave.includes(phrase))
})
