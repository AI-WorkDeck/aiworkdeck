// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 资源包安装失败的原因（dev-board#2137，Q 第 6 行）：按后端 PackStatus.errorCode 用界面语言说明。
// 不显示 status.error——那是后端只分中英、还夹着异常原文的排查信息，阿拉伯语界面看到的会是英文。
// 代码与后端 com.checkba.service.pack.PackFailure 对应；no_source / internal / other 与旧后端
// （没有 errorCode）一律用通用说明。tests/plugins/pack-failure-text.test.mjs 核对两边与 20 语种。
export const PACK_FAILURE_KEYS = {
  network: 'errors.packFailNetwork',
  integrity: 'errors.packFailIntegrity',
  unsupported: 'errors.packFailUnsupported',
  incompatible: 'errors.packFailIncompatible',
  disk: 'errors.packFailDisk',
  interrupted: 'errors.packFailInterrupted',
}

/** @param {Function} t $t  @param {{errorCode?: string}|null} status 后端 pack status / 组件栏一行 */
export function packFailureText(t, status) {
  const code = status && status.errorCode
  return t(PACK_FAILURE_KEYS[code] || 'errors.packFailOther')
}
