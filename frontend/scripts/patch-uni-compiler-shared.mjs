// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// uni's global CJS alias must respect the Vue 3.4 compiler's makeMap(str, true).
// This also covers uni's vendored lib/@vue/compiler-{core,sfc} copies (#2924).
import fs from 'node:fs'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import path from 'node:path'

const require = createRequire(import.meta.url)
export function patchUniCompilerShared(file = require.resolve('@dcloudio/uni-cli-shared/dist/hbx/alias.js')) {
  const source = fs.readFileSync(file, 'utf8')
  const before = "'@vue/shared': require.resolve('@vue/shared'),"
  const marker = '// AWD compiler shared isolation (#2924)'
  if (source.includes(marker)) {
    if (source.split(marker).length !== 2 || source.includes(before)) throw new Error('Unexpected uni compiler alias patch')
    return
  }
  const anchor = 'function initModuleAlias() {'
  if (source.split(before).length !== 2 || source.split(anchor).length !== 2) throw new Error('Review upstream uni compiler alias anchors')
  // Capture paths before initModuleAlias mutates Node resolution; repeated init is safe.
  const setup = `${marker}
const awdRuntimeShared = require.resolve('@vue/shared');
const awdCompilerShared = require.resolve('@vue/shared', {
    paths: [path_1.default.dirname(require.resolve('@vue/compiler-dom'))],
});
`
  const replacement = String.raw`'@vue/shared': (fromPath) => {
                const compiler = typeof fromPath === 'string' && fromPath.match(/^(.+[\\/]@vue[\\/]compiler-(?:core|dom|sfc|ssr))[\\/]/);
                return compiler && JSON.parse(fs_1.default.readFileSync(path_1.default.join(compiler[1], 'package.json'), 'utf8')).version === '3.4.21'
                    ? awdCompilerShared : awdRuntimeShared;
            },`
  fs.writeFileSync(file, source.replace(anchor, setup + anchor).replace(before, replacement))
}
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) patchUniCompilerShared()
