// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 把本机文件放进项目根目录（项目概览的投放区与「选择文件」，dev-board#2641）。
//
// 与资源管理器拖入是同一条链路：captureDroppedFiles / importDroppedFile 取来源（含无路径 File 的
// 字节暂存、macOS 权限引导），落盘只走 POST /files/import-local，由后端复制并展开目录。
// 提示文案也用同一组 fileTree.*。单独成模块是因为左栏收起时资源管理器没有挂载，
// 不能像暂存区那样借它的方法。
import { host } from '@/services/host.js'
import { importLocalFile } from '@/services/api.js'
import { importDroppedFile } from '@/utils/fileTreeExternalDrop.js'
import { errorText } from '@/utils/errorToast.js'
import { t } from '@/i18n'

/** 提示里最多点名几份 */
const NAMED = 3
/** source：拖进来的 File，或选择框给的本机路径 */
const nameOf = (source) => String((source && source.name) || source).split(/[\\/]/).pop()
const reasonOf = (error) => (error.dropCode ? t('fileTree.' + error.dropCode) : errorText(error, t('fileTree.importFileFailedRetry')))

/** 逐个导入；返回成功的个数。失败原因就地提示：只有一部分没进来时，写明是哪几份、为什么。 */
async function importEach(sources, importOne) {
  let done = 0
  const lost = []
  for (const source of sources) {
    try {
      await importOne(source)
      done++
    } catch (e) {
      lost.push({ name: nameOf(source), error: e })
    }
  }
  const failed = lost.length
  if (!failed) uni.showToast({ title: t('fileTree.importSuccessCount', { count: done }), icon: 'success' })
  else if (done) {
    const lines = lost.slice(0, NAMED).map(({ name, error }) => t('fileTree.importFailedItem', { name, reason: reasonOf(error) }))
    if (failed > NAMED) lines.push(t('fileTree.importFailedMore', { count: failed }))
    uni.showToast({ title: [t('fileTree.importPartialResult', { success: done, fail: failed }), ...lines].join('\n'), icon: 'none', duration: 8000 })
  } else uni.showToast({ title: reasonOf(lost[failed - 1].error), icon: 'none', duration: 4000 })
  return done
}

/** files 来自 drop 同步阶段的 captureDroppedFiles。 */
export function importDroppedFiles(projectId, files) {
  return importEach(files, (file) => importDroppedFile(file, host.fs, (path) => importLocalFile(projectId, path, null)))
}

let choosing = false

/** 系统文件选择框 → 导入。onStart 在用户选定之后、开始复制之前调用；取消时什么都不做。 */
export async function chooseAndImportFiles(projectId, onStart = () => {}) {
  if (!host.fs || !host.fs.showOpenDialog) {
    uni.showToast({ title: t('fileTree.importDesktopOnly'), icon: 'none' })
    return 0
  }
  if (choosing) return 0 // 连点两下不开两个选择框，同一批文件不导两遍
  choosing = true
  let res
  try {
    res = await host.fs.showOpenDialog({ properties: ['openFile', 'multiSelections'] })
  } finally {
    choosing = false
  }
  const paths = (res && !res.canceled && res.filePaths) || []
  if (!paths.length) return 0
  onStart()
  return importEach(paths, (path) => importLocalFile(projectId, path, null))
}
