// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1202-0330：MCP「添加」表单保存失败时，错误要报在表单按钮旁边，而不是表单上方（滚出视野）。
// 真模板用 compiler-sfc 编译成 SSR 渲染函数，按状态渲染后看 role="alert" 落在哪。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { parse, compileTemplate } from 'vue/compiler-sfc'
import * as VueRuntime from 'vue'
import * as SsrRuntime from 'vue/server-renderer'
import { renderToString } from 'vue/server-renderer'

const SFC = readFileSync(new URL('../../src/components/admin/McpConnectionsPanel.vue', import.meta.url), 'utf8')
const { descriptor } = parse(SFC, { filename: 'McpConnectionsPanel.vue' })
const compiled = compileTemplate({ source: descriptor.template.content, filename: 'McpConnectionsPanel.vue', id: 'mcp', ssr: true, ssrCssVars: [] })
assert.equal(compiled.errors.length, 0)
const ssrRender = new Function('__vue', '__ssr', compiled.code
  .replace(/^import \{([\s\S]*?)\} from "vue"$/m, 'const {$1} = __vue')
  .replace(/^import \{([\s\S]*?)\} from "vue\/server-renderer"$/m, 'const {$1} = __ssr')
  .replace(/\bas\b/g, ':')
  .replace(/^export function ssrRender/m, 'function ssrRender') + '\nreturn ssrRender')(VueRuntime, SsrRuntime)

const draft = { name: 'x', transport: 'streamable-http', url: 'https://example.invalid/mcp', authType: 'none', pairs: [], presetId: null, command: '', argsText: '', cwd: '', token: '', oauthClientId: '', oauthClientSecret: '', oauthScopes: '' }
async function render(state) {
  const app = VueRuntime.createSSRApp({
    data: () => ({ connections: [], presets: [], draft: null, scopeToken: 't', stdioAvailable: true, busy: '', error: '', notice: '', importOpen: false, importJson: '', importPreview: null, selectedIndices: [], oauthLinks: {}, ...state }),
    components: { LocalMcpServerToggle: { render: () => null } },
    methods: { isSaved: () => true, localCommand: () => '' },
    ssrRender,
  })
  app.config.globalProperties.$t = (k) => k
  return renderToString(app)
}
const alerts = (html) => html.split('role="alert"').length - 1

test('editing: the save error sits inside the form, right above Save, and only once', async () => {
  const html = await render({ draft, error: 'URL 不可达' })
  assert.equal(alerts(html), 1)
  const form = html.indexOf('<form'), alert = html.indexOf('role="alert"'), save = html.indexOf('common.save')
  assert.ok(form < alert && alert < save, 'alert must be between the form start and its Save button')
  assert.ok(alert > html.indexOf('mcp.dataNotice'))
})

test('importing: the error sits inside the import form', async () => {
  const html = await render({ importOpen: true, error: 'bad json' })
  assert.equal(alerts(html), 1)
  assert.ok(html.indexOf('<form') < html.indexOf('role="alert"'))
})

test('no form open: the error stays at the top of the panel as before', async () => {
  const html = await render({ error: 'load failed' })
  assert.equal(alerts(html), 1)
  assert.equal(html.includes('<form'), false)
})
