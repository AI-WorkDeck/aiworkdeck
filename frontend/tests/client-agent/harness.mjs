// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Evaluates a component's <script> with its imports replaced by the given stubs (same approach as tests/dd-workflow).
import { readFileSync } from 'node:fs'
import { createI18n } from 'vue-i18n'
import { personalName } from '../../src/utils/editorAuthor.js'

export async function messages(locale) {
  return (await import(`../../src/locales/${locale}/clientAgent.js`)).default
}

export async function translator(locale = 'zh-CN') {
  const ddZh = (await import('../../src/locales/zh-CN/ddWorkflow.js')).default
  return createI18n({ legacy: true, locale, messages: { [locale]: { clientAgent: await messages(locale), ddWorkflow: ddZh } } }).global.t
}

export function source(rel) { return readFileSync(new URL(`../../src/${rel}`, import.meta.url), 'utf8') }

export function options(rel, stubs) {
  const text = source(rel)
  const body = text.slice(text.indexOf('<script>') + 8, text.indexOf('</script>')).replace(/^import [\s\S]*?from .*$/gm, '').replace('export default', 'return')
  const all = { personalName, ...stubs }
  return new Function(...Object.keys(all), body)(...Object.values(all))
}

export function instance(opts, extra = {}) {
  const vm = { ...opts.data(), $refs: {}, $nextTick: fn => fn && fn(), $emit: () => {}, ...extra }
  for (const [key, fn] of Object.entries(opts.methods)) vm[key] = fn.bind(vm)
  for (const [key, fn] of Object.entries(opts.computed || {})) Object.defineProperty(vm, key, { get: fn.bind(vm) })
  return vm
}
