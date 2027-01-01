// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// 一轮做完以后，中间那几步收成一行（dev-board#3182）：哪几条收在一起、那一行写什么。
// 结构对照 Orca 的 native chat：连续的步骤合成一句，答复和要律师处理的东西留在外面。
import { NEW_FILE, isEditTool, placesWritten, toolNameOf, turnSteps } from '../../utils/executionErrors.js'
import { reviewCoverage, turnBasisFiles } from './fileBasis.mjs'

const WORK = new Set(['thinking', 'execution', 'plan'])
// 步骤之间的一句交代跟着步骤收；长的、分段的是写给律师看的话，留在外面
const SHORT_NOTE = 120
const isShortNote = text => {
  const line = String(text || '').trim()
  return line.length <= SHORT_NOTE && !line.includes('\n')
}

/**
 * 时间线里能收成一行的几段：[{ key, first, members }]，members 是条目下标。
 * 最后一段文字是答复，永远不收；标题、产出卡也不收，遇到就断开。只有一步的不另加一行。
 */
export function groupTurn(timeline, content) {
  const answer = timeline.reduce((last, entry, i) => (entry.type === 'text' ? i : last), -1)
  const isWork = i => WORK.has(timeline[i].type)
  const folds = []
  let run = []
  const close = () => {
    while (run.length && !isWork(run[run.length - 1])) run.pop()
    if (run.filter(isWork).length > 1) folds.push({ key: timeline[run[0]].key, first: run[0], members: run })
    run = []
  }
  timeline.forEach((entry, i) => {
    if (isWork(i)) run.push(i)
    else if (run.length && entry.type === 'text' && i !== answer && isShortNote(String(content || '').slice(entry.start, entry.end))) run.push(i)
    else close()
  })
  close()
  return folds
}

const READ_FILE = new Set(['extract_file_text', 'read_document'])
// 看打开着的那份文件；只是挪光标、选中、列文件不算读
const READ_OPEN = /^(get_document_text|find_text_locations|doc_(get_(document_text|clauses|paragraph|outline|selection|comments)|audit_structure|review_full_text|find_text|table_read|list_revisions|view_pages)|sheet_(get_overview|read_range|search|get_comments)|slide_(get_overview|get_page|read_notes|table_read))$/
const LOOK_UP = /^(search_web|browse_url|deep_search|search_knowledge_base|law_\w+|get_law_article|case_search|qichacha_\w+|tushare_query|courtlistener_\w+|vault_(search|read)|retrieve_evidence)$/
// AI 自己记事用的，不必报给律师
const OWN_NOTES = new Set(['todo_write', 'list_tools', 'use_skill'])
const WRITES_NEW = /^(write_docx|create_file_from_template)$/
/** 新建出来的那份文件；不是新建返回 null。没点名已有文件、回执里又带着新编号的写入也是新建。 */
function madeFile(name, item, file) {
  const id = (String(item.output || '').match(/"db_id\\?"\s*:\s*"?(\d+)/) || [])[1]
  if (NEW_FILE.test(name)) return id || file
  return id && (WRITES_NEW.test(name) || (isEditTool(name) && !/"fileId"/.test(String(item.code || '')))) ? id : null
}

/** 几份文件；有一份认不出是哪份就说不准，返回 null。 */
function countFiles(files) {
  const known = new Set(files)
  const unsure = files.some(file => String(file).startsWith('?')) || (known.has(null) && known.size > 1)
  return unsure ? null : known.size
}

/** 同一批文件分几次读完的，取最后读到的份数；查的是不同的几批就说不准。 */
const countReviewed = batches => (batches.every(batch => batch.total === batches[0].total) ? Math.max(...batches.map(batch => batch.read)) : null)

/**
 * 这几步做了什么：[{ kind: 'read'|'edited'|'created'|'reviewed'|'lookedUp'|'other', n }]，按先后排。
 * 只数做成的步骤。份数说不准的归进 other；一类都认不出时返回 []，由调用方写「已执行 N 项操作」。
 */
export function runCounts(procs, startFileId = null) {
  const kinds = new Map()
  const add = (kind, file) => kinds.set(kind, [...(kinds.get(kind) || []), file])
  for (const [i, { item, name, file }] of turnSteps(procs, startFileId).steps.entries()) {
    if (item.status !== 'success' || OWN_NOTES.has(name)) continue
    const made = NEW_FILE.test(name) || isEditTool(name) || WRITES_NEW.test(name) ? madeFile(name, item, file ?? `?${i}`) : null
    if (READ_FILE.has(name)) {
      const [read] = turnBasisFiles([{ items: [item] }])
      add(read ? 'read' : 'other', read ? String(read.fileId ?? read.path) : null)
    } else if (READ_OPEN.test(name)) add('read', file)
    else if (name === 'review_files') {
      const coverage = reviewCoverage(item.output)
      add(coverage ? 'reviewed' : 'other', coverage)
    } else if (LOOK_UP.test(name)) add('lookedUp', null)
    else if (made) add('created', made)
    else if (isEditTool(name) && placesWritten(item)) add('edited', file)
    else add('other', null)
  }
  // 新建以后接着写进去的还是那份新文件
  const created = new Set(kinds.get('created') || [])
  if (kinds.has('edited')) {
    const edited = kinds.get('edited').filter(file => !created.has(file))
    if (edited.length) kinds.set('edited', edited)
    else kinds.delete('edited')
  }
  let other = (kinds.get('other') || []).length
  const counts = []
  for (const [kind, files] of kinds) {
    if (kind === 'other') continue
    const n = kind === 'reviewed' ? countReviewed(files)
      : kind === 'created' || kind === 'lookedUp' ? files.length
        : countFiles(files)
    if (n) counts.push({ kind, n })
    else other += files.length
  }
  if (!counts.length) return []
  return other ? [...counts, { kind: 'other', n: other }] : counts
}
