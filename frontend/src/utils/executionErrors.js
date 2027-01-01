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
// 只读工具漏在这里，会被当成写进了 1 处；tests/chat/turn-writes.test.mjs 拿后端全部工具来比。
const NOT_EDIT = /(^|_)(get|read|list|search|count|goto|select|audit|view|review|inspect|find_text|open|export|compare)(_|$)/
/** 产出一份新文件，不是在原文件里改了几处；doc_start_stream 会往已有文件里写，算修改。 */
export const NEW_FILE = /_create_file$|^pdf_(to_word|merge|delete_pages|pages|add_page_numbers)$/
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

// —— 每一步落在哪份文件上 ——
// 「后来补上了」只认同一份文件：在另一份里写成功，不能说明关掉的那份补好了。
const fileArg = item => (String(item.code || '').match(/"fileId"\s*:\s*"?(\d+)/) || [])[1] || null
// 后端直接改的文件，参数里的 fileId 就是它；编辑器类工具里的 fileId 可能是要插入的图片，不能当成目标
const namesItsFile = name => /^(text|pdf)_/.test(name)
const isFileId = id => /^\d+$/.test(id || '')

/** 这一轮的工具步骤，各带文件：编号 | null（一直是开头那份，不知道编号）| '?n'（换过，认不出是哪份）。 */
export function turnSteps(procs, startFileId) {
  let open = startFileId == null || startFileId === '' ? null : String(startFileId)
  const items = (procs || []).flatMap(proc => (proc && proc.items) || []).filter(item => item && item.type === 'tool')
  const steps = items.map((item, i) => {
    const name = toolNameOf(item.code)
    const done = item.status === 'success'
    let file = open
    if (namesItsFile(name)) {
      file = fileArg(item) || `?${i}`
    } else if (name === 'doc_open_file' || name === 'doc_start_stream' || /_create_file$/.test(name)) {
      const created = name === 'doc_open_file' ? null : (String(item.output || '').match(/"db_id\\?"\s*:\s*"?(\d+)/) || [])[1]
      const target = created || (/_create_file$/.test(name) ? null : fileArg(item))
      if (target) file = target
      else if (done) file = `?${i}`
      // 没打开成的，后面的步骤仍落在原来那份上
      if (done) open = file
    }
    return { item, name, file }
  })
  return { steps, others: new Set(steps.map(step => step.file).filter(isFileId)) }
}

/**
 * 提问时打开的是哪份文件，刷新后的历史对话里没有记。开头那份里写成功过、
 * 本轮改过的文件去掉另外点名的又只剩一份时，就是它；否则不猜，返回 null。
 */
export function startFileOf(procs, fileChanges) {
  const changes = fileChanges || []
  const { steps } = turnSteps(procs, null)
  if (!steps.some(step => step.file === null && placesWritten(step.item)) || changes.some(change => !change.fileId)) return null
  const named = new Set(steps.filter(step => namesItsFile(step.name)).map(step => step.file))
  const modified = [...new Set(changes.filter(change => change.changeType === 'MODIFIED').map(change => String(change.fileId)))]
    .filter(id => !named.has(id))
  return modified.length === 1 ? modified[0] : null
}

/** 认不出编号的那份，只要这份文件没有在本轮别处点过名，就可能是它。 */
const mayBe = (file, fileId, others) => (isFileId(file) ? file === String(fileId) : file === null && !others.has(String(fileId)))

const isRedone = (step, i, steps) => {
  const target = rawTarget(step.item.code)
  return steps.slice(i + 1).some(later => later.item.status === 'success' && later.file === step.file
    && EDIT_TOOL.test(later.name) && !NOT_EDIT.test(later.name)
    && (later.item.code === step.item.code || (!!target && String(later.item.code).includes(target))))
}

/** 整轮里没写进去的修改：[{ item, kind, fileId, mayBeIn(fileId) }]。同一份文件里同一处后来写成功的不算。 */
export function unwrittenEdits(procs, startFileId = null) {
  const { steps, others } = turnSteps(procs, startFileId)
  return steps.flatMap((step, i) => {
    const kind = editProblem(step.item)
    if (!kind || isRedone(step, i, steps)) return []
    return [{ item: step.item, kind, fileId: isFileId(step.file) ? step.file : null, mayBeIn: id => mayBe(step.file, id, others) }]
  })
}

// —— 文件中途关掉或切走之后，这一轮到底写进了几处 ——
// 只按工具回执算：AI 最后说「第 2 处已改」不作数。读取也算停下来的证据——关掉文件后 AI 往往先去读，
// 读不到就不再改，于是一步「没有写入」的修改都没有，只有几步没执行的读取。
const NOT_RUN = /EDITOR_(NOT_EXECUTED|BOOTING)/

/** 这个工具写成功算不算「在文件里改了几处」；只读的、产出新文件的不算。 */
export const isEditTool = name => /^(doc|sheet|slide|text|pdf)_/.test(name) && !NOT_EDIT.test(name) && !NEW_FILE.test(name)

/** 这一步写进了几处；没写、没改到、不是修改都是 0。与后端 TurnWrites.note 同一套规则。 */
export function placesWritten(item) {
  const code = String(item.code || '')
  const name = toolNameOf(code)
  if (item.type !== 'tool' || item.status !== 'success' || !isEditTool(name)) return 0
  if (/"(?:action|op)"\s*:\s*"(?:list|get)"/i.test(code)) return 0
  if (name === 'sheet_define_name' && !/"op"\s*:\s*"\s*[^"\s]/.test(code)) return 0 // 不写 op 就是列出
  const output = String(item.output || '')
  if (/^\s*未改动：/.test(output)) return 0
  const replaced = output.match(/"replaced"\s*:\s*(\d+)/)
    || (name === 'text_find_replace' && output.match(/ 中替换 (\d+) 处（命中 /))
  return replaced ? Number(replaced[1]) : 1
}

function placeName(item) {
  const cell = toolNameOf(item.code).startsWith('sheet_')
    && String(item.code).match(/"(?:startCell|cell|range)"\s*:\s*"([^"\\]+)"/)
  return cell ? cell[1] : editTargetStart(item)
}

/**
 * 这一轮有没有因为文件不在眼前而停下来、之前写进了哪些：
 * { stops: [item], written: [{ item, name, n }], total, inFile(fileId) }，没有停下来则 null。
 * 交给子任务做的修改在这里看不到，不报处数。
 */
export function interruptedWrites(procs, startFileId = null) {
  const { steps, others } = turnSteps(procs, startFileId)
  if (steps.some(step => step.name === 'dispatch_subtask')) return null
  const stops = []
  const written = []
  steps.forEach((step, i) => {
    const { item, name, file } = step
    const n = placesWritten(item)
    if (n) return written.push({ item, name: placeName(item), n, file })
    // 逐字写长文没写完整由它自己那一步说（「没有写入」），不算停下来
    if (item.status !== 'error' || name === 'doc_start_stream' || !NOT_RUN.test(String(item.output || ''))) return
    const madeUp = editProblem(item) ? isRedone(step, i, steps)
      : steps.slice(i + 1).some(later => later.item.status === 'success' && later.file === file
        && (later.name === name || placesWritten(later.item)))
    if (!madeUp) stops.push(step)
  })
  if (!stops.length) return null
  return {
    stops: stops.map(step => step.item),
    written,
    total: written.reduce((sum, w) => sum + w.n, 0),
    /** 停在这份文件上时，这份文件里写进了几处；没停在它上面是 0。 */
    inFile: fileId => (stops.some(step => mayBe(step.file, fileId, others))
      ? written.filter(w => mayBe(w.file, fileId, others)).reduce((sum, w) => sum + w.n, 0) : 0),
  }
}

// —— 一份 Word 里这一轮改了哪几处 ——
// 参数太长时后端会截断，所以逐个键取，不整段解析。
const argText = (code, keys) => {
  const m = String(code || '').match(new RegExp(`"(?:${keys})"\\s*:\\s*"((?:[^"\\\\]|\\\\.)*)`))
  if (!m) return null
  const raw = m[1].replace(/\.\.\.\((?:截断|truncated)\)\)?$/, '…')
  try { return JSON.parse(`"${raw}"`) } catch { return raw }
}
// 撤销、重做、退回、处置修订之后，前面那几处还在不在说不准；逐字写长文没有「几处」可言
const UNCOUNTABLE = /^doc_(undo|redo|restore_checkpoint|revisions|start_stream)$/

/**
 * 这一轮在这份 Word 里改了几处、各是什么：{ n, rows: [{ item, from, to, n, quote }] }。
 * from / to 是原文和改后，取不到为 null；quote 是能在文件里找到这一处的字，太短会找错地方的不给。
 * 说不准（别的格式、新建的文件、交给子任务、有一步认不出写在哪份上、后来又撤销过）返回 null。
 */
export function fileEdits(procs, startFileId, file) {
  if (!file || !file.fileId || file.changeType === 'ADDED' || !/\.(docx?|wps|odt|rtf)$/i.test(file.fileName || '')) return null
  const { steps } = turnSteps(procs, startFileId)
  if (steps.some(step => step.name === 'dispatch_subtask')) return null
  const written = steps.filter(step => placesWritten(step.item))
  if (written.some(step => !isFileId(step.file))) return null
  const mine = written.filter(step => step.file === String(file.fileId))
  if (!mine.length || mine.some(step => !step.name.startsWith('doc_') || UNCOUNTABLE.test(step.name))) return null
  const rows = mine.map(({ item, name }) => {
    const from = argText(item.code, 'findText|expectedText')
    const to = argText(item.code, 'replaceText|newText|text|content|comment')
    const quote = !name.includes('comment') && to && [...to.trim()].length >= 4 ? to.replace(/…$/, '').trim() : ''
    return { item, from, to, n: placesWritten(item), quote }
  })
  return { n: rows.reduce((sum, row) => sum + row.n, 0), rows }
}
