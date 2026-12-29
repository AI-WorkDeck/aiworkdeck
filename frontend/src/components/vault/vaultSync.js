// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 团队同步（A2）界面的纯函数：状态文案键、锁定判断、历史条目。

const STATE_KEYS = {
  off: 'vault.syncOff',
  signed_out: 'vault.syncSignedOut',
  no_access: 'vault.syncNoAccess',
  // 账户站点还没有同步接口：不是错误，界面与个人 vault 一样显示「仅存于本机」
  unavailable: 'vault.syncOff',
  paused: 'vault.syncPaused',
  syncing: 'vault.syncSyncing',
  idle: 'vault.syncIdle',
  offline: 'vault.syncOffline',
  error: 'vault.syncError',
}

export function syncStateKey(status) {
  return STATE_KEYS[(status && status.state) || 'off'] || 'vault.syncError'
}

/** 同步对这个 vault 生效吗（个人 vault、未登录时不显示暂停/历史等控件）。 */
export function syncActive(status) {
  return !!status && !['off', 'signed_out', 'no_access', 'unavailable'].includes(status.state)
}

/** 路径所在的锁定文件夹（大小写不敏感，与服务器 pathKey 一致）；不在锁内返回 null。 */
export function lockedFolderOf(path, locks) {
  const p = String(path || '').toLowerCase()
  for (const l of locks || []) {
    const f = String(l.folder || '').toLowerCase()
    if (f && (p === f || p.startsWith(f + '/'))) return l.folder
  }
  return null
}

/** The folders only AI on this computer may read, in the shape of the locks above; one that left the list still counts (dev-board#3009). */
export function localAiLocks(state) {
  return [...((state && state.folders) || []), ...((state && state.unlisted) || [])].map((folder) => ({ folder }))
}

/** 某个文件夹本身被锁（用于管理员的锁定/解锁开关）。 */
export function isFolderLocked(folder, locks) {
  const f = String(folder || '').toLowerCase()
  return (locks || []).some((l) => String(l.folder || '').toLowerCase() === f)
}

const OP_KEYS = { create: 'vault.opCreate', update: 'vault.opUpdate', rename: 'vault.opRename', delete: 'vault.opDelete' }

/** 历史条目 → { id, opKey, author, time, revertOf, restorable }。当前头修订不可「恢复到此版本」。 */
export function historyRows(revisions) {
  return (revisions || []).map((r, i) => ({
    id: r.id,
    opKey: r.revertOf ? 'vault.opRevert' : OP_KEYS[r.op] || 'vault.opUpdate',
    author: r.authorName || r.authorId || '',
    time: r.createdAt || '',
    path: r.path,
    restorable: i > 0 && !r.deleted,
  }))
}
