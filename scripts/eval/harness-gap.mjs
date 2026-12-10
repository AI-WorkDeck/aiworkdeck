// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A sentence's required tool came back "Tool not found" (ToolRegistry.unknownToolMessage, the
// found=false path): the harness never offered it (wrong clientCapability, skill not enabled,
// host missing). That is a setup gap, not model behaviour, so it must neither pass nor score as a
// model failure. 2026-12-08: charts-lang-en ran with clientCapability=none and litigation_* were
// never offered; both sides "failed" 0/3 and the run looked like a model result.

const NOT_FOUND = 'Tool not found or arguments invalid.'
const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')

/** Names from expect.mustUse (groups of alternatives) whose call got the not-found result. */
export function requiredToolsNotOffered(sentence, finalText) {
  const groups = sentence?.expect?.mustUse || []
  const names = [...new Set(groups.flat())]
  const text = String(finalText || '')
  return names.filter((n) => new RegExp(`<tool_code>\\s*${esc(n)}\\s*\\([\\s\\S]*?<tool_output\\b[^>]*>\\s*${esc(NOT_FOUND)}`).test(text))
}
