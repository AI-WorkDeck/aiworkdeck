// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Team Vault 内置公开合同模板库纯函数（dev-board#2563）：筛选、分组、本地化显示与导入状态归并。
// 零 Vue 依赖，node --test 直接运行。

export function isZhLocale(locale) {
  return /^zh\b/i.test(String(locale || ''))
}

export function templateTitle(item, locale) {
  if (!item) return ''
  return isZhLocale(locale) ? (item.titleZh || item.title || '') : (item.title || item.titleZh || '')
}

export function templateSummary(item, locale) {
  if (!item) return ''
  return isZhLocale(locale) ? (item.summaryZh || item.summary || '') : (item.summary || item.summaryZh || '')
}

export function publisherDisplayName(pub, locale) {
  if (!pub) return ''
  return isZhLocale(locale) ? (pub.nameZh || pub.name || '') : (pub.name || pub.nameZh || '')
}

export function publisherNotice(pub, locale) {
  if (!pub) return ''
  return isZhLocale(locale) ? (pub.noticeZh || pub.notice || '') : (pub.notice || pub.noticeZh || '')
}

export function formatFileSize(bytes) {
  const n = Number(bytes) || 0
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${Math.max(1, Math.round(n / 1024))} KB`
  return `${(n / (1024 * 1024)).toFixed(1)} MB`
}

export function isOpenableVaultDocument(path) {
  return /\.(docx?|pdf)$/i.test(String(path || ''))
}

/**
 * 按法域和关键词筛选模板，并按发布方分组。
 * 中文界面下优先展示中国公开示范文本，其余语言优先展示国际公开模板。
 */
export function filterAndGroupTemplates(catalog, { jurisdiction = 'all', query = '', locale = 'en-US' } = {}) {
  const publishers = Array.isArray(catalog && catalog.publishers) ? catalog.publishers : []
  const templates = Array.isArray(catalog && catalog.templates) ? catalog.templates : []
  const pubMap = new Map(publishers.map((p) => [p.id, p]))
  const q = String(query || '').trim().toLowerCase()

  const filtered = templates.filter((item) => {
    if (jurisdiction && jurisdiction !== 'all' && item.jurisdiction !== jurisdiction) return false
    if (!q) return true
    const haystack = [
      item.title, item.titleZh, item.summary, item.summaryZh,
      item.publisher, item.category, item.filename, item.authority,
    ].filter(Boolean).join(' ').toLowerCase()
    return haystack.includes(q)
  })

  const grouped = new Map()
  for (const item of filtered) {
    if (!grouped.has(item.publisherId)) grouped.set(item.publisherId, [])
    grouped.get(item.publisherId).push(item)
  }

  const preferCn = isZhLocale(locale)
  const orderedPublishers = publishers.slice().sort((a, b) => {
    const rank = (j) => (preferCn ? (j === 'cn' ? 0 : 1) : (j === 'intl' ? 0 : 1))
    return rank(a.jurisdiction) - rank(b.jurisdiction)
  })

  const groups = []
  for (const pub of orderedPublishers) {
    const items = grouped.get(pub.id)
    if (items && items.length) {
      groups.push({ publisher: pub, items })
    }
  }
  return groups
}

/** 根据后端单次或批量导入回包更新每个模板的行内状态映射（不可变返回新对象）。 */
export function applyImportResults(prevMap, results) {
  const next = { ...(prevMap || {}) }
  for (const r of Array.isArray(results) ? results : []) {
    if (!r || !r.id) continue
    if (r.status === 'failed') {
      next[r.id] = { status: 'failed', error: r.error || 'io_error' }
    } else {
      next[r.id] = {
        status: r.status || 'imported',
        path: r.path || '',
        absPath: r.absPath || '',
      }
    }
  }
  return next
}

/** 初始化目录时，把后端 detectExistingImports 查出的已存在路径同步进状态表。 */
export function seedImportedState(importedPaths) {
  const next = {}
  if (!importedPaths || typeof importedPaths !== 'object') return next
  for (const [id, relPath] of Object.entries(importedPaths)) {
    if (relPath) next[id] = { status: 'existing', path: relPath, absPath: '' }
  }
  return next
}
