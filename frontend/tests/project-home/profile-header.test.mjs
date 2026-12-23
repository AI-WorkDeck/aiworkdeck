// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const SRC = readFileSync(
  resolve(dirname(fileURLToPath(import.meta.url)), '../../src/components/project-home/ProfileHeader.vue'),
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

test('e2e 锚点：根类名 profile-header + 输入框类名 profile-field-input', () => {
  assert.ok(SRC.includes('class="profile-header"'))
  assert.ok(SRC.includes('class="profile-field-input"'), 'e2e 靠这个类名找输入框，不许改名')
})

test('props 契约', () => {
  assert.match(SRC, /projectId:\s*\{\s*type:\s*Number,\s*required:\s*true\s*\}/)
  assert.ok(!SRC.includes('projectName'), '项目名在顶栏，这里不重复')
  assert.match(SRC, /fields:\s*\{\s*type:\s*Array,\s*default:\s*\(\)\s*=>\s*\[\]\s*\}/)
  assert.match(SRC, /canEdit:\s*\{\s*type:\s*Boolean,\s*default:\s*false\s*\}/)
})

test('emits save 已声明且 payload 是 {fieldKey, value}', () => {
  assert.match(SRC, /emits:\s*\['save'\]/)
  assert.match(SRC, /\$emit\('save',\s*\{\s*fieldKey:[^}]*value:[^}]*\}\s*\)/)
})

test('labels follow the UI language by fieldKey; the server label is only the fallback (D4)', () => {
  assert.match(SRC, /\{\{ fieldLabel\(f\) \}\}/)
  assert.match(SRC, /'projects\.profileField\.' \+ f\.fieldKey/)
  assert.ok(SRC.includes('f.label'), 'unknown fields fall back to the server label')
  for (const bad of ["'客户'", "'事项类型'", "'立项时间'", "'下一步'", "'对方'"])
    assert.ok(!SRC.includes(bad), 'no Chinese literals in the component: ' + bad)
})

test('every locale names all five profile fields; zh-CN matches the backend labels (D4)', async () => {
  const java = readFileSync(new URL('../../../backend/src/main/java/com/checkba/service/ProjectProfileService.java', import.meta.url), 'utf8')
  const server = Object.fromEntries([...java.matchAll(/"(client|matterType|openedAt|nextStep|counterparty)",\s*"([^"]+)"/g)].map((m) => [m[1], m[2]]))
  assert.equal(Object.keys(server).length, 5)
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  for (const locale of readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))) {
    const src = readFileSync(new URL(locale + '/projects.js', dir), 'utf8').replace(/^\s*export\s+default\s*/m, 'return ')
    const labels = new Function(src)().profileField || {}
    for (const key of Object.keys(server)) assert.ok(labels[key], `${locale} lacks projects.profileField.${key}`)
    if (locale === 'zh-CN') assert.deepEqual(labels, server)
    if (locale === 'en-US') assert.ok(!/[\u4e00-\u9fff]/.test(Object.values(labels).join('')), 'English labels contain Chinese')
  }
})

test('不自己补齐 fields；顺序只有 overviewNext.js 一个出处', () => {
  assert.match(SRC, /v-for="f in editFields"/)
  assert.ok(SRC.includes('PROFILE_EDIT_ORDER'))
  assert.ok(!SRC.includes('FIELD_ORDER = '), '组件里不许再写一份顺序表')
})

test('行内编辑而不是弹窗（awd-* 样式没有集中定义）', () => {
  // 判据是「不引入 .awd-dialog/.awd-btn 那套类」——它们没有集中定义，用了就得
  // 自带一份 scoped 副本。颜色令牌 var(--awd-*) 是全局定义的，不在此列
  // （dev-board#223 起全站颜色都走令牌，原来那条 includes('awd-') 会误伤）。
  assert.ok(!/class="[^"]*\bawd-/.test(CODE), '不引入 awd-* 类名就不用自带 scoped 副本')
  assert.ok(!/\.awd-(dialog|btn)/.test(CODE), '不引入 awd-dialog/awd-btn 的样式副本')
  assert.ok(!SRC.includes('uni.showModal'))
})

test('值没变就不发请求（blur 与 confirm 会各触发一次）', () => {
  assert.ok(SRC.includes('if (value.trim() === beforeValue.trim()) return'))
})

test('不渲染「重新分析」死按钮', () => {
  assert.ok(!CODE.includes('重新分析'))
  assert.ok(!CODE.includes('analyze'))
})

test('ai / default 都弱化标记，走 profileFieldHint', () => {
  assert.match(SRC, /import\s*\{[^}]*profileFieldHint[^}]*\}\s*from\s*'@\/utils\/projectHomeFormat\.js'/)
  assert.match(SRC, /profile-field-weak/)
})

test('没填的不逐行写「未填写」，只给一个入口；事项类型下拉用 MATTER_TYPES', () => {
  assert.match(SRC, /import\s*\{\s*MATTER_TYPES\s*\}\s*from\s*'@\/config\/matterTypes\.js'/)
  assert.ok(!SRC.includes('notFilled') && !SRC.includes('profileEmptyGuideDesc'))
  assert.match(SRC, /v-if="canEdit && !stale" type="button" class="profile-link profile-edit-btn"/)
  assert.ok(ZH.includes("fillProfile: '补充案件信息'") && ZH.includes("editProfile: '编辑案件信息'"))
})

test('禁 emoji + 浅色', () => {
  assert.ok(!/[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}]/u.test(SRC))
  assert.ok(!SRC.includes('#212629'))
})

// 修复轮 1：commitEdit 是乐观退出（emit 后立刻清空编辑态），保存失败时草稿会
// 随之丢失。restoreEdit 是父级容器在保存失败 catch 里的恢复入口。
test('保存失败时的恢复入口：restoreEdit(fieldKey, value) 存在，重新进入该字段编辑态、draft 是传入的失败值', () => {
  const m = SRC.match(/restoreEdit\(fieldKey,\s*value,[^)]*\)\s*\{([\s\S]*?)\n\s*\},/)
  assert.ok(m, 'restoreEdit(fieldKey, value) 方法应存在')
  assert.match(m[1], /this\.editingKey\s*=\s*fieldKey/)
  assert.match(m[1], /this\.draft\s*=\s*value/)
})

test('留了路标注释：父级容器必须在保存失败的 catch 里调用 restoreEdit，否则用户输入会丢', () => {
  assert.ok(SRC.includes('父级容器必须在保存失败的 catch 里调用它，否则用户输入会丢'))
})
