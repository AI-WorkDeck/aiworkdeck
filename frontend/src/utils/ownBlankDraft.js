// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// ownBlankDraft.js — 这份 Word 是不是「当前用户自己从空白新建的稿」（dev-board#1910）。
//
// 修订默认开（docs/AI_EDITOR_PRIMITIVES.md §2 原则 4）只有这一个例外：律师从零起草，自己打的字不该是
// 插入修订（发出前还得先「全部接受」）。判据两条都要：后端在「新建空白」时记了 metaJson.origin=blank
// （ProjectFileController.createFile，上传 / 导入 / 截图都不记），且文件的创建者就是当前用户——
// 同事建的空白稿到我这里仍是「别人来的文档」，修订照开。AI 改稿不靠这个判据，worker 派发层逐条开修订。
// 零依赖纯函数，node --test 直接跑（tests/lowa-unit/own-blank-draft.test.mjs）。

export function blankDraftOrigin(file) {
  const raw = file && file.metaJson
  if (!raw) return false
  try {
    const meta = typeof raw === 'string' ? JSON.parse(raw) : raw
    return !!meta && meta.origin === 'blank'
  } catch (e) {
    return false
  }
}

export function isOwnBlankDraft(file, currentUserId) {
  if (!file || currentUserId == null || currentUserId === '' || file.userId == null) return false
  return blankDraftOrigin(file) && String(file.userId) === String(currentUserId)
}

// load_document 的附加参数：自己的空白稿不开修订；其余不传（worker 默认开）。
export function draftLoadOptions(file, currentUserId) {
  return isOwnBlankDraft(file, currentUserId) ? { recordChanges: false } : {}
}

// 当前用户 id：先读本地缓存，没有（桌面 local-mode 免登不写缓存）再问一次 /api/auth/me。拿不到就 null（按别人的文档处理）。
export async function resolveCurrentUserId({ readCached, fetchRemote }) {
  try {
    const cached = readCached && readCached()
    if (cached && cached.id != null) return cached.id
  } catch (e) {}
  try {
    const remote = fetchRemote && await fetchRemote()
    if (remote && remote.id != null) return remote.id
  } catch (e) {}
  return null
}
