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

// —— 文件中途关掉或切走之后，这一轮到底写进了几处 ——
// 只按工具回执算：AI 最后说「第 2 处已改」不作数。读取也算停下来的证据——关掉文件后 AI 往往先去读，
// 读不到就不再改，于是一步「没有写入」的修改都没有，只有几步没执行的读取。
const NOT_RUN = /EDITOR_(NOT_EXECUTED|BOOTING)/
const isEdit = name => /^(doc|sheet|slide|text|pdf)_/.test(name) && !NOT_EDIT.test(name) && !/_create_file$/.test(name)

/** 这一步写进了几处；没写、没改到、不是修改都是 0。 */
function placesWritten(item) {
  const code = String(item.code || '')
  if (item.type !== 'tool' || item.status !== 'success' || !isEdit(toolNameOf(code))) return 0
  if (/"(?:action|op)"\s*:\s*"(?:list|get)"/.test(code)) return 0
  const output = String(item.output || '')
  if (/^\s*未改动：/.test(output)) return 0
  const replaced = output.match(/"replaced"\s*:\s*(\d+)/)
  return replaced ? Number(replaced[1]) : 1
}

function placeName(item) {
  const cell = toolNameOf(item.code).startsWith('sheet_')
    && String(item.code).match(/"(?:startCell|cell|range)"\s*:\s*"([^"\\]+)"/)
  return cell ? cell[1] : editTargetStart(item)
}

/**
 * 这一轮有没有因为文件不在眼前而停下来、之前写进了哪些：
 * { stops: [item], written: [{ item, name, n, fileId }], total, inFile(fileId) }，没有停下来则 null。
 * 交给子任务做的修改在这里看不到，不报处数。
 */
export function interruptedWrites(procs) {
  const items = (procs || []).flatMap(proc => (proc && proc.items) || []).filter(item => item && item.type === 'tool')
  if (items.some(item => toolNameOf(item.code) === 'dispatch_subtask')) return null
  const stops = []
  const written = []
  const stoppedIn = []
  const opened = new Set()
  let openFileId = null
  items.forEach((item, i) => {
    const name = toolNameOf(item.code)
    const ownFile = (String(item.code || '').match(/"fileId"\s*:\s*"?(\d+)/) || [])[1] || null
    if (ownFile && /_open_|_start_stream/.test(name)) {
      openFileId = ownFile
      opened.add(ownFile)
    }
    const fileId = ownFile || openFileId
    const n = placesWritten(item)
    if (n) return written.push({ item, name: placeName(item), n, fileId })
    // 逐字写长文没写完整由它自己那一步说（「没有写入」），不算停下来
    if (item.status !== 'error' || name === 'doc_start_stream' || !NOT_RUN.test(String(item.output || ''))) return
    const madeUp = editProblem(item) ? !unwrittenEdits([{ items: items.slice(i) }]).some(edit => edit.item === item)
      : items.slice(i + 1).some(later => later.status === 'success' && (toolNameOf(later.code) === name || placesWritten(later)))
    if (madeUp) return
    stops.push(item)
    stoppedIn.push(fileId)
  })
  if (!stops.length) return null
  const same = (id, fileId) => (id ? id === String(fileId) : !opened.has(String(fileId)))
  return {
    stops,
    written,
    total: written.reduce((sum, w) => sum + w.n, 0),
    /** 停在这份文件上时，这份文件里写进了几处；没停在它上面是 0。 */
    inFile: fileId => (stoppedIn.some(id => same(id, fileId))
      ? written.filter(w => same(w.fileId, fileId)).reduce((sum, w) => sum + w.n, 0) : 0),
  }
}
