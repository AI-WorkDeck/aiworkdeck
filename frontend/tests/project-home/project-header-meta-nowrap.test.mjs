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
  const lead = /<view v-if="!soloLocalProject && !overviewIsClient" class="meta-item meta-lead" :title="leadParts\.full">\s*<text class="meta-lead-name">\{\{ leadParts\.name \}\}<\/text>\s*<text class="meta-lead-label">\{\{ leadParts\.label \}\}<\/text>\s*<\/view>/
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

// C43 follow-up 2 (coordinator 11-29): at 1400 px the chip had collapsed to a dot, so the lawyer lost the team-sync
// state at a normal width. The chip keeps a readable floor (≈6–7 characters + …) while 上市公司 / 创建时间 shrink;
// it goes below the floor to its dot only when the lead's 「负责人：」 label would otherwise drop.
test('C43 follow-up 2: the chip keeps a readable floor until the lead label would drop', () => {
  const chip = /\n\.collab-chip \{([^}]*)\}/.exec(scss)
  assert.ok(chip && /min-width: 120px;/.test(chip[1]), 'chip floor ≈ 7 CJK characters + dot + padding')
  const start = page.search(/^    fitHeaderChip\(\) \{/m)
  assert.ok(start > 0, 'fitHeaderChip')
  const body = page.slice(start, page.indexOf('\n    },', start) + 6)
  const styles = new Map()
  const getComputedStyle = (el) => styles.get(el) || { position: 'static', columnGap: '8px', minWidth: '120px', paddingLeft: '10px', paddingRight: '10px', borderLeftWidth: '1px', borderRightWidth: '1px' }
  const fit = require('node:vm').runInNewContext(`({${body}}).fitHeaderChip`, { getComputedStyle })
  // fake header: the label drops when the space it needs (given the current inline styles) exceeds `room`
  const mk = (room, overflowAtDot = false) => {
    const chipEl = { style: { minWidth: 'stale' }, getClientRects: () => [1] }
    const nameEl = { getClientRects: () => [1], getBoundingClientRect: () => ({ width: 144 }) }
    const rowEl = { style: { minWidth: 'stale' }, children: [nameEl, chipEl] }
    const metaEl = { style: { flexShrink: 'stale' } }
    const others = [{ style: { display: 'stale' } }, { style: { display: 'stale' } }]
    const need = () => (others[0].style.display === 'none' ? 0 : 120) + (chipEl.style.minWidth === '0px' ? 0 : 60) + 100
    const label = { getBoundingClientRect: () => ({ top: need() > room ? 28 : 10, width: 48 }) }
    const lead = { offsetParent: {}, getBoundingClientRect: () => ({ top: 10, bottom: 28 }), querySelector: () => label }
    metaEl.querySelector = () => lead
    metaEl.querySelectorAll = () => others
    const info = {
      querySelector: (s) => (s === '.collab-chip' ? chipEl : s === '.project-meta' ? metaEl : s === '.project-title-row' ? rowEl : null),
      get scrollWidth() { return overflowAtDot && chipEl.style.minWidth === '0px' ? 500 : 400 },
      clientWidth: 400,
    }
    return { chipEl, rowEl, metaEl, others, vm: { $el: { querySelector: (s) => (s === '.project-info' ? info : null) } } }
  }
  const roomy = mk(300); fit.call(roomy.vm)
  assert.deepEqual([roomy.chipEl.style.minWidth, roomy.others[0].style.display, roomy.metaEl.style.flexShrink], ['', '', ''], 'step 1: chip at its floor, everything shown')
  assert.equal(roomy.rowEl.style.minWidth, (144 + 142 + 8) + 'px', 'the row floor counts the chip floor with padding and border (no overlap)')
  const s2 = mk(200); fit.call(s2.vm)
  assert.deepEqual([s2.chipEl.style.minWidth, s2.others[0].style.display], ['', 'none'], 'step 2: 上市公司/创建时间 go, the chip keeps its floor')
  const s3 = mk(120); fit.call(s3.vm)
  assert.deepEqual([s3.chipEl.style.minWidth, s3.metaEl.style.flexShrink, s3.rowEl.style.minWidth], ['0px', '0', ''], 'step 3: the chip below its floor, the lead untouched')
  const s4 = mk(50, true); fit.call(s4.vm)
  assert.deepEqual([s4.chipEl.style.minWidth, s4.metaEl.style.flexShrink], ['0px', ''], 'step 4: no room even at the dot: the lead gives way')
  assert.match(page, /handleResponsiveResize\(\) \{[\s\S]{0,200}this\.\$nextTick\(\(\) => this\.fitHeaderChip\(\)\)/, 'refit on window resize')
})
