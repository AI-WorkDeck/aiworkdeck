// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 宿主替插件下载文件（files.download，表格化审阅 film round 1 #14）。
//
// 桌面端 a[download] 会弹「另存为」：桥若在 click() 之后立刻回复，插件就在对话框还开着时
// 提示「已开始下载」，用户取消了也照样这么说。这里先报项目目录（对话框默认开在项目文件夹），
// 再订阅下载完成回报、click，等对话框有了结果才把结局交回调用方。
// 浏览器版没有这条回报：浏览器自己的下载栏就是反馈，立刻回 started，不声称「已保存到」。
import { watchDownloadDone } from './downloadDone.js'

// 插件 SDK 的桥调用默认 60 秒超时：用户在对话框里停得更久时先回 pending，
// 结局仍经 onSettled 交给宿主提示，不让插件那一侧报「超时」。
export const DOWNLOAD_REPLY_MS = 50 * 1000

/**
 * @param {{ fs: any, name: string, click: () => void, resolveFolder?: (() => Promise<string|null>)|null,
 *           onSettled?: (outcome: { state: string, savePath?: string }) => void, replyWithinMs?: number }} opts
 * @returns {Promise<{ state: 'started'|'completed'|'cancelled'|'interrupted'|'pending', savePath?: string }>}
 */
export async function runHostDownload({ fs, name, click, resolveFolder = null, onSettled = null, replyWithinMs = DOWNLOAD_REPLY_MS }) {
  const desktop = !!(fs && typeof fs.onDownloadDone === 'function')
  // 主进程为这次下载登记一条并回 token：完成回报按 token 认领，同名的并发下载、中间插进来的别的下载都不会串
  // （review-2409 #8）。拿不到项目目录照样登记，对话框退回系统默认目录，不阻塞下载
  let token = null
  if (desktop && typeof fs.setNextDownloadFolder === 'function') {
    let dir = ''
    try {
      const d = typeof resolveFolder === 'function' ? await resolveFolder() : null
      if (typeof d === 'string') dir = d
    } catch (e) { /* ignore */ }
    try {
      const r = await fs.setNextDownloadFolder(dir, name)
      if (r && typeof r.token === 'string' && r.token) token = r.token
    } catch (e) { /* ignore */ }
  }
  // 先订阅再 click，否则快的时候会错过回报
  const done = desktop ? watchDownloadDone(fs, name, { token }) : null
  click()
  if (!done) return { state: 'started' }
  // 回报超时（30 分钟没结果）：不知道结局，按「已发起」算，不提示保存成功
  const settled = done.then(r => (r ? { state: r.state || 'started', savePath: r.savePath || '' } : { state: 'started' }))
  const report = outcome => { if (typeof onSettled === 'function') { try { onSettled(outcome) } catch (e) { /* ignore */ } } }
  let timer = null
  const early = await Promise.race([settled, new Promise(resolve => { timer = setTimeout(() => resolve(null), replyWithinMs) })])
  clearTimeout(timer)
  if (early) { report(early); return early }
  settled.then(report)
  return { state: 'pending' }
}
