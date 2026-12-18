// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「在一批文件里查条款」（dev-board#2460 方案 B 流程二）的纯逻辑：
// 范围卡的预估与发给模型的话，以及把 review_files 的回执拆成每份一行的核查表。

const REVIEW_TOOL = /^\s*review_files\s*\(/
const HIT = /^\d+\.\s+(.+?)\s+\(fileId=([^)]+)\)(.*)$/
const UNREAD = /^-\s+(.+?)\s+\(fileId=([^)]+)\)[：:]\s*(.*)$/
const UNVERIFIED = /（摘录未能在原文中逐字找到[^）]*）/

/** 实测（200 份约 160 秒，dev-board#2467）：每份约 0.7 秒，另有约 20 秒起步。 */
export function estimateMinutes(count) {
  const seconds = 20 + 0.7 * Math.max(0, Number(count) || 0)
  return Math.max(1, Math.round(seconds / 60))
}

/** 范围卡的「只看某个文件夹」：顶层文件夹里名字像合同的优先，否则取文件最多的；和全部一样多就不给。 */
export function suggestFolder(tree = []) {
  const files = tree.filter(f => f && !f.isFolder)
  const tops = tree.filter(f => f && f.isFolder && (f.parentId == null || f.parentId === ''))
  if (!tops.length) return null
  const byId = new Map(tree.map(f => [String(f.id), f]))
  const topOf = (f) => {
    let cur = f
    for (let i = 0; i < 64 && cur && cur.parentId != null && cur.parentId !== ''; i++) {
      const parent = byId.get(String(cur.parentId))
      if (!parent) return null
      if (parent.parentId == null || parent.parentId === '') return parent
      cur = parent
    }
    return null
  }
  const counts = new Map()
  for (const f of files) {
    const top = topOf(f)
    if (top) counts.set(String(top.id), (counts.get(String(top.id)) || 0) + 1)
  }
  const ranked = tops
    .map(f => ({ name: f.name, count: counts.get(String(f.id)) || 0, contract: /合同|协议|contract|agreement/i.test(f.name) }))
    .filter(f => f.count > 0 && f.count < files.length)
    .sort((a, b) => (b.contract - a.contract) || (b.count - a.count))
  return ranked[0] || null
}

/** 发给模型的话（气泡里只显示 display）。scope：{ count } 全部 / { folder, count } 一个文件夹 / { quick: true } 只搜关键词。 */
export function batchMessage(t, question, scope) {
  const q = String(question || '').trim()
  if (scope.quick) return { prompt: t('chat.batchQuickPrompt', { question: q }), display: t('chat.batchQuickDisplay', { question: q }) }
  if (scope.folder) {
    return {
      prompt: t('chat.batchFolderPrompt', { question: q, folder: scope.folder }),
      display: t('chat.batchFolderDisplay', { question: q, folder: scope.folder, count: scope.count })
    }
  }
  return { prompt: t('chat.batchAllPrompt', { question: q }), display: t('chat.batchAllDisplay', { question: q, count: scope.count }) }
}

function hitOf(path, fileId, rest) {
  const row = { path, fileId, name: path.split('/').pop(), result: '', clause: '', quote: '', quoteUnverified: false, note: '', todo: '' }
  const loose = []
  for (const raw of rest.split('｜').slice(1)) {
    const part = raw.trim()
    if (!part) continue
    if (part.startsWith('结论：')) row.result = part.slice(3).trim()
    else if (part.startsWith('要做：')) row.todo = part.slice(3).trim()
    else if (part.startsWith('「')) {
      row.quoteUnverified = UNVERIFIED.test(part)
      row.quote = part.replace(UNVERIFIED, '').replace(/^「|」$/g, '').trim()
    } else if (/^只读了前 \d+ 字$/.test(part)) continue
    else loose.push(part)
  }
  row.clause = loose[0] || ''
  row.note = loose.slice(1).join('；')
  return row
}

/** review_files 的回执 → { coverage, hits, unread, none, noneCount }；不是这种回执返回 null。 */
export function parseFileCheck(output) {
  const lines = String(output || '').split('\n')
  const table = { coverage: (lines[0] || '').trim(), hits: [], unread: [], none: [], noneCount: 0 }
  let section = ''
  let seen = false
  for (const line of lines) {
    const l = line.trim()
    let m
    if ((m = l.match(/^有相关内容的 (\d+) 份：$/))) { section = 'hits'; seen = true; continue }
    if ((m = l.match(/^未读 (\d+) 份：$/))) { section = 'unread'; continue }
    if ((m = l.match(/^未发现相关内容的 (\d+) 份：(.*)$/))) {
      section = 'none'
      table.noneCount = Number(m[1])
      table.none = m[2] ? m[2].split('、').map(s => s.trim()).filter(Boolean) : []
      continue
    }
    if (section === 'hits' && (m = l.match(HIT))) table.hits.push(hitOf(m[1], m[2], m[3]))
    else if (section === 'unread' && (m = l.match(UNREAD))) table.unread.push({ path: m[1], fileId: m[2], name: m[1].split('/').pop(), reason: m[3] })
  }
  return seen ? table : null
}

/** 这一轮最后一次成功的逐份核查（没有就 null）。 */
export function fileCheckFromProcesses(processes = []) {
  let found = null
  for (const process of processes || []) for (const item of process.items || []) {
    if (item.type === 'tool' && item.status === 'success' && REVIEW_TOOL.test(item.code || '') && item.output) {
      const table = parseFileCheck(item.output)
      if (table) found = table
    }
  }
  return found
}

/** 结论一栏：模型给的后果（可解除、须同意…）；旧回执没有就用那句说明。 */
export function resultOf(t, hit) {
  return hit.result || hit.note || t('chat.fileCheckFound')
}

/** 复制出去的表：制表符分栏，粘进 Excel、Word 都是一张表。 */
export function tableText(t, table) {
  const cell = s => String(s || '').replace(/[\t\r\n]+/g, ' ').trim()
  const rows = [[t('chat.fileCheckColFile'), t('chat.fileCheckColResult'), t('chat.fileCheckColClause'), t('chat.fileCheckColQuote'), t('chat.fileCheckColTodo')]]
  for (const h of table.hits) rows.push([h.path, resultOf(t, h), h.clause, h.quote, h.todo])
  for (const u of table.unread) rows.push([u.path, t('chat.fileCheckUnread'), '', '', u.reason])
  for (const n of table.none) rows.push([n, t('chat.fileCheckNone'), '', '', ''])
  return rows.map(r => r.map(cell).join('\t')).join('\n')
}

/** 整宽标签的 id：同一张表再点一次回到已开的那个标签，不重复开。 */
export function fileCheckTabId(table) {
  const key = JSON.stringify([table && table.coverage, (table && table.hits || []).map(h => [h.fileId, h.result, h.clause]), (table && table.unread || []).map(u => u.fileId), table && table.noneCount])
  let h = 0
  for (let i = 0; i < key.length; i++) h = (Math.imul(h, 31) + key.charCodeAt(i)) | 0
  return 'file-check-' + (h >>> 0).toString(36)
}

/** 「未发现」的文件名串：中文、日文用顿号，其余语言用逗号加空格。 */
export function joinNames(names, locale) {
  const sep = /^(zh|ja)/.test(String(locale || '')) ? '、' : ', '
  return (Array.isArray(names) ? names : []).join(sep)
}
