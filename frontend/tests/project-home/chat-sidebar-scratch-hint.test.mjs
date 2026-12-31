// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1912：临时工作区「转为项目」后，对话视图左栏仍写「存放在临时工作区，整体转为新项目时一起带走」。
// 病灶：ChatModeSidebar 声明了 isScratch 却没用，这句提示无条件渲染——不只是转换后没刷新，正式项目进对话视图同样显示。
// 工作台转换成功后已用接口返回的项目替换 this.project（isScratchWorkspace 随之变 false），提示只该跟 isScratch 走。
// 真渲染：模板用 vue 自带 compiler-sfc 编译成 SSR 渲染函数，口径同 tests/calendar/task-row.test.mjs。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { parse, compileTemplate } from 'vue/compiler-sfc'
import * as VueRuntime from 'vue'
import * as SsrRuntime from 'vue/server-renderer'
import { renderToString } from 'vue/server-renderer'
import { ICONS } from '../../src/config/icons.js'

const SFC = readFileSync(new URL('../../src/components/chat/ChatModeSidebar.vue', import.meta.url), 'utf8')
const HINT = 'workbench.chatMode.workspaceFilesHint'

function buildComponent() {
  const { descriptor, errors } = parse(SFC, { filename: 'ChatModeSidebar.vue' })
  assert.equal(errors.length, 0)
  const compiled = compileTemplate({ source: descriptor.template.content, filename: 'ChatModeSidebar.vue', id: 'cms', ssr: true, ssrCssVars: [] })
  assert.equal(compiled.errors.length, 0, compiled.errors.join('; '))
  const renderBody = compiled.code
    .replace(/^import \{([\s\S]*?)\} from "vue"$/m, 'const {$1} = __vue')
    .replace(/^import \{([\s\S]*?)\} from "vue\/server-renderer"$/m, 'const {$1} = __ssr')
    .replace(/\bas\b/g, ':')
    .replace(/^export function ssrRender/m, 'function ssrRender')
  const ssrRender = new Function('__vue', '__ssr', renderBody + '\nreturn ssrRender')(VueRuntime, SsrRuntime)
  const script = descriptor.script.content
    .replace(/^import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
    .replace(/export\s+default/, 'return')
  const deps = { ICONS, getMyProjects: async () => ({ data: [] }), getProjectFiles: async () => ({ data: [] }), flattenProjectFileTree: () => [] }
  const options = new Function(...Object.keys(deps), script)(...Object.values(deps))
  return { ...options, ssrRender }
}

const Sidebar = buildComponent()

async function render(props) {
  const app = VueRuntime.createSSRApp({ render: () => VueRuntime.h(Sidebar, props) })
  app.config.globalProperties.$t = (k) => k
  // uni 的 scroll-view 在纯 Vue SSR 里不认识，不登记的话里面整块都不渲染
  app.component('scroll-view', { render() { return VueRuntime.h('div', this.$slots.default && this.$slots.default()) } })
  app.config.warnHandler = () => {}
  const realWarn = console.warn
  console.warn = () => {}
  try { return await renderToString(app) } finally { console.warn = realWarn }
}

const project = (type) => ({ id: 5, name: '某案', projectType: type })

test('临时工作区：显示「存放在临时工作区…」', async () => {
  const html = await render({ isScratch: true, project: project('SCRATCH') })
  assert.ok(html.includes(HINT), html.slice(0, 400))
})

test('转为项目后 / 正式项目：不再显示临时工作区提示', async () => {
  const html = await render({ isScratch: false, project: project('STANDARD') })
  assert.ok(html.includes('workbench.chatMode.workspaceFiles'), '文稿区仍在')
  assert.equal(html.includes(HINT), false)
})
