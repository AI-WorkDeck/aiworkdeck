// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { posix, win32 } from 'node:path'
import { vueSharedGate } from '../../scripts/vue-shared-gate.mjs'

// Execute the real config hook with each platform's path implementation. Uni
// compilation is covered by build:h5; these tests do not reproduce the rewrite.
const source = readFileSync(new URL('../../vite.business-plugins.config.js', import.meta.url), 'utf8')
  .replace(/^import .*\n/gm, '').replace('export default defineConfig(', 'return defineConfig(')
function transform(platform, root, plugin) {
  const config = new Function('__dirname', 'resolve', 'dirname', 'relative', 'process', 'defineConfig', 'uni', 'vueSharedGate', source)(
    root, platform.resolve, platform.dirname, platform.relative, { env: { AWD_BUSINESS_PLUGIN: plugin } }, value => value, () => ({}), vueSharedGate)
  const { transform: rewrite } = config.plugins.find(item => item.name === 'business-plugin-import-boundary')
  // The rewrite writes relative paths, so a bundle does not depend on the checkout; the tests compare the full path.
  return (code, from) => {
    const out = rewrite(code, from)
    assert.ok(out === undefined || !out.includes(root.replace(/\\/g, '/')), 'no absolute path in the source')
    return out?.replace(/(['"])(\.\.?\/[^'"]+)\1/g, (_, quote, path) => quote + platform.resolve(platform.dirname(from), path).replace(/\\/g, '/') + quote)
  }
}
const plugins = ['search', 'voice', 'desensitize', 'litigation-visual', 'calendar', 'favorites', 'clipboard', 'insight']
for (const [label, platform, root] of [['Windows', win32, 'D:\\a\\AI WorkDeck\\frontend'], ['POSIX', posix, '/build/AI WorkDeck/frontend']]) {
  const normalized = root.replace(/\\/g, '/')
  const file = normalized + '/src/components/Panel.vue?vue&type=script&lang.js'
  test(label + ': all eight plugins use sandbox i18n and scoped API adapters', () => {
    for (const plugin of plugins) {
      const rewrite = transform(platform, root, plugin)
      for (const path of ['i18n', 'i18n/index.js']) {
        assert.equal(rewrite(`import messages from '@/${path}'`, file), `import messages from '${normalized}/plugin-app/adapters/i18n.js'`, plugin + ': ' + path)
      }
      const adapter = ['insight', 'voice', 'calendar', 'favorites', 'clipboard'].includes(plugin) ? plugin : 'adapters'
      for (const path of ['services/api', 'services/api.js']) {
        assert.equal(rewrite(`import * as api from "@/${path}"`, file), `import * as api from "${normalized}/plugin-app/${adapter}/api.js"`, plugin + ': ' + path)
      }
    }
  })
  test(label + ': voice host/account/recording and insight review cannot import host implementations', () => {
    const rewrite = transform(platform, root, 'voice')
    for (const [path, target] of Object.entries({ 'services/host.js': 'host.js', 'services/componentDownloads.js': 'componentDownloads.js', 'utils/meetingRecorder.js': 'meetingRecorder.js', 'utils/paidTranscribeGate.js': 'account.js', 'utils/requireAccount.js': 'account.js', 'utils/auth.js': 'account.js' })) {
      const input = `import bridge from '@/${path}'`
      const expected = `import bridge from '${normalized}/plugin-app/voice/${target}'`
      assert.equal(rewrite(input, file), expected)
      assert.equal(rewrite(input, platform.join(root, 'src/components/Panel.vue')), expected)
    }
    assert.equal(transform(platform, root, 'insight')('import review from "@/services/contractReview.js"', file), `import review from "${normalized}/plugin-app/insight/api.js"`)
    // 单价由宿主在 pluginInsightServices.js 里问，面板里不再问第二次
    assert.equal(transform(platform, root, 'insight')("import { tellPrice } from '@/utils/priceNoticeGate.js'", file), `import { tellPrice } from '${normalized}/plugin-app/insight/api.js'`)
  })
  test(label + ': ordinary source imports work without rewriting sibling directories or non-code files', () => {
    const rewrite = transform(platform, root, 'search')
    assert.equal(rewrite("import Icon from '@/components/Icon.vue'", file), `import Icon from '${normalized}/src/components/Icon.vue'`)
    for (const outside of [normalized + '-other/src/Panel.vue', normalized + '/src/style.css', '\0virtual:business-messages']) {
      assert.equal(rewrite("import api from '@/services/api.js'", outside), undefined)
    }
  })
}

test('litigation plugin includes the install translation namespace and declares its native pack', async () => {
  const root = (await import('node:url')).fileURLToPath(new URL('../../', import.meta.url))
  // Use the real loader; substitute only compilation to retain readable messages.
  const readable = new Function('__dirname', 'resolve', 'process', 'defineConfig', 'uni',
    'SUPPORTED_LOCALE_CODES', 'pathToFileURL', 'PRELUDE', 'compileMessage', 'vueSharedGate', source)(
    root, posix.resolve, { env: { AWD_BUSINESS_PLUGIN: 'litigation-visual' } }, value => value, () => ({}),
    ['zh-CN', 'en-US'], (await import('node:url')).pathToFileURL, '', JSON.stringify, vueSharedGate)
  const output = await readable.plugins[0].load('\0business-messages')
  const messages = new Function(output.replace('export default', 'return'))()
  assert.equal(messages['zh-CN'].market.install, '安装')
  assert.equal(messages['en-US'].market.install, 'Install')
  const manifest = JSON.parse(readFileSync(new URL('../../../official-plugins/litigation-visual/manifest.json', import.meta.url)))
  assert.deepEqual(manifest.packs, ['litigation-visual'])
})
