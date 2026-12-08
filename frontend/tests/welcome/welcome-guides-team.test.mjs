// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// patrol 20261202-1530: walkthrough links had no locale and pointed at retired paths.
// patrol 20261202-1810: "Connect to a Team Server" opened Settings › Team, which has no server field.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const pane = readFileSync(new URL('../../src/components/welcome/WelcomePane.vue', import.meta.url), 'utf8')

function computed(name, deps) {
  const match = new RegExp(`\\n    ${name}\\(\\) \\{`).exec(pane)
  assert.ok(match, `computed ${name} exists`)
  const end = pane.indexOf('\n    },', match.index)
  return new Function(...Object.keys(deps), `return ({${pane.slice(match.index, end + 6)}}).${name}`)(...Object.values(deps))
}

const guides = computed('guides', { siteBaseUrl: () => 'https://www.workdeck.ai' })
const urls = locale => guides.call({ $i18n: { locale }, $t: k => k }).map(g => g.url)

test('walkthrough links carry the site language and current paths', () => {
  assert.deepEqual(urls('zh-CN'), [
    'https://www.workdeck.ai/zh/start',
    'https://www.workdeck.ai/zh/videos',
    'https://www.workdeck.ai/zh/marketplace/plugins',
  ])
  assert.deepEqual(urls('zh-TW').map(u => u.split('/')[3]), ['zh', 'zh', 'zh'])
  assert.deepEqual(urls('en-US'), [
    'https://www.workdeck.ai/en/start',
    'https://www.workdeck.ai/en/videos',
    'https://www.workdeck.ai/en/marketplace/plugins',
  ])
  assert.deepEqual(urls('ja-JP').map(u => u.split('/')[3]), ['en', 'en', 'en'])
  for (const u of urls('en-US')) assert.doesNotMatch(u, /workdeck\.ai\/(showcase|plugins|start)$/)
})

test('the team action is labelled for what it opens (Settings › Team), in every locale', async () => {
  assert.match(pane, /onConnectTeam\(\) \{\n\s+if \(this\.openSettingsTab\) this\.openSettingsTab\(\{ nav: 'team' \}\)/)
  const dir = new URL('../../src/locales/', import.meta.url)
  for (const loc of readdirSync(dir, { withFileTypes: true }).filter(e => e.isDirectory()).map(e => e.name)) {
    const label = (await import(new URL(`${loc}/welcome.js`, dir))).default.connectTeamServer
    assert.ok(label, loc)
    assert.doesNotMatch(label, /server|服务器|伺服器|Server|サーバー|서버/i, `${loc}: "${label}" still promises a server`)
  }
})
