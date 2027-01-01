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

/** Display only: the root memory directory is a protocol path, never rename it for translation. */
export function vaultDisplayPath(path, t) {
  const parts = String(path || '').split('/')
  if (parts[0] === 'AI Memory' && parts.length > 1) parts[0] = t('vault.teamRules')
  parts[parts.length - 1] = parts[parts.length - 1].replace(/\.md$/i, '')
  return parts.join('/')
}

export function isSystemTeamRulesRow(row) {
  return Boolean(row && row.dir && row.path === 'AI Memory')
}

export function vaultEntryLabel(row, t) {
  return isSystemTeamRulesRow(row) ? t('vault.teamRules')
    : row.dir ? row.name : row.name.replace(/\.md$/i, '')
}

const YAML_PAIR_RE = /^([a-z_][a-z0-9_-]{0,39}):[ \t]+("[^"\n]{0,200}"|'[^'\n]{0,200}'|\[[^\]\n]{0,200}\]|[A-Za-z0-9_./@-]{1,80})(?=$|[\s\n]|…)/
const KNOWN_FM_KEY_RE = /^(?:tags|aliases|source|awd-[a-z-]+):[ \t]+/
const FM_TAIL_ATOM_RE = /^[A-Za-z0-9_."'\]/-]{1,80}$/

function consumeYamlPairs(str) {
  let rest = str.trimStart()
  let count = 0
  while (count < 20) {
    const m = YAML_PAIR_RE.exec(rest)
    if (!m) break
    rest = rest.slice(m[0].length).trimStart()
    count++
  }
  return { count, rest }
}

function findStandaloneFence(str, startIdx) {
  let idx = startIdx
  while (idx < str.length) {
    const dash = str.indexOf('---', idx)
    const dots = str.indexOf('...', idx)
    const pos = dash >= 0 && (dots < 0 || dash < dots) ? dash : dots
    if (pos < 0) return null
    const beforeOk = pos === 0 || /\s/.test(str[pos - 1])
    const afterPos = pos + 3
    const afterOk = afterPos === str.length || /\s/.test(str[afterPos])
    if (beforeOk && afterOk) return { start: pos, end: afterPos }
    idx = pos + 3
  }
  return null
}

function isYamlFrontMatterHead(head) {
  if (!head) return true
  if (FM_TAIL_ATOM_RE.test(head)) return true
  const direct = consumeYamlPairs(head)
  if (direct.count > 0 && !direct.rest) return true
  const firstSpace = head.search(/\s/)
  if (firstSpace > 0 && firstSpace <= 80) {
    const afterLead = head.slice(firstSpace).trimStart()
    const tail = consumeYamlPairs(afterLead)
    if (tail.count > 0 && !tail.rest) return true
  }
  return false
}

function stripLeadingFrontMatterSnippet(raw) {
  const s = raw.replace(/^\uFEFF/, '').trimStart()
  if (!s) return s
  if ((s.startsWith('---') || s.startsWith('...')) && (s.length === 3 || /\s/.test(s[3]))) {
    const close = findStandaloneFence(s, 3)
    if (close) return s.slice(close.end).trimStart()
    const afterOpen = s.slice(3).trimStart()
    const { count, rest } = consumeYamlPairs(afterOpen)
    if (count > 0 && (!rest || rest === '…' || rest.startsWith('#'))) {
      return rest === '…' ? '' : rest
    }
    return afterOpen
  }
  if (s.startsWith('…')) {
    const afterEllipsis = s.slice(1).trimStart()
    const close = findStandaloneFence(afterEllipsis, 0)
    if (close && isYamlFrontMatterHead(afterEllipsis.slice(0, close.start).trim())) {
      return afterEllipsis.slice(close.end).trimStart()
    }
    const { count, rest } = consumeYamlPairs(afterEllipsis)
    if (count > 0 && (!rest || rest === '…' || rest.startsWith('#') || rest.startsWith('---'))) {
      return rest === '…' ? '' : rest
    }
  }
  if (KNOWN_FM_KEY_RE.test(s)) {
    const { count, rest } = consumeYamlPairs(s)
    if (count > 0 && (!rest || rest === '…' || rest.startsWith('#') || rest.startsWith('---'))) {
      return rest === '…' ? '' : rest
    }
  }
  return s
}

/** Display only: clean raw wiki links, root AI Memory/ path, and leading YAML frontmatter in snippets/backlinks. */
export function vaultDisplaySnippet(text, t) {
  let s = String(text || '')
  if (!s) return ''
  s = stripLeadingFrontMatterSnippet(s)
  s = s.replace(/!?\[\[([^\[\]\n]+)\]\]/g, (_match, rawInner) => {
    let inner = rawInner
    const pipe = inner.indexOf('|')
    if (pipe >= 0) {
      const alias = inner.slice(pipe + 1).trim()
      if (alias) return alias
      inner = inner.slice(0, pipe)
    }
    const hash = inner.indexOf('#')
    if (hash >= 0) {
      const target = inner.slice(0, hash).trim()
      const heading = inner.slice(hash + 1).trim()
      const shown = target ? vaultDisplayPath(target, t) : ''
      return shown && heading ? `${shown} · ${heading}` : (shown || heading)
    }
    return vaultDisplayPath(inner.trim(), t)
  })
  const rules = t('vault.teamRules')
  s = s.replace(/(^|[\s"'「『“（(【\[])AI Memory\//g, `$1${rules}/`)
  s = s.replace(/(^|\s)(?:---|\.\.\.)(?=\s|$)/g, '$1').replace(/\s{2,}/g, ' ').trim()
  return s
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
  vault_changed: 'vault.errVaultChanged',
  names_not_replaced: 'vault.errNamesNotReplaced',
  system_folder: 'vault.errSystemFolder',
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
