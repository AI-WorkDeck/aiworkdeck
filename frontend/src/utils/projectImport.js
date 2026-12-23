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

/** 逐个导入；返回成功的个数。失败原因就地提示。 */
async function importEach(sources, importOne) {
  let done = 0
  let lastError = null
  for (const source of sources) {
    try {
      await importOne(source)
      done++
    } catch (e) {
      lastError = e
    }
  }
  const failed = sources.length - done
  if (!failed) uni.showToast({ title: t('fileTree.importSuccessCount', { count: done }), icon: 'success' })
  else if (done) uni.showToast({ title: t('fileTree.importPartialResult', { success: done, fail: failed }), icon: 'none', duration: 2500 })
  else uni.showToast({ title: lastError.dropCode ? t('fileTree.' + lastError.dropCode) : errorText(lastError, t('fileTree.importFileFailedRetry')), icon: 'none', duration: 4000 })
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
