// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2657: the website's video page is one click away in the Help menu, and the places where people get stuck link to one video.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { buildMenuPayload } from '../../src/config/commands/index.js'
import { LOCALE_REGISTRY } from '../../src/locales/registry.js'

const src = (p) => readFileSync(new URL('../../src/' + p, import.meta.url), 'utf8')
const CN = { current: 'cn', baseUrl: 'https://www.aiworkdeck.com' }
const INTL = { current: 'intl', baseUrl: 'https://www.workdeck.ai' }

/** The real module without its '@/' imports. */
function load({ site = CN, locale = 'zh-CN' } = {}) {
  const opened = []
  const body = src('utils/videoGuides.js').replace(/^import .*$/gm, '').replace(/^export /gm, '')
  const m = new Function('loadSiteLinks', 'openExternalUrl', 'getAppLanguage', 'LOCALE_REGISTRY',
    body + '\nreturn { VIDEO_GUIDES, videoGuideUrl, openVideoGuide }')(async () => site, (u) => opened.push(u), () => locale, LOCALE_REGISTRY)
  return { ...m, opened }
}

test('the address follows the site in use and the language of the app', () => {
  const { videoGuideUrl } = load()
  assert.equal(videoGuideUrl(CN, 'zh-CN'), 'https://www.aiworkdeck.com/zh/videos')
  assert.equal(videoGuideUrl(CN, 'zh-TW', 'ep-lit-03'), 'https://www.aiworkdeck.com/zh-hant/videos/ep-lit-03')
  assert.equal(videoGuideUrl(INTL, 'ja-JP', 'ep-lit-03'), 'https://www.workdeck.ai/ja/videos/ep-lit-03?site=intl')
  assert.equal(videoGuideUrl(INTL, 'xx'), 'https://www.workdeck.ai/en/videos?site=intl')
})

test('it waits for the site before it opens the browser', async () => {
  const { openVideoGuide, VIDEO_GUIDES, opened } = load({ site: INTL, locale: 'de-DE' })
  await openVideoGuide()
  await openVideoGuide(VIDEO_GUIDES.phoneSync)
  assert.deepEqual(opened, ['https://www.workdeck.ai/de/videos?site=intl', 'https://www.workdeck.ai/de/videos/ep-lit-01?site=intl'])
})

test('Help menu: the entry stands there in every language, also without a project', () => {
  const labels = LOCALE_REGISTRY.map(({ code }) => {
    const help = buildMenuPayload({ page: 'login', flags: {} }, code).menus.find((m) => m.id === 'help')
    const item = help.items.find((i) => i.id === 'help.videos')
    assert.equal(item.enabled, true)
    if (code !== 'en-US') assert.notEqual(item.label, 'Video Guides', code)
    return item.label
  })
  assert.equal(labels[0], '视频教程')
  assert.match(src('utils/appMenuBridge.js'), /case 'openVideoGuides':\n\s+await openVideoGuide\(\)/)
})

test('each place links to its own video, and says the videos are in Chinese where the app is not', async () => {
  const places = {
    'components/admin/AdminPane.vue': 'phoneSync',
    'components/EvidencePanel.vue': 'evidence',
    'components/version/VersionTimeline.vue': 'versions',
  }
  const { VIDEO_GUIDES } = load()
  assert.deepEqual(Object.values(places), Object.keys(VIDEO_GUIDES))
  for (const [file, guide] of Object.entries(places)) {
    assert.match(src(file), new RegExp(`<VideoGuideLink guide="${guide}" />`), file)
    assert.match(src(file), /components: \{[^}]*VideoGuideLink/, `${file} registers the link`)
  }
  for (const code of readdirSync(new URL('../../src/locales/', import.meta.url)).filter((n) => /^[a-z]{2}-[A-Z]{2}$/.test(n))) {
    const { default: welcome } = await import(`../../src/locales/${code}/welcome.js`)
    if (!code.startsWith('zh')) assert.match(welcome.watchVideoGuide, /[(（].+[)）]$/, code)
  }
})
