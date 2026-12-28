// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import path from 'node:path'
import gate from './check-vue-shared.cjs'

export function vueSharedGate() {
  let outDir
  return {
    name: 'vue-shared-parity-gate',
    // This is the browser H5 contract, not the separate SSR / mini-program runtime.
    apply(config, { command }) {
      return command === 'build' && (!process.env.UNI_PLATFORM || process.env.UNI_PLATFORM === 'h5')
        && !process.env.UNI_SSR_CLIENT && !process.env.UNI_SSR_SERVER && !config.build?.ssr
    },
    configResolved(config) { outDir = path.resolve(config.root, config.build.outDir) },
    writeBundle() { gate.checkVueSharedDist(outDir) },
  }
}
