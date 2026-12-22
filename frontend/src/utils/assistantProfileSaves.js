// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 助理「设定」自动保存的两份记录（dev-board#2588），按助理 id，比页面活得久：
// 离开那一页时保存可能还没回来，也可能没存上。回来先等它结束，没存上的字接着写。
const running = new Map()
const unsaved = new Map()

export function trackProfileSave(id, promise) {
  const key = String(id)
  running.set(key, promise)
  promise.finally(() => { if (running.get(key) === promise) running.delete(key) })
}
/** 等上一次离开时的保存结束（没有就立刻返回） */
export const profileSaveSettled = id => Promise.resolve(running.get(String(id)))

export const unsavedProfile = id => unsaved.get(String(id)) || null
/** patch 为空 = 都存上了 */
export function keepUnsavedProfile(id, patch) {
  if (patch) unsaved.set(String(id), patch)
  else unsaved.delete(String(id))
}
