// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 团队 vault 树与报错的纯函数（无 Vue 依赖，node --test 可直接跑）。

/** 「只用本机 AI」的名单：由程序维护，树里不列，免得被当成杂物删掉。 */
const LOCAL_AI_LIST = 'awd-local-ai-folders.json'

/** 扁平条目（后端 /api/vault/tree，按路径排序）→ 可见行：文件夹在前、折叠的子孙隐藏。 */
export function buildVaultRows(entries, collapsed = {}) {
  const list = Array.isArray(entries) ? entries : []
  const children = new Map()
  for (const e of list) {
    if (e.path === LOCAL_AI_LIST) continue
    const parent = e.path.includes('/') ? e.path.slice(0, e.path.lastIndexOf('/')) : ''
    if (!children.has(parent)) children.set(parent, [])
    children.get(parent).push(e)
  }
  const rows = []
  const visit = (parent, depth) => {
    const kids = (children.get(parent) || []).slice().sort((a, b) =>
      (a.dir === b.dir ? 0 : a.dir ? -1 : 1) || a.name.localeCompare(b.name, undefined, { sensitivity: 'base', numeric: true }))
    for (const k of kids) {
      rows.push({ ...k, depth })
      if (k.dir && !collapsed[k.path]) visit(k.path, depth + 1)
    }
  }
  visit('', 0)
  return rows
}

/** 用户输入的笔记名 → 文件名：补 .md，去掉路径分隔符。 */
export function noteFileName(name) {
  const base = String(name || '').trim().replace(/[\\/]/g, '-')
  return /\.md$/i.test(base) ? base : `${base}.md`
}

const ERROR_KEYS = {
  conflict: 'vault.errConflict',
  exists: 'vault.errExists',
  not_found: 'vault.errNotFound',
  invalid_path: 'vault.errInvalidPath',
  invalid_name: 'vault.errInvalidName',
  not_note: 'vault.errNotNote',
  too_large: 'vault.errTooLarge',
  not_directory: 'vault.errNotDirectory',
  forbidden: 'vault.errForbidden',
  unavailable: 'vault.errUnavailable',
  not_utf8: 'vault.errNotUtf8',
  forbidden_location: 'vault.errForbiddenLocation',
  invalid_request: 'vault.errGeneric',
  folder_locked: 'vault.errLocked',
  offline: 'vault.errOffline',
  sync_unavailable: 'vault.errSyncUnavailable',
  self_check: 'vault.errSelfCheck',
  names_not_replaced: 'vault.errNamesNotReplaced',
  local_ai_memory_folder: 'vault.errLocalAiMemory',
  local_ai_list_unreadable: 'vault.errLocalAiList',
}

/** 后端机器码 → 本地化文案；未知码回落到通用失败。 */
export function vaultErrorText(err, t) {
  const code = err && err.data && err.data.error
  return t(ERROR_KEYS[code] || 'vault.errGeneric')
}

/** AI 回答存为笔记时的默认名：第一行非空文字（去掉 Markdown 标记），截到 40 字。 */
export function vaultNoteNameFromMarkdown(markdown) {
  const line = String(markdown || '').split('\n').map((l) => l.trim()).find((l) => l && !/^(```|---|\|)/.test(l)) || ''
  const plain = line.replace(/^#+\s*/, '').replace(/[*_`>#\[\]]/g, '').replace(/[\\/:*?"<>|]/g, ' ').trim()
  return plain.length > 40 ? plain.slice(0, 40).trim() : plain
}

/** 去掉正文开头的空行（仅含空格/制表符的空行，保留首行非空正文前的缩进，dev-board#2018）。 */
export function stripLeadingBlankLines(markdown) {
  const s = String(markdown == null ? '' : markdown)
  let i = 0
  const n = s.length
  while (i < n) {
    let j = i
    while (j < n && (s[j] === ' ' || s[j] === '\t')) j++
    if (j < n && s[j] === '\r') j++
    if (j < n && s[j] === '\n') i = j + 1
    else break
  }
  return i === 0 ? s : s.slice(i)
}
