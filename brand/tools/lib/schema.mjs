// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The part of JSON Schema 2020-12 that brand-schema.json uses. An unknown keyword is an error, so the schema
// cannot ask for a check that silently does not run.

const NOTES = new Set(['$schema', '$id', '$defs', 'title', 'description', 'default'])
const FORMATS = {
  email: /^[^\s@]+@[^\s@]+\.[^\s@]+$/,
  uuid: /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i,
}
const typeOf = (v) => (v === null ? 'null' : Array.isArray(v) ? 'array' : typeof v)
const isType = (v, t) => (t === 'integer' ? Number.isInteger(v) : typeOf(v) === t)
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)

/** Returns a list of { path, message }. skip(value) true = accept the value without checks (used for TODO). */
export function checkSchema(root, schema, value, { path = '', skip = () => false } = {}) {
  const errors = []
  const add = (p, message) => errors.push({ path: p || '(top)', message })
  const ok = (s, v, p) => { const n = errors.length; walk(s, v, p); return errors.splice(n).length === 0 }

  function walk(s, v, p) {
    if (s === true) return
    if (s === false) { add(p, 'is not allowed'); return }
    if (skip(v)) {
      // An open item stands for one text; where a whole block belongs, everything behind it would break.
      if (s.$ref) KEYWORDS.$ref(s.$ref, v, p)
      else if (s.type && ![s.type].flat().includes('string')) add(p, `must be ${[s.type].flat().join(' or ')}; a TODO can only stand for one text`)
      return
    }
    for (const [key, arg] of Object.entries(s)) {
      if (NOTES.has(key) || key === 'then') continue
      const run = KEYWORDS[key]
      if (!run) throw new Error(`brand-schema.json uses "${key}", which lib/schema.mjs does not implement`)
      run(arg, v, p, s)
    }
  }

  const KEYWORDS = {
    $ref(ref, v, p) {
      const target = ref.replace(/^#\//, '').split('/').reduce((o, k) => o && o[k], root)
      if (!ref.startsWith('#/') || target === undefined) throw new Error(`brand-schema.json: cannot follow ${ref}`)
      walk(target, v, p)
    },
    type(t, v, p) { if (![t].flat().some((x) => isType(v, x))) add(p, `must be ${[t].flat().join(' or ')}, is ${typeOf(v)}`) },
    const(c, v, p) { if (!same(c, v)) add(p, `must be ${JSON.stringify(c)}`) },
    enum(list, v, p) { if (!list.some((x) => same(x, v))) add(p, `must be one of ${JSON.stringify(list)}`) },
    anyOf(list, v, p) { if (!list.some((x) => ok(x, v, p))) add(p, `matches none of the allowed forms: ${JSON.stringify(v).slice(0, 80)}`) },
    if(cond, v, p, s) { if (ok(cond, v, p) && s.then) walk(s.then, v, p) },
    pattern(re, v, p) { if (typeof v === 'string' && !new RegExp(re, 'u').test(v)) add(p, `"${v.slice(0, 80)}" does not match ${re}`) },
    format(f, v, p) {
      if (!FORMATS[f]) throw new Error(`brand-schema.json uses format "${f}", which lib/schema.mjs does not implement`)
      if (typeof v === 'string' && !FORMATS[f].test(v)) add(p, `"${v.slice(0, 80)}" is not a valid ${f}`)
    },
    minLength(n, v, p) { if (typeof v === 'string' && [...v].length < n) add(p, `is shorter than ${n}`) },
    maxLength(n, v, p) { if (typeof v === 'string' && [...v].length > n) add(p, `is longer than ${n} characters`) },
    minimum(n, v, p) { if (typeof v === 'number' && v < n) add(p, `is below ${n}`) },
    maximum(n, v, p) { if (typeof v === 'number' && v > n) add(p, `is above ${n}`) },
    minItems(n, v, p) { if (Array.isArray(v) && v.length < n) add(p, `needs at least ${n} items`) },
    maxItems(n, v, p) { if (Array.isArray(v) && v.length > n) add(p, `takes at most ${n} items`) },
    uniqueItems(on, v, p) { if (on && Array.isArray(v) && new Set(v.map((x) => JSON.stringify(x))).size !== v.length) add(p, 'has a repeated item') },
    items(sub, v, p) { if (Array.isArray(v)) v.forEach((x, i) => walk(sub, x, `${p}[${i}]`)) },
    required(keys, v, p) { if (typeOf(v) === 'object') for (const k of keys) if (!Object.hasOwn(v, k)) add(p ? `${p}.${k}` : k, 'is missing') },
    properties(props, v, p) {
      if (typeOf(v) === 'object') for (const [k, sub] of Object.entries(props)) if (Object.hasOwn(v, k)) walk(sub, v[k], p ? `${p}.${k}` : k)
    },
    propertyNames(sub, v, p) { if (typeOf(v) === 'object') for (const k of Object.keys(v)) if (!ok(sub, k, p)) add(p ? `${p}.${k}` : k, 'is not a valid key here') },
    additionalProperties(sub, v, p, s) {
      if (typeOf(v) !== 'object') return
      for (const k of Object.keys(v)) {
        if (Object.hasOwn(s.properties || {}, k)) continue
        const at = p ? `${p}.${k}` : k
        if (sub === false) add(at, 'is not a known key')
        else walk(sub, v[k], at)
      }
    },
  }
  walk(schema, value, path)
  return errors
}
