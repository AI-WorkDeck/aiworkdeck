// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

export function resolveMemoryLink(currentPath, rawHref, knownPaths = []) {
  if (!rawHref || typeof rawHref !== 'string') return null
  let href
  try {
    href = decodeURIComponent(rawHref.trim())
  } catch (e) {
    return null
  }
  href = href.split('#', 1)[0].split('?', 1)[0]
  if (!href || href.startsWith('/') || href.startsWith('\\') || href.includes('\\')) return null
  if (/^[a-z][a-z0-9+.-]*:/i.test(href)) return null

  const base = String(currentPath || '').split('/').slice(0, -1).filter(Boolean)
  for (const segment of href.split('/')) {
    if (!segment || segment === '.') continue
    if (segment === '..') {
      if (!base.length) return null
      base.pop()
      continue
    }
    if (segment.includes('\0')) return null
    base.push(segment)
  }
  const resolved = base.join('/')
  if (!resolved.toLowerCase().endsWith('.md')) return null
  return knownPaths.includes(resolved) ? resolved : null
}

export function markdownFileLinks(content, currentPath, knownPaths = []) {
  const links = []
  const seen = new Set()
  const linkPattern = /(!?)\[([^\]]+)\]\(([^)\s]+)(?:\s+["'][^"']*["'])?\)/g
  let match
  while ((match = linkPattern.exec(String(content || ''))) !== null) {
    if (match[1] === '!') continue
    const path = resolveMemoryLink(currentPath, match[3], knownPaths)
    if (!path || seen.has(path)) continue
    seen.add(path)
    links.push({ label: match[2].trim() || path, path })
  }
  return links
}

// remember.md carries a block the server rebuilds on every save (MemoryDocumentService
// replaceManagedLinks): the topic list between these markers. The editor hides it, so the
// user cannot break the markers, and puts it back where it was before saving (patrol 1201-2255).
const MANAGED_START = '<!-- memory-topics:start -->'
const MANAGED_END = '<!-- memory-topics:end -->'

export function splitManagedBlock(content) {
  const text = String(content || '')
  const start = text.indexOf(MANAGED_START)
  const end = start < 0 ? -1 : text.indexOf(MANAGED_END, start)
  if (end < 0) return { text, block: null }
  const blockEnd = end + MANAGED_END.length
  const before = text.slice(0, start)
  let after = text.slice(blockEnd)
  let block = text.slice(start, blockEnd)
  if (after.startsWith('\n')) { block += '\n'; after = after.slice(1) }
  return { text: before + after, block, before }
}

// Inverse of splitManagedBlock: unchanged text round-trips byte for byte. If the user edited
// the text in front of the block, it goes to the end, where the server would put it anyway.
export function joinManagedBlock(text, split) {
  const value = String(text || '')
  if (!split || !split.block) return value
  if (value.startsWith(split.before)) return split.before + split.block + value.slice(split.before.length)
  return (value.endsWith('\n') || !value ? value : value + '\n') + '\n' + split.block
}

// Unavailable tabs report a machine code; text that isn't a code (e.g. from the shared memory
// service) is shown as given. Every code the backend's MemoryDocumentService / RemoteMemoryOrganizationGateway puts on an unavailable tab
// (tests/ai-alignment/memory-reason-codes.test.mjs keeps the two sides in step; dev-board#2139).
export const REASON_KEYS = {
  no_team: 'team.memoryNoTeam',
  no_firm: 'team.memoryNoFirm',
  no_project: 'team.memoryReasonNoProject',
  project_forbidden: 'team.memoryReasonProjectForbidden',
  project_ownerless: 'team.memoryReasonProjectOwnerless',
  team_unavailable: 'team.memoryReasonTemporarilyUnavailable',
  firm_unavailable: 'team.memoryReasonTemporarilyUnavailable',
  shared_unavailable: 'team.memoryReasonTemporarilyUnavailable',
  not_connected: 'team.memoryReasonNotConnected',
  shared_unconfigured: 'team.memoryReasonSharedUnconfigured',
  not_bound: 'team.memoryReasonNotBound',
}
export function memoryReasonText(t, reason, fallbackKey) {
  if (!reason) return t(fallbackKey)
  if (REASON_KEYS[reason]) return t(REASON_KEYS[reason])
  return /^[a-z0-9_]+$/.test(reason) ? t(fallbackKey) : reason
}
