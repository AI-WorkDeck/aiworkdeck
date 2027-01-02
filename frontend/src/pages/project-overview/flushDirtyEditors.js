// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 离开工作台前把还没落盘的编辑器内容存下来。
//
// 病灶：自动保存是防抖的，用户敲完最后一个字到真正落盘之间有一段窗口。
// closeFile / evictLibreInstance 都会先 await flushSave 再拆实例，但**离开整个页面**
// 的三条路（切项目 / 返回项目列表 / 退出登录）走的是 uni.reLaunch，页面组件树直接销毁，
// 一次 flush 都没有。LibreOfficeEditor 的 beforeUnmount 自己写着「export 需要活的
// webview，从这里保存已经太晚」——所以 Office 文档那几秒的改动**静默丢失，且无任何提示**。
//
// 刻意做成不带 @/ 别名的纯函数：既能被 project-overview.vue 直接用，也能在 node:test 里
// 真跑一遍（本目录其余模块都 import 了 @/ 别名，测不动）。

import { saveWithin, CLOSE_MAX_MS } from '../../utils/engineWatch.js'

// An editor that comes last, or that the user already chose to leave unsaved, still gets this long.
const LEAST_MS = 3000

/**
 * 逐个 flush 还脏的编辑器实例。
 *
 * 判据与 closeFile 保持一致：
 * - Office 文档（LibreOfficeEditor）要求 ready 且非 docLoadFailed——加载失败的实例画布是
 *   空白原型，保存会拿空白覆盖真文件（同 evictLibreInstance 的取舍）；
 * - 纯文本（PlainTextEditor）与 draw.io（DrawioEditor，dev-board#992）只要求有 file——两者同一个
 *   flushSave()/dirty/saving 契约，第二个参数可以传一组实例表（[_plainTextRefs, _drawioRefs]）。
 *
 * 单个实例保存失败不许拖累其它实例：逐个 try/catch，全部尝试完才返回。
 *
 * @param {object} libreRefs      形如 { 'left:123': inst }，来自 project-overview 的 _libreRefs
 * @param {object|object[]} plainTextRefs  形如 { left: inst, right: inst }，来自 _plainTextRefs；
 *                                       也可以是这类表的数组（加上 _drawioRefs）
 * @returns {Promise<{flushed: number, failed: number, copyOnly?: true}>} copyOnly: every editor counted as failed has
 *   all its edits in a copy (dev-board#2775); the file itself was not written, so it still counts as failed
 */
// unsaved: a Set that receives the editors that could not be saved, for a caller that names them.
// final: the editors are about to go (leaving the workbench, logging out, quitting); a PPT text still being edited is
// ended so its text is saved (LibreOfficeEditor.settleEngineInput).
// A clean editor waiting to reload the file from disk (version restore, checkpoint) has nothing of its own to save;
// its flushSave answers false by design. Same exemption as before #2657.
export function reloadPendingClean(inst) {
  return !!(inst && inst._pendingReload && !inst.dirty && !inst.saving)
}

// untold: a Set that receives the editors whose engine stopped with words that may be missing, which the user has not seen
// yet (dev-board#3178). Nothing is left to save for them, so they are not failed: the caller tells the user before leaving.
// withinMs: the time all of them have together; given: editors the user chose to leave unsaved (quitting, dev-board#3178).
export async function flushDirtyEditors(libreRefs, plainTextRefs, { timeoutMs = 10000, final = false, unsaved: failed = new Set(),
  withinMs = 0, given, untold } = {}) {
  const end = withinMs > 0 ? Date.now() + withinMs : Infinity
  const textLike = () => [].concat(plainTextRefs || []).flatMap(refs => Object.values(refs || {}))
  let flushed = 0
  const late = new Set() // no answer in time: what was typed last may be in no copy either

  const attempt = async (inst) => {
    const maxMs = given?.has(inst) ? LEAST_MS : Math.min(CLOSE_MAX_MS, Math.max(LEAST_MS, end - Date.now()))
    const { saved, timedOut } = await saveWithin(inst, { timeoutMs, final }, { maxMs })
    if (timedOut) late.add(inst)
    if (!saved || inst.dirty || inst.saving) failed.add(inst)
    else flushed++
  }

  // Office editors are flushed even when they look clean: a change the engine has made but not yet reported here
  // (a click that commits Excel or PPT typing just before quitting) is picked up by flushSave's round trip (#2657).
  for (const inst of Object.values(libreRefs || {})) {
    if (inst && inst.ready && !inst.docLoadFailed && inst.file && typeof inst.flushSave === 'function'
        && !reloadPendingClean(inst)) {
      await attempt(inst)
    }
  }

  for (const inst of textLike()) {
    if (inst && inst.file && (inst.dirty || inst.saving) && typeof inst.flushSave === 'function') {
      await attempt(inst)
    }
  }

  // 前面的实例保存完后，用户仍可能在等待另一实例时编辑；也可能有新实例注册。
  // 离开前同步重读当前注册表，不能用逐项保存时的旧状态放行导航。
  for (const inst of Object.values(libreRefs || {})) {
    if (inst && inst.ready && !inst.docLoadFailed && inst.file && (inst.dirty || inst.saving)) failed.add(inst)
  }
  for (const inst of textLike()) {
    if (inst && inst.file && (inst.dirty || inst.saving)) failed.add(inst)
  }
  if (untold) for (const inst of Object.values(libreRefs || {})) if (inst?.file && inst.untoldLoss?.()) untold.add(inst)
  const copyOnly = failed.size > 0 && [...failed].every(inst => inst.savedCopyName && !inst.saving && !late.has(inst))
  return { flushed, failed: failed.size, ...(copyOnly ? { copyOnly } : {}) }
}
