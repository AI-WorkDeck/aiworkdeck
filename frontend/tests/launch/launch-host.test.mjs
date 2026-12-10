// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2055: a packaged desktop start once landed on the team-server sign-in page. A file:// page is only
// ever the desktop shell, so it must never be routed as a team-server browser, even if the bridge is late or missing.
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { resolveLaunchHost } from '../../src/pages/launch/launchHost.js'

const noSleep = async () => {}

test('a browser page without the desktop bridge goes to the team-server sign-in', async () => {
  assert.equal(await resolveLaunchHost({ hasBridge: () => false, protocol: 'https:', sleep: noSleep }), 'browser')
})

test('the desktop bridge present at once means desktop, on any protocol', async () => {
  assert.equal(await resolveLaunchHost({ hasBridge: () => true, protocol: 'file:', sleep: noSleep }), 'desktop')
  assert.equal(await resolveLaunchHost({ hasBridge: () => true, protocol: 'http:', sleep: noSleep }), 'desktop')
})

test('a desktop page whose bridge shows up late still starts as desktop', async () => {
  let checks = 0
  const host = await resolveLaunchHost({ hasBridge: () => ++checks > 3, protocol: 'file:', sleep: noSleep })
  assert.equal(host, 'desktop')
})

test('a desktop page whose bridge never shows up is a failed start, never the sign-in page', async () => {
  let waited = 0
  const host = await resolveLaunchHost({ hasBridge: () => false, protocol: 'file:', sleep: async (ms) => { waited += ms }, timeoutMs: 3000 })
  assert.equal(host, 'bridge-missing')
  assert.ok(waited >= 3000, 'waits for the bridge before giving up')
})

test('launch.vue routes to the sign-in page only for a browser host', () => {
  const src = fs.readFileSync(new URL('../../src/pages/launch/launch.vue', import.meta.url), 'utf8')
  assert.match(src, /resolveLaunchHost\(/)
  const routes = src.split("uni.reLaunch({ url: '/pages/login/login' })").length - 1
  assert.equal(routes, 1)
  assert.match(src, /hostKind === 'browser'[\s\S]{0,80}\/pages\/login\/login/)
})
