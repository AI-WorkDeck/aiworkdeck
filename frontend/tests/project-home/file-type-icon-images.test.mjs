// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1203-1250：.png 有图片图标，.svg / .drawio.svg 落到通用文件图标，同一组图片交付物看着像三种东西。
// 能在预览里打开的图片类型（fileOpenTabs 的 isImagePreview）都用图片图标。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const src = readFileSync(new URL('../../src/components/FileTypeIcon.vue', import.meta.url), 'utf8')
const options = new Function(src.slice(src.indexOf('<script>') + 8, src.indexOf('</script>'))
  .replace(/^import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace('export default', 'return'))()
const iconOf = (type) => options.computed.svgData.call({ type })
const preview = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
  .match(/\/\^\((png\|[^)]*)\)\$\/i/)[1].replace('jpe?g', 'jpg|jpeg').split('|')

test('every previewable image type gets the image icon', () => {
  const image = iconOf('png')
  assert.equal(image.paths[0].type, 'badge-image')
  for (const type of preview) assert.deepEqual(iconOf(type), image, type)
  assert.deepEqual(iconOf('SVG'), image)
})
