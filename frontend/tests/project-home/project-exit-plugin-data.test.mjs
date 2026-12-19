// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 表格审阅 film round 2 #20：⌘Q 弹出的「退出前整理项目改动」只讲项目版本，律师不知道插件里的表格
// （如表格审阅）安不安全。插件文档存在宿主数据库（plugin_doc，docs.*），每次修改即时写入，与这里
// 选不选保存版本无关；对话框要用一句平实的话说出来，20 个语种都要有。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const LOCALES_DIR = new URL('../../src/locales/', import.meta.url)
const KEY = 'exitPluginDataSafe'

test('the quit dialog shows the plugin-data line right after the version hint', () => {
  const src = readFileSync(new URL('../../src/components/version/ProjectExitDialog.vue', import.meta.url), 'utf8')
  const template = src.slice(src.indexOf('<template>'), src.indexOf('</template>'))
  const hint = template.indexOf("$t('version.exitProjectsHint')")
  const line = template.indexOf(`$t('version.${KEY}')`)
  assert.ok(hint > 0, 'version hint is rendered')
  assert.ok(line > hint, 'the plugin-data line is rendered after the version hint')
  // 不挂 v-if：无论列表加载、失败还是为空，这句话都在
  const tag = template.slice(template.lastIndexOf('<', line), template.indexOf('>', line))
  assert.doesNotMatch(tag, /v-if|v-else|v-show/)
})

test('every locale has the plugin-data line, without placeholders', async () => {
  const locales = readdirSync(LOCALES_DIR, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    const mod = await import(new URL(`${locale}/version.js`, LOCALES_DIR))
    const text = mod.default[KEY]
    assert.equal(typeof text, 'string', `${locale} has version.${KEY}`)
    assert.ok(text.trim().length > 10, `${locale} version.${KEY} is not empty`)
    assert.doesNotMatch(text, /\{\w+\}/, `${locale} version.${KEY} has no placeholders`)
  }
  const zh = (await import(new URL('zh-CN/version.js', LOCALES_DIR))).default[KEY]
  assert.equal(zh, '插件里的表格（如表格审阅）会自动保存，不受这里的选择影响。')
})
