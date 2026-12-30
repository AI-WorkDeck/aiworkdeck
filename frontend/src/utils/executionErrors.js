// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 一轮里的过程卡要不要标红「需要注意」（dev-board#2086）。
// 工具调用失败后模型常换个参数或先查一下工具再重试，随后同一个工具成功了——目标已经达成，
// 整轮还标红，用户会以为任务失败。所以：失败的工具调用若之后同名工具成功过，就算已恢复；
// 没有后续成功的失败、以及非工具项的失败，照旧标红。展开后那条失败记录仍原样显示。

/** 从 tool item 的 code（`name(args)` 或裸名）取工具名；wps_ 灰度别名归一成 doc_，与 toolDisplayName 一致。 */
export function toolNameOf(code) {
  const s = String(code || '')
  const m = s.match(/^\s*([\w.]+)\s*\(/)
  const name = m ? m[1] : s.trim()
  return name.startsWith('wps_') ? 'doc_' + name.slice(4) : name
}

/** procs: 过程卡数组（每个有 items）。按出现顺序判断：有没有「之后没被同名工具成功挽回」的失败。 */
export function hasUnrecoveredError(procs) {
  const items = (procs || []).flatMap(proc => (proc && proc.items) || [])
  return items.some((item, i) => {
    if (!item || item.status !== 'error') return false
    if (item.type !== 'tool') return true
    const name = toolNameOf(item.code)
    return !name || !items.slice(i + 1).some(later => later && later.type === 'tool'
      && later.status === 'success' && toolNameOf(later.code) === name)
  })
}

// —— AI 要改、却没写进文件的那几处 ——
// 后端回执里的 EDITOR_NOT_EXECUTED = 确知没执行；EDITOR_BOOTING = 编辑器没就绪、也没执行；
// outcomeUnknown = 分不清。明细里标在那一步上，摘要与文件卡写处数。
const EDIT_TOOL = /^(doc|sheet|slide|text)_/
const NOT_EDIT = /(^|_)(get|read|list|search|count|goto|select|audit|view|find_text|open|export|compare)(_|$)/
const TARGET_ARG = /"(?:searchText|findText|find|anchorText|oldText|expectedText|text|content|newText|replaceText|value|title|cellAddress|cell|rangeAddress|range|rowsJson|editsJson)"\s*:\s*"((?:[^"\\]|\\.)*)/

/** 这一步没把修改写进去：'missing'（没有写入）| 'unknown'（分不清）| null。 */
export function editProblem(item) {
  if (!item || item.type !== 'tool' || item.status === 'success') return null
  const name = toolNameOf(item.code)
  if (!EDIT_TOOL.test(name) || NOT_EDIT.test(name)) return null
  const output = String(item.output || '')
  if (/EDITOR_(NOT_EXECUTED|BOOTING)/.test(output)) return 'missing'
  return /"outcomeUnknown\\?"\s*:\s*true/.test(output) ? 'unknown' : null
}

const rawTarget = code => (String(code || '').match(TARGET_ARG) || [])[1] || ''

/** 这一步要改的那段文字（取调用参数里的原文或新文）；取不到返回空串。 */
export function editTarget(item) {
  const raw = rawTarget(item && item.code)
  try { return JSON.parse(`"${raw}"`).replace(/\s+/g, ' ').trim() } catch (e) { return raw }
}

/** 开头几个字，写在那一步旁边，让人知道去核对哪里。 */
export function editTargetStart(item, max = 16) {
  const chars = [...editTarget(item)]
  return chars.length > max ? chars.slice(0, max).join('') + '…' : chars.join('')
}

/** 整轮里没写进去的修改：[{ item, kind, fileId }]。同一处后来写成功的不算。 */
export function unwrittenEdits(procs) {
  const items = (procs || []).flatMap(proc => (proc && proc.items) || [])
  const found = []
  let openFileId = null
  items.forEach((item, i) => {
    if (!item || item.type !== 'tool') return
    const ownFile = (String(item.code || '').match(/"fileId"\s*:\s*"?(\d+)/) || [])[1] || null
    if (ownFile && /_open_|_start_stream/.test(toolNameOf(item.code))) openFileId = ownFile
    const kind = editProblem(item)
    if (!kind) return
    const target = rawTarget(item.code)
    const redone = items.slice(i + 1).some(later => {
      if (!later || later.type !== 'tool' || later.status !== 'success') return false
      const name = toolNameOf(later.code)
      if (!EDIT_TOOL.test(name) || NOT_EDIT.test(name)) return false
      return later.code === item.code || (!!target && String(later.code).includes(target))
    })
    if (!redone) found.push({ item, kind, fileId: ownFile || openFileId })
  })
  return found
}
