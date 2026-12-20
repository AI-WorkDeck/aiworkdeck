// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { localeValuesOf } from './_locale-text.mjs'

const SRC = readFileSync(
  resolve(dirname(fileURLToPath(import.meta.url)), '../../src/components/project-home/ActivityFeed.vue'),
  'utf8')
const ZH = readFileSync(new URL('../../src/locales/zh-CN/projects.js', import.meta.url), 'utf8')

// 只在「实际代码」里做禁字断言：注释里必须能写清楚为什么不做某件事，
// 那些说明性文字不该把断言判红。
const cutBetween = (str, open, close) => {
  let out = str, i = out.indexOf(open)
  while (i !== -1) {
    const j = out.indexOf(close, i + open.length)
    out = j === -1 ? out.slice(0, i) : out.slice(0, i) + out.slice(j + close.length)
    i = out.indexOf(open)
  }
  return out
}
const stripComments = (s) =>
  cutBetween(cutBetween(s, '<!--', '-->'), '/*', '*/').replace(/^\s*\/\/.*$/gm, '')
const CODE = stripComments(SRC)
// 文案类禁字断言要看组件实际引用的 locale 值——只查源码的话，
// 迁移后把 locale 改成禁用词也拦不住（见 _locale-text.mjs）。
const CODE_TEXT = CODE + '\n' + localeValuesOf(SRC)

test('e2e 锚点：根节点类名是 activity-feed', () => {
  assert.ok(SRC.includes('class="activity-feed"'))
})

test('四个 props 齐全且都有默认值', () => {
  assert.match(SRC, /versions:\s*\{\s*type:\s*Array,\s*default:\s*\(\)\s*=>\s*\[\]\s*\}/)
  assert.match(SRC, /backgroundRuns:\s*\{\s*type:\s*Array,\s*default:\s*\(\)\s*=>\s*\[\]\s*\}/)
  assert.match(SRC, /loading:\s*\{\s*type:\s*Boolean,\s*default:\s*false\s*\}/)
  assert.match(SRC, /unavailable:\s*\{\s*type:\s*Boolean,\s*default:\s*false\s*\}/)
})

test('unavailable 走中性引导态而不是错误态', () => {
  assert.match(SRC, /v-else-if="unavailable"/)
  assert.ok(ZH.includes('这份案卷还没有版本记录'), '文案已迁 locale')
  assert.ok(SRC.includes('noVersionHistoryTitle'), '组件要引用该 key')
  for (const bad of ['读取失败', '加载失败', '出错了', '请重试'])
    assert.ok(!CODE_TEXT.includes(bad), 'unavailable 不许是错误文案: ' + bad)
})

test('空列表另有一条空态文案，与 unavailable 分开', () => {
  assert.ok(ZH.includes('还没有动态'), '文案已迁 locale')
  assert.ok(SRC.includes('noActivityTitle'), '组件要引用该 key')
})

test('不标注 AI/人', () => {
  assert.ok(!CODE.includes('authorName'), '不许读 authorName')
})

test('标题与时间走公共纯函数，不在组件里再实现一遍', () => {
  assert.match(SRC, /import\s*\{[^}]*versionTitle[^}]*\}\s*from\s*'@\/utils\/projectHomeFormat\.js'/)
  assert.ok(SRC.includes('formatActivityTime'))
  assert.ok(!/月.*日.*getHours/s.test(SRC), '不许自己格式化时间')
})

test('后台 AI 任务与版本条目合成同一条 feed', () => {
  assert.ok(SRC.includes('runStatusDotClass'))
  assert.match(SRC, /rows\s*\(\)/)
})

test('禁 emoji + 浅色', () => {
  assert.ok(!/[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}]/u.test(SRC))
  assert.ok(!SRC.includes('#212629'))
})

// 巡检 1203-0510：五行一模一样、点不开的「AI 任务 已完成」；Round-6 P1 #2：交办运行显示交办名而非匿名 AI 任务
function feedRows(props) {
  const script = SRC.slice(SRC.indexOf('<script>') + 8, SRC.indexOf('</script>'))
    .replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '')
  const component = new Function('versionTitle', 'formatActivityTime', 'runStatusLabel', 'runStatusDotClass',
    script.replace('export default', 'return'))(v => v.message, t => t, s => (s === 'FINISHED' ? '' : s), () => '')
  const vm = {
    backgroundRuns: [],
    versions: [],
    conversations: [],
    ...props,
    $t: (k, p = {}) => (p.title ? `${k}(${p.status || ''}:${p.title})` : `${k}(${p.status || ''})`),
  }
  return component.computed.rows.call(vm)
}

test('AI task rows name their conversation and can be opened; standing assignments show their title', () => {
  const rows = feedRows({
    backgroundRuns: [
      { conversationId: 'c1', status: '已完成' },
      { conversationId: 'chart-9', status: '已完成' },
      { conversationId: 'asg-1', status: 'FINISHED', kind: 'assignment', title: '新文件摘要与风险清单' },
    ],
    conversations: [{ conversationId: 'c1', title: '合同审查' }],
  })
  assert.equal(rows[0].title, 'projects.aiTaskLabel(已完成) · 合同审查')
  assert.equal(rows[0].conversationId, 'c1')
  assert.equal(rows[1].title, 'projects.aiTaskLabel(已完成)')
  assert.equal(rows[1].conversationId, null)
  assert.equal(rows[2].title, 'projects.assignmentTaskDoneTitle(:新文件摘要与风险清单)')
  assert.equal(rows[2].conversationId, null)
  assert.match(SRC, /@tap="row\.conversationId && \$emit\('open-conversation', row\.conversationId\)"/)
})
