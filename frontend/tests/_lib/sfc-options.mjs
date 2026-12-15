// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Load a Vue SFC's options object in node with every import replaced by a stub (missing stubs are undefined).
// Builds a minimal vm: data() fields, methods bound to it, $t returning the key. No Vue runtime involved.
import { readFileSync } from 'node:fs'

export function loadSfcOptions(fileUrl, stubs = {}) {
  const source = readFileSync(fileUrl, 'utf8')
  const script = source.slice(source.indexOf('<script>') + '<script>'.length, source.indexOf('</script>'))
  const names = []
  const body = script.replace(/^import\s+([\s\S]*?)\s+from\s+'[^']*'\s*$/gm, (_, clause) => {
    const named = clause.match(/\{([\s\S]*)\}/)
    if (named) for (const part of named[1].split(',')) { const n = part.trim().split(/\s+as\s+/).pop(); if (n) names.push(n) }
    const def = clause.replace(/\{[\s\S]*\}/, '').replace(/,/g, '').trim()
    if (def) names.push(def)
    return ''
  }).replace(/export default \{/, 'return {').replace(/^export (function|const|let) /gm, '$1 ')
  return new Function(...names, body)(...names.map((n) => stubs[n]))
}

export function makeVm(options, extra = {}) {
  const vm = { $t: (k) => k, ...extra }
  Object.assign(vm, options.data.call(vm))
  for (const [name, fn] of Object.entries(options.methods || {})) vm[name] = fn.bind(vm)
  return vm
}
