// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 本机字体与 CJK 别名的交互（zetaOfficeBoot.buildCjkAliasConf）：用户启用了真的
// 宋体/仿宋_GB2312 时，同名 assign 别名规则必须跳过，否则真字体被劫持到随包 Noto 上；
// 没启用的专有名仍照常映射到随包同类字体。另守注入文件名唯一。

import test from 'node:test'
import assert from 'node:assert/strict'
import { buildCjkAliasConf, systemFontFileName } from '../../src/composables/zetaOfficeBoot.js'

const BUNDLED = {
  sans: 'Noto Sans SC',
  serif: 'Noto Serif SC',
  kai: '霞鹜文楷',
  fangsong: '朱雀仿宋（预览测试版）',
  kr: 'Noto Sans KR',
  'kr-serif': 'Noto Serif KR',
  thai: 'Noto Sans Thai',
  'thai-serif': 'Noto Serif Thai',
  khmer: 'Noto Sans Khmer',
  lao: 'Noto Sans Lao',
  myanmar: 'Noto Sans Myanmar',
  arabic: 'Noto Sans Arabic',
  devanagari: 'Noto Sans Devanagari',
}
const hasRule = (conf, fam) => conf.includes('<string>' + fam + '</string></test>')

test('没有本机字体：与原先一致，全部专有名都有别名规则，且包含多语种字体与跨语种回退链', () => {
  const r = buildCjkAliasConf(BUNDLED, [])
  assert.ok(r)
  assert.equal(r.skipped, 0)
  for (const fam of [
    '宋体', 'SimSun', '仿宋_GB2312', '黑体', '楷体',
    'MS Gothic', 'MS Mincho', 'Meiryo', 'Yu Gothic',
    'Malgun Gothic', 'Batang', 'Dotum', 'NanumGothic',
    'TH Sarabun New', 'Angsana New', 'Tahoma',
    'Khmer OS', 'Phetsarath OT', 'Padauk', 'Amiri', 'Mangal',
  ]) {
    assert.ok(hasRule(r.conf, fam), fam)
  }
  assert.deepEqual(r.targets, ['Noto Sans SC', 'Noto Serif SC', '霞鹜文楷', '朱雀仿宋（预览测试版）'])
  assert.ok(r.conf.includes('mode="assign"'))
  // 仿宋规则必须带跨语种回退（韩语/泰语等），防止选仿宋输入韩文/泰文变方框
  assert.ok(r.conf.includes('<string>朱雀仿宋（预览测试版）</string><string>Noto Serif SC</string><string>Noto Serif KR</string>'))
  // 通用族名 sans-serif / serif / monospace 均挂上多语种回退
  assert.ok(r.conf.includes('<family>sans-serif</family>'))
  assert.ok(r.conf.includes('<family>Noto Sans Thai</family>'))
})

test('启用了真的仿宋_GB2312 / 宋体：同名规则跳过（大小写与空白不敏感），其余照常', () => {
  const r = buildCjkAliasConf(BUNDLED, new Set(['仿宋_GB2312', 'fangsong_gb2312', '宋体', 'Sim Sun']))
  assert.equal(r.skipped, 4) // 仿宋_GB2312、FangSong_GB2312、宋体、SimSun
  for (const fam of ['仿宋_GB2312', 'FangSong_GB2312', '宋体', 'SimSun']) assert.ok(!hasRule(r.conf, fam), fam)
  for (const fam of ['仿宋', '新宋体', '黑体', '楷体_GB2312']) assert.ok(hasRule(r.conf, fam), fam)
})

test('随包字体全缺：没有别名目标，返回 null', () => {
  assert.equal(buildCjkAliasConf({}, ['宋体']), null)
})

test('仅有 sans：其余类别落到 sans；XML 特殊字符被转义', () => {
  const r = buildCjkAliasConf({ sans: 'A&B <Sans>' }, [])
  assert.ok(r.conf.includes('A&amp;B &lt;Sans&gt;'))
  assert.deepEqual(r.targets, ['A&B <Sans>', 'A&B <Sans>', 'A&B <Sans>', 'A&B <Sans>'])
})

test('注入文件名：带序号唯一，只留安全字符', () => {
  assert.equal(systemFontFileName(5, '仿宋_GB2312.ttf'), 'SYS-5-___GB2312.ttf')
  assert.notEqual(systemFontFileName(4, 'a.ttf'), systemFontFileName(5, 'a.ttf'))
  assert.equal(systemFontFileName(0, ''), 'SYS-0-font')
  assert.ok(!systemFontFileName(1, '../../etc/x.ttf').includes('/'))
})

// dev-board#2231: measured names map to the metric copies (same glyphs, the line height of the real font).
const WITH_METRIC = { ...BUNDLED, 'song-metric': 'AWD Song Metric', 'hei-metric': 'AWD Hei Metric', 'sans-metric': 'AWD Sans Metric' }
const ruleTarget = (conf, fam) => {
  const m = conf.match(new RegExp('<string>' + fam + '</string></test>\\n\\s*<edit[^>]*><string>([^<]+)</string>'))
  return m && m[1]
}

test('db#2231: 宋体/黑体/微软雅黑 go to the metric copies; unmeasured names keep their category font', () => {
  const r = buildCjkAliasConf(WITH_METRIC, [])
  for (const fam of ['宋体', 'SimSun', '新宋体', 'NSimSun']) assert.equal(ruleTarget(r.conf, fam), 'AWD Song Metric', fam)
  for (const fam of ['黑体', 'SimHei', 'Heiti SC', 'STHeiti']) assert.equal(ruleTarget(r.conf, fam), 'AWD Hei Metric', fam)
  for (const fam of ['微软雅黑', 'Microsoft YaHei', 'Microsoft YaHei UI']) assert.equal(ruleTarget(r.conf, fam), 'AWD Sans Metric', fam)
  for (const [fam, target] of [['Songti SC', 'Noto Serif SC'], ['PingFang SC', 'Noto Sans SC'], ['Source Han Sans SC', 'Noto Sans SC'],
    ['MS Mincho', 'Noto Serif SC'], ['Meiryo', 'Noto Sans SC'], ['仿宋', '朱雀仿宋（预览测试版）'], ['楷体', '霞鹜文楷']]) {
    assert.equal(ruleTarget(r.conf, fam), target, fam)
  }
  // each source name has exactly one rule
  assert.equal(r.conf.split('<string>宋体</string></test>').length, 2)
  // the metric copies keep the multilingual fallback chain
  assert.ok(r.conf.includes('<string>AWD Song Metric</string><string>Noto Serif SC</string>'))
  // the logged core targets are unchanged
  assert.deepEqual(r.targets, ['Noto Sans SC', 'Noto Serif SC', '霞鹜文楷', '朱雀仿宋（预览测试版）'])
})

test('db#2231: without the metric fonts the same names fall back to the category fonts', () => {
  const r = buildCjkAliasConf(BUNDLED, [])
  assert.equal(ruleTarget(r.conf, '宋体'), 'Noto Serif SC')
  assert.equal(ruleTarget(r.conf, 'SimHei'), 'Noto Sans SC')
  assert.equal(ruleTarget(r.conf, 'Microsoft YaHei'), 'Noto Sans SC')
  assert.ok(!r.conf.includes('AWD '))
})

test('db#2231: a real installed SimSun still wins over the metric copy', () => {
  const r = buildCjkAliasConf(WITH_METRIC, ['宋体', 'SimSun'])
  assert.ok(!hasRule(r.conf, '宋体') && !hasRule(r.conf, 'SimSun'))
  assert.equal(ruleTarget(r.conf, '新宋体'), 'AWD Song Metric')
})
