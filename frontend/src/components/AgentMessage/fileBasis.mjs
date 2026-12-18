// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// 读了哪些文件（dev-board#2467，走查 AG2）：工具行写出文件名，答案下列出依据文件。
// 只从后端已经下发的工具调用与回执里解析，不另造数据：
//   extract_file_text 的回执以「[文件 名称]」或「[文件 名称，全文 N 字符…」开头，调用串里带 fileId；
//   review_files 的回执第一行是「已逐份读完…（R / T）」或「已读 R / T 份…」（英文界面 Read all N files … (R / T). / Read R / T files…），命中行形如「1. 路径 (fileId=N)｜…」。

const READ_TOOLS = new Set(['extract_file_text', 'read_document'])

function toolName(code) {
  const m = String(code || '').match(/^\s*([\w.]+)/)
  return m ? m[1] : ''
}

function baseName(path) {
  const s = String(path || '')
  const i = s.lastIndexOf('/')
  return i >= 0 ? s.slice(i + 1) : s
}

function readFileName(output) {
  const m = String(output || '').match(/^\s*\[文件 (.+?)(?:，全文 \d+ 字符|\])/)
  return m ? m[1].trim() : ''
}

function readFileId(code) {
  const m = String(code || '').match(/"?fileId"?\s*[:=]\s*"?(\d+)/)
  return m ? Number(m[1]) : null
}

/** review_files 回执的覆盖数：{ read, total }；解析不出返回 null。 */
export function reviewCoverage(output) {
  const first = String(output || '').split('\n', 1)[0]
  if (!/^(已逐份读完|已读 |Read )/.test(first)) return null
  // 只认句尾的「（R / T）」或句首的「已读 R / T 份」：文件夹名里的「2024/12」不是覆盖数。
  // 英文界面同理：句尾「(R / T).」或句首「Read R / T files」（后端 FileReviewTools.coverageLine）
  const m = first.match(/（(\d+) \/ (\d+)）/) || first.match(/^已读 (\d+) \/ (\d+) 份/)
    || first.match(/\((\d+) \/ (\d+)\)\.?$/) || first.match(/^Read (\d+) \/ (\d+) files/)
  return m ? { read: Number(m[1]), total: Number(m[2]) } : null
}

/** review_files 命中的文件：[{ fileId, path, fileName }] */
export function reviewHits(output) {
  const text = String(output || '')
  const start = text.indexOf('有相关内容的')
  if (start < 0) return []
  const end = text.indexOf('\n未发现相关内容的', start)
  const section = text.slice(start, end < 0 ? text.length : end)
  const hits = []
  for (const line of section.split('\n')) {
    const m = line.match(/^\d+\.\s+(.+?)\s+\(fileId=(\d+)\)/)
    if (m) hits.push({ fileId: Number(m[2]), path: m[1], fileName: baseName(m[1]) })
  }
  return hits
}

/**
 * 一条工具行要显示的文件主语：{ kind: 'read', name } | { kind: 'review', total } | null。
 * 调用还在进行时回执为空，返回 null（行上先显示工具名）。
 */
export function toolFileSubject(item) {
  if (!item || item.type !== 'tool') return null
  const name = toolName(item.code)
  if (READ_TOOLS.has(name)) {
    const file = readFileName(item.output)
    return file ? { kind: 'read', name: file } : null
  }
  if (name === 'review_files') {
    const cov = reviewCoverage(item.output)
    return cov ? { kind: 'review', read: cov.read, total: cov.total } : null
  }
  return null
}

/**
 * 这一轮回答的依据文件：单独读过全文的文件，按 fileId 去重，保持首次出现的顺序。失败的调用不算。
 * 逐份核查命中的文件不在这里：回答下面的核查表（ChatInterface 的 FileCheckTable）已经一份一行列出，
 * 这里再列一遍就重复了；核查表里已有的文件即使又单独读过，也不再列。返回 [{ fileId, fileName, path }]。
 */
export function turnBasisFiles(processes) {
  const seen = new Set()
  for (const proc of processes || []) {
    for (const item of proc?.items || []) {
      if (item && item.type === 'tool' && item.status === 'success' && toolName(item.code) === 'review_files') {
        reviewHits(item.output).forEach(f => seen.add('id:' + f.fileId))
      }
    }
  }
  const files = []
  const add = (f) => {
    const key = f.fileId != null ? 'id:' + f.fileId : 'name:' + f.fileName
    if (!f.fileName || seen.has(key)) return
    seen.add(key)
    files.push(f)
  }
  for (const proc of processes || []) {
    for (const item of proc?.items || []) {
      if (!item || item.type !== 'tool' || item.status !== 'success') continue
      const name = toolName(item.code)
      if (READ_TOOLS.has(name)) {
        const file = readFileName(item.output)
        if (file) add({ fileId: readFileId(item.code), fileName: baseName(file), path: file })
      }
    }
  }
  return files
}
