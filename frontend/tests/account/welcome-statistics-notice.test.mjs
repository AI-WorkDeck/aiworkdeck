// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 欢迎页右下角的匿名统计提示：服务器上的非管理员看到「由管理员管理」的纯文字，管理员与桌面端是带设置链接的原句。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { compile } from '@vue/compiler-dom'
import * as Vue from 'vue'

const store = new Map()
globalThis.uni = { getStorageSync: k => store.get(k) ?? '' }
globalThis.window = {}
const { cachedIsAdmin } = await import('../../src/utils/auth.js')
const { isDesktopHost } = await import('../../src/services/host.js')

const pane = readFileSync(new URL('../../src/components/welcome/WelcomePane.vue', import.meta.url), 'utf8')
const from = pane.indexOf('<view v-if="telemetryNoticeVisible"')
const block = pane.slice(from, pane.indexOf('</view>', from) + 7)
const part = (name) => { const at = pane.indexOf(`    ${name}() {`); assert.ok(at > 0, name); return pane.slice(at, pane.indexOf('\n    },', at) + 7) }
const computed = new Function('isDesktopHost', 'cachedIsAdmin', `return { ${part('telemetryManagedByAdmin')} ${part('telemetryNoticeVisible')} }`)(isDesktopHost, cachedIsAdmin)
const render = new Function('Vue', compile(block, { mode: 'function', isCustomElement: t => t === 'view' || t === 'text' }).code)(Vue)

const show = ({ user, desktop }, on = true, dismissed = false) => {
  store.clear(); if (user) store.set('checkba_user', user)
  if (desktop) window.checkbaDesktop = {}; else delete window.checkbaDesktop
  const app = createSSRApp({ data: () => ({ telemetryEnabled: on, telemetryDismissed: dismissed }), computed, methods: { openTelemetrySettings() {}, dismissTelemetryNotice() {} }, render })
  app.config.globalProperties.$t = k => k
  return renderToString(app)
}

const MEMBER = { user: { username: 'lawyer' } }
const OTHERS = [['服务器管理员', { user: { username: 'admin' } }], ['桌面端（没有会话）', { desktop: true }], ['桌面端（缓存里是别的用户名）', { desktop: true, user: { username: 'lawyer' } }]]

test('服务器上的非管理员：说明由管理员管理，是纯文字，没有去设置的链接', async () => {
  const html = await show(MEMBER)
  assert.match(html, />welcome\.telemetryNoticeManaged</)
  assert.doesNotMatch(html, />welcome\.telemetryNotice</)
  assert.doesNotMatch(html, /welcome-link/)
  assert.doesNotMatch(block.split('\n').find(l => l.includes('telemetryNoticeManaged')), /@tap/)
  assert.match(html, /welcome-telemetry-close/, '仍可关掉这条提示')
})

for (const [who, person] of OTHERS) test(`${who}：原句，带设置链接`, async () => {
  const html = await show(person)
  assert.match(html, />welcome\.telemetryNotice</)
  assert.match(html, /welcome-link/)
  assert.doesNotMatch(html, /telemetryNoticeManaged/)
})

test('统计没开、或已关掉这条提示时谁都不显示', async () => {
  for (const [, person] of [['', MEMBER], ...OTHERS]) {
    assert.doesNotMatch(await show(person, false), /telemetryNotice/)
    assert.doesNotMatch(await show(person, true, true), /telemetryNotice/)
  }
})

test('20 个语种都有这句话', async () => {
  const dirs = readdirSync(new URL('../../src/locales/', import.meta.url)).filter(d => /^[a-z]{2}-[A-Z]{2}$/.test(d)), texts = {}
  for (const d of dirs) texts[d] = (await import(`../../src/locales/${d}/welcome.js`)).default.telemetryNoticeManaged
  assert.equal(new Set(Object.values(texts).filter(Boolean)).size, 20)
  assert.equal(texts['zh-CN'], '已开启匿名使用统计，由这台服务器的管理员管理。')
  assert.equal(texts['en-US'], "Anonymous usage statistics are on, managed by this server's administrator.")
})
