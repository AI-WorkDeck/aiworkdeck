// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Token replacement: [[brand]], [[brand.short]], [[brand:acc]], [[company]], ... Pure code, safe in a browser.
// tokens.mjs and tokens.cjs hold the same text apart from the export line; tests/lib.test.mjs checks it.

const TOKEN_RE = /\[\[((?:brand|company|support|web|source|data|desktop)(?:\.[a-z]+)?(?::[a-z]{2,8})?)\]\]/g

/** Replaces the tokens in one string. values comes from tokenValues() or resolveBrand().tokens[site][locale]. */
function resolveTokens(text, values) {
  if (typeof text !== 'string' || !text.includes('[[')) return text
  return text.replace(TOKEN_RE, (token, key) => {
    if (typeof values[key] !== 'string') {
      const form = key.split(':')[1]
      throw new Error(`brand token ${token} has no value${form ? `; add forms.${form} for this language under name.locales in brand.json` : '; brand/README.md lists the tokens'}`)
    }
    return values[key]
  })
}

/** The same for every string in nested objects and arrays. Functions and other values stay as they are. */
function resolveDeep(value, values) {
  if (typeof value === 'string') return resolveTokens(value, values)
  if (Array.isArray(value)) return value.map((v) => resolveDeep(v, values))
  if (value !== null && typeof value === 'object' && (Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null || value[Symbol.toStringTag] === 'Module')) {
    return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, resolveDeep(v, values)]))
  }
  return value
}

/** Token names used in a string, in order: 'brand', 'brand:acc', ... */
function listTokens(text) {
  return Array.from(String(text).matchAll(TOKEN_RE), (m) => m[1])
}

module.exports = { TOKEN_RE, resolveTokens, resolveDeep, listTokens }
