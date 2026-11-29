// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// C43 (D2 audit 11-29): at 1400 px the header wrapped 「负责人：顾/衡」 and 「创建时间：刚/刚」 mid-name. uni's <text>
// sets its own white-space, so the parent's nowrap didn't reach it. Each label/value pair stays on one line,
// shortens with an ellipsis, and the full text is in the tooltip.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const scss = readFileSync(new URL('../../src/pages/project-overview/project-overview.scss', import.meta.url), 'utf8')

test('C43: header meta pairs never wrap mid-name and show the full text on hover', () => {
  const rule = /\n\.meta-item \{([^}]*)\}/.exec(scss)
  assert.ok(rule, '.meta-item rule')
  assert.match(rule[1], /white-space: nowrap;/)
  assert.match(rule[1], /text-overflow: ellipsis;/)
  const items = page.match(/<text[^>]*class="meta-item"[^>]*>/g) || []
  assert.equal(items.length, 3)
  for (const tag of items) assert.match(tag, /:title="/, tag)
})
