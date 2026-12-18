// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 导出 PDF 的「另存为」默认目录与完成回报（v0.49.0 BUG-34）。
//
// 病灶一：will-download 只给了裸文件名，对话框开在系统「上次用过的目录」，而不是
// 这份文档所在的项目目录。渲染层导出前经 fs:setNextExportSource 报一次**源文件的
// 绝对路径**，这里用平台自己的 path.dirname 取目录——第一版在渲染层用 `/` 正则
// 截目录，Windows 的 `C:\\案件\\合同.docx` 一个 `/` 都没有，截出来的是整条文件路径。
//
// 病灶二：成功提示在 a[download].click() 之后立刻弹，那一刻存盘对话框才刚打开，
// 1.5 秒的 toast 在用户选目录时就消失了，取消了也照样说「已导出」。现在按下载项的
// done 事件回报渲染层（checkba:download-done），渲染层只在 completed 时提示。
//
// 插件导出（files.download，表格化审阅 film round 1 #14）：同一条另存为链路再加两件事。
// 一是默认目录落在当前项目文件夹（渲染层报**项目根目录**，主进程核实它确是已存在的目录，
// 且只用于文件名对得上的那一次下载）；二是存完给「打开 / 在访达中显示」——只认本进程
// 亲眼看到 completed 的存盘路径，渲染层不能借这两个动作打开或高亮任意路径。
const path = require('path')

/**
 * 另存为的默认路径。优先级：复敏映射固定目录 > 导出源文件所在目录 > 插件导出的项目目录 > 裸文件名（系统默认目录）。
 * @param {{ filename: string, recoveryPath?: string|null, sourceFilePath?: string|null,
 *           downloadFolder?: { dir: string, filename: string }|null }} opts
 * @param {typeof path} [p] 路径实现（测试里传 path.win32 验 Windows 路径）
 */
function exportDefaultPath({ filename, recoveryPath, sourceFilePath, downloadFolder } = {}, p = path) {
  if (recoveryPath) return recoveryPath
  const name = String(filename || '')
  // 源目录只属于导出 PDF 的那次下载；失败残留的槽位不能让别的下载（zip/图片）跟着落到这里
  if (typeof sourceFilePath === 'string' && sourceFilePath && /\.pdf$/i.test(name) && p.isAbsolute(sourceFilePath)) {
    const dir = p.dirname(sourceFilePath)
    if (dir && dir !== sourceFilePath) return p.join(dir, p.basename(name))
  }
  // 项目目录只给报它的那一次下载（文件名逐字相同），别的下载照旧开在系统默认目录
  const folder = downloadFolder && typeof downloadFolder === 'object' ? downloadFolder : null
  if (folder && typeof folder.dir === 'string' && folder.dir && p.isAbsolute(folder.dir) && name && folder.filename === name) {
    return p.join(folder.dir, p.basename(name))
  }
  return name
}

// 存完可以「打开」的类型：只有导出链路自己产出的办公文件与 PDF。用户在对话框里改成别的
// 扩展名（.command / .app …）时不替他执行，只给「在访达中显示」。
const OPENABLE_EXTENSIONS = new Set(['.xlsx', '.docx', '.csv', '.pdf'])
const SAVED_LIMIT = 50
const savedDownloads = []

function savedKey(filePath, p = path) {
  return typeof filePath === 'string' && filePath && p.isAbsolute(filePath) ? p.resolve(filePath) : ''
}

/** 记下一次真正存完（completed）的路径。只有这里记过的路径才能被打开或高亮。 */
function rememberSavedDownload(filePath, p = path) {
  const key = savedKey(filePath, p)
  if (!key) return
  const at = savedDownloads.indexOf(key)
  if (at >= 0) savedDownloads.splice(at, 1)
  savedDownloads.push(key)
  if (savedDownloads.length > SAVED_LIMIT) savedDownloads.shift()
}

function isSavedDownload(filePath, p = path) {
  const key = savedKey(filePath, p)
  return !!key && savedDownloads.includes(key)
}

/**
 * 「打开 / 在访达中显示」刚存好的文件。返回 { ok, reason? }。
 * @param {'open'|'reveal'} action
 * @param {string} filePath 渲染层转交的 download-done 回报里的 savePath
 * @param {{ shell: { openPath: Function, showItemInFolder: Function }, statSync?: Function }} deps
 */
async function actOnSavedDownload(action, filePath, { shell, statSync = require('fs').statSync } = {}, p = path) {
  if (action !== 'open' && action !== 'reveal') return { ok: false, reason: 'bad-action' }
  if (!isSavedDownload(filePath, p)) return { ok: false, reason: 'unknown-path' }
  const key = p.resolve(filePath)
  let info = null
  try { info = statSync(key) } catch (e) { return { ok: false, reason: 'not-found' } }
  if (!info || !info.isFile()) return { ok: false, reason: 'not-found' }
  if (action === 'reveal') {
    shell.showItemInFolder(key)
    return { ok: true }
  }
  if (!OPENABLE_EXTENSIONS.has(p.extname(key).toLowerCase())) return { ok: false, reason: 'not-openable' }
  const error = await shell.openPath(key)
  return error ? { ok: false, reason: 'open-failed' } : { ok: true }
}

/** 下载项结束时回报给发起下载的那个页面。state: 'completed' | 'cancelled' | 'interrupted'。 */
function reportDownloadDone(item, webContents) {
  if (!item || typeof item.once !== 'function') return
  item.once('done', (_e, state) => {
    if (state === 'completed') {
      try { rememberSavedDownload(typeof item.getSavePath === 'function' ? item.getSavePath() : '') } catch (e) { /* ignore */ }
    }
    try {
      if (!webContents || (typeof webContents.isDestroyed === 'function' && webContents.isDestroyed())) return
      webContents.send('checkba:download-done', {
        filename: item.getFilename(),
        savePath: typeof item.getSavePath === 'function' ? item.getSavePath() : '',
        state,
      })
    } catch (e) { /* 窗口已关：没人等这条回报 */ }
  })
}

module.exports = { exportDefaultPath, reportDownloadDone, rememberSavedDownload, isSavedDownload, actOnSavedDownload }
