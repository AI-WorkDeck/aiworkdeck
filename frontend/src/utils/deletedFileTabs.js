// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 文件移入回收站前，先把已打开、还端着未保存改动的编辑器落盘（dev-board#2024）。
// 删除之后后端拒收对回收站文件的保存（409 FILE_IN_RECYCLE_BIN）；先落盘，改动就随文件
// 进回收站，还原时一并回来。判据同 closeFile：Office 实例要 ready 且非加载失败的空白原型。

/**
 * @param {Array<number|string>} ids 将被删除的文件 id（含文件夹子孙）
 * @param {Array<object>} instances 编辑器实例（Office / 纯文本 / draw.io），各自有 file、dirty、saving、flushSave
 * @returns {Promise<string[]>} 没能落盘的文件名
 */
export async function flushEditorsForFiles(ids, instances) {
  const want = new Set((ids || []).map(String))
  const failed = []
  const seen = new Set()
  for (const inst of instances || []) {
    if (!inst || seen.has(inst) || !inst.file || !want.has(String(inst.file.id))) continue
    seen.add(inst)
    if (!(inst.dirty || inst.saving) || typeof inst.flushSave !== 'function') continue
    if ('ready' in inst && (!inst.ready || inst.docLoadFailed)) continue
    try {
      const saved = await inst.flushSave({ timeoutMs: 10000 })
      if (saved === false || inst.dirty || inst.saving) failed.push(inst.file.name || '')
    } catch (e) {
      failed.push(inst.file.name || '')
    }
  }
  return failed
}
