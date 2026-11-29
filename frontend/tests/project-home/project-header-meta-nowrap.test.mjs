// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// C43 (D2 audit 11-29): at 1400 px the header wrapped 「负责人：顾/衡」 and 「创建时间：刚/刚」 mid-name. uni's <text>
// sets its own white-space, so the parent's nowrap didn't reach it. Each label/value pair stays on one line,
// shortens with an ellipsis, and the full text is in the tooltip.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
const require = createRequire(import.meta.url)

const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const scss = readFileSync(new URL('../../src/pages/project-overview/project-overview.scss', import.meta.url), 'utf8')

test('C43: header meta pairs never wrap mid-name and show the full text on hover', () => {
  const rule = /\n\.meta-item \{([^}]*)\}/.exec(scss)
  assert.ok(rule, '.meta-item rule')
  assert.match(rule[1], /white-space: nowrap;/)
  assert.match(rule[1], /text-overflow: ellipsis;/)
  const items = page.match(/<(?:text|view)[^>]*class="meta-item(?: meta-lead)?"[^>]*>/g) || []
  assert.equal(items.length, 3)
  for (const tag of items) assert.match(tag, /:title="/, tag)
})

// C43 follow-up (CEO 11-29): the case lead's name matters more than the status chip. When the header is short of
// room, the collab chip gives way first, then 创建时间 / 上市公司, then the 「负责人：」 label is dropped so the name
// alone shows, and only last the name itself ellipsises. 「负责人：…」 is never shown.
test('C43 follow-up: the lead is a name + label pair laid out so the label wraps away before the name', () => {
  const lead = /<view v-if="!soloLocalProject" class="meta-item meta-lead" :title="leadParts\.full">\s*<text class="meta-lead-name">\{\{ leadParts\.name \}\}<\/text>\s*<text class="meta-lead-label">\{\{ leadParts\.label \}\}<\/text>\s*<\/view>/
  assert.match(page, lead)
  const rule = /\n\.meta-lead \{([^}]*)\}/.exec(scss)
  assert.ok(rule, '.meta-lead rule')
  for (const decl of ['display: flex;', 'flex-direction: row-reverse;', 'flex-wrap: wrap;', 'overflow: hidden;']) assert.ok(rule[1].includes(decl), decl)
  const name = /\n\.meta-lead-name \{([^}]*)\}/.exec(scss)
  assert.ok(name && /min-width: 0;/.test(name[1]) && /text-overflow: ellipsis;/.test(name[1]), 'the name ellipsises only when alone')
})

test('C43 follow-up: give-way order — chip before the case name, the title row before the meta, other meta before the lead', () => {
  const shrink = (sel) => {
    const m = new RegExp('\\n' + sel.replace('.', '\\.') + ' \\{([^}]*)\\}').exec(scss)
    assert.ok(m, sel)
    const f = /flex: \d+ (\d+) /.exec(m[1]) || /flex-shrink: (\d+);/.exec(m[1])
    assert.ok(f, sel + ' flex-shrink')
    return Number(f[1])
  }
  assert.ok(shrink('.collab-chip') > 0 && shrink('.project-name') === 0, 'the chip gives way, the case name holds its (capped) width')
  assert.ok(shrink('.project-title-row') > 5 * shrink('.project-meta'), 'the title row (chip) gives way before the meta')
  assert.ok(shrink('.meta-item') > 0 && shrink('.meta-lead') === 0, 'created/listed give way before the lead')
  assert.match(/\n\.meta-lead \{([^}]*)\}/.exec(scss)[1], /max-width: 100%;/, 'the lead is capped at the meta width, where the wrap takes over')
})

test('C43 follow-up: the label comes from workbench.managerLabel, split around the name', () => {
  const start = page.search(/^    leadParts\(\) \{/m)
  assert.ok(start > 0, 'leadParts computed')
  const body = page.slice(start, page.indexOf('\n    },', start) + 6)
  const vm = require('node:vm')
  const fn = vm.runInNewContext(`({${body}}).leadParts`, {})
  const zh = { 'workbench.managerLabel': '负责人：{name}', 'workbench.me': '我' }
  const en = { 'workbench.managerLabel': 'Lead: {name}', 'workbench.me': 'Me' }
  const t = (dict) => (k, p) => (dict[k] || k).replace('{name}', p && p.name)
  assert.deepEqual({ ...fn.call({ projectLeadName: '顾衡晴', $t: t(zh) }) }, { label: '负责人：', name: '顾衡晴', full: '负责人：顾衡晴' })
  assert.deepEqual({ ...fn.call({ projectLeadName: '', $t: t(en) }) }, { label: 'Lead: ', name: 'Me', full: 'Lead: Me' })
})
