// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Compiles the texts of a bundled plugin panel for vite.business-plugins.config.js. A literal with a brand token becomes
// $b("..."), which the plugin SDK fills in when the text is shown. Only our own words go through it: what a user typed
// ({title} and the like) is put in afterwards and stays as written.
import { baseCompile } from '@intlify/message-compiler'

export const PRELUDE = 'const $b = (text) => window.awd.brandText(text)\n'

// A key or value written into generated code: the characters that can end a script or a line are escaped as \uXXXX.
const codeString = (value) => String(JSON.stringify(value)).replace(/[<>/\u2028\u2029]/g, (c) => `\\u${c.charCodeAt(0).toString(16).padStart(4, '0')}`)

export function compileMessage(value) {
  if (typeof value === 'string') {
    const { code } = baseCompile(value, { mode: 'normal' })
    return `(${code.replace(/"(?:[^"\\]|\\.)*"/g, (literal) => (literal.includes('[[') ? `$b(${literal})` : literal))})`
  }
  if (Array.isArray(value)) return `[${value.map(compileMessage).join(',')}]`
  if (value && typeof value === 'object') return `{${Object.entries(value).map(([key, child]) => `${codeString(key)}:${compileMessage(child)}`).join(',')}}`
  return codeString(value)
}
