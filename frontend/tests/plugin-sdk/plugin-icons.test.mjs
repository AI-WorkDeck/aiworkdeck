// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { getPluginAvatarUrl, getPluginGlyphPaths, getPluginRailSvgPaths } from '../../src/config/pluginIcons.js'

test('baoqingtian uses character avatar while project-im, due-diligence, tencent-meeting have distinct SVG glyphs', () => {
  assert.equal(getPluginAvatarUrl('baoqingtian'), '/static/icons/plugin-baoqingtian.png')
  assert.equal(getPluginAvatarUrl('plugin-baoqingtian'), '/static/icons/plugin-baoqingtian.png')
  assert.equal(getPluginAvatarUrl('project-im'), null)

  const imPaths = getPluginGlyphPaths('project-im')
  const ddPaths = getPluginGlyphPaths('due-diligence')
  const tmPaths = getPluginGlyphPaths('tencent-meeting')
  const defaultPaths = getPluginGlyphPaths('unknown-third-party-plugin')

  assert.ok(imPaths.length > 0 && ddPaths.length > 0 && tmPaths.length > 0)
  assert.notDeepEqual(imPaths, ddPaths, 'project-im and due-diligence must not share identical icon paths')
  assert.notDeepEqual(imPaths, defaultPaths, 'project-im must not fall back to default puzzle icon')
  assert.notDeepEqual(ddPaths, defaultPaths, 'due-diligence must not fall back to default puzzle icon')
  assert.notDeepEqual(tmPaths, defaultPaths, 'tencent-meeting must not fall back to default puzzle icon')
  assert.equal(getPluginRailSvgPaths('project-im').length, imPaths.length)
})

// dev-board#2134: manifest icon fallback for plugins without a host glyph
test('only a relative image path inside the package counts as a manifest icon', async () => {
  const { isPackageIconPath } = await import('../../src/config/pluginIcons.js')
  for (const ok of ['assets/icon-512.png', 'icon.svg', 'img/logo.WEBP', 'a_b-c/d.jpeg']) assert.equal(isPackageIconPath(ok), true, ok)
  for (const bad of ['\u{1F4BC}', '', null, undefined, 42, '/etc/x.png', '../x.png', 'a/../../x.png',
    'https://evil.example/x.png', 'data:image/png;base64,AAAA', 'assets/notes.txt', 'assets/icon.png?x=1', 'C:\\x.png']) {
    assert.equal(isPackageIconPath(bad), false, String(bad))
  }
})

test('a broken icon URL falls back to the glyph (usablePluginAvatar -> null)', async () => {
  const { usablePluginAvatar, markPluginIconBroken } = await import('../../src/config/pluginIcons.js')
  const url = '/api/plugin-web/aifirm-partner/__icon'
  assert.equal(usablePluginAvatar(url), url)
  assert.equal(usablePluginAvatar(null), null)
  markPluginIconBroken(url)
  assert.equal(usablePluginAvatar(url), null)
  assert.equal(usablePluginAvatar('/static/icons/plugin-baoqingtian.png'), '/static/icons/plugin-baoqingtian.png')
})
