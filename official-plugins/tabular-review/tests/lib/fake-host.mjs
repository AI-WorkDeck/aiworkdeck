// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 假宿主：在内存里实现插件桥的 docs.* / extract.* / ai.* / files.* / storage.* / ui.openFile / files.download，
// 形状照 docs/PLUGIN_SPEC.md §8.4 与 phase2/contract-changes.md。Node 测试与无头浏览器截图共用（不依赖 node 模块）。
// 运行是按步推进的模拟：每次 extract.status 推进一步（autoStep），或由测试显式 step()。

const ACTIVE = ['queued', 'reading', 'awaiting_confirmation', 'running']
const UNREADABLE = ['no_text_layer', 'empty', 'corrupt', 'encrypted', 'unsupported', 'no_permission']

export function bridgeError(code, message) {
  const e = new Error(message || code)
  e.code = code
  return e
}

/**
 * opts:
 *   files: [{ id, path, name, size }]
 *   text(fileId) → 全文（extract.passage 用）
 *   answer(fileId, col) → 单元格的答案部分 { basis, verified, value, quotes, detail?, conflict?, looked? }
 *   failures: { fileId: failureClass }     读不了 / 没读成
 *   failureDetails: { fileId: 句子 }        宿主的固定说法（默认 'fixed host sentence'；扫描件识别失败时是“扫描件识别失败”）
 *   partial: { fileId: 0..1 }              只读到一部分（too_large）
 *   hash(col) → promptHash                 与宿主同一算法
 *   ai: { ready, reason?, channel }        channel: 'own' = 用户自己的 AI 账户：预估、结算都没有金额，运行记住开始时的 channel（dev-board#2863）
 *   confirmAbove: 估算调用超过此数进 awaiting_confirmation
 *   onConfirm: async (run) → boolean       宿主费用确认框
 *   onSignIn: async () → boolean
 *   tableCost: false                       老宿主：extract.status 的 run 不带 tableCost（默认带，contract-changes 26）
 *   ocr: false                             #2409 之前的宿主：cost / tableCost 不带 ocr（默认带 'billed_separately'，contract-changes 29）
 *   excludedRuns: n                        tableCost.excludedRuns：别的币种、没加进 cents 的运行个数（默认 0，contract-changes 30）
 *   unknownPrice: ['run2']                 这些运行的宿主不知道价格：预估和结算都是 null；有调用时 tableCost.cents 为 null、计入 unknownRuns（dev-board#2837）
 *   download: 'saved' | 'cancelled' | 'failed' | 'started'   files.download 的结局（默认 'started'：网页版，立刻回复、不带 saved）
 *   extract.estimate / ui.openSettings（film r2 宿主新增）默认有；unknown: ['extract.estimate', 'ui.openSettings'] 模拟老宿主
 *
 * 答案里可带 value.check: { note }（引文没直接写明答案，contract-changes 24）与
 * conflict: { kind: 'amended', quotes }（quotes 只放被修改的原条款，可为空，contract-changes 23），原样写进单元格。
 */
export function createFakeHost(opts = {}) {
  opts = Object.fromEntries(Object.entries(opts).filter(([, v]) => v !== undefined))
  const o = Object.assign({
    projectId: '5', files: [], kv: {}, failures: {}, partial: {}, filesPerStep: 3, centsPerCall: 0.08, currency: 'USD',
    confirmAbove: 300, autoStep: true, tableCost: true, ocr: true, excludedRuns: 0, unknownPrice: [], download: 'started', ai: { ready: true, channel: 'platform' }, unknown: [],
    onConfirm: async () => true, onSignIn: async () => true,
    text: () => '', answer: defaultAnswer, hash: () => 'h'
  }, opts)
  const docs = new Map()
  const runs = new Map()
  const tables = new Map() // tableId → { seq, cells: Map(fileId:colId → cell) }
  const collabAssignments = new Map() // tableId → Map(fileId → obj)
  const collabComments = new Map() // tableId → []
  const collabAudit = new Map() // tableId → []
  const collabShares = new Map() // tableId → []
  const savedTemplates = Array.isArray(o.teamTemplates) ? JSON.parse(JSON.stringify(o.teamTemplates)) : []
  let nComment = 0; let nAudit = 0; let nShare = 0; let nTpl = 0
  const stamps = new Map(o.files.map((f) => [String(f.id), 's1']))
  const log = []
  let nDoc = 0; let nRun = 0
  const now = () => new Date(Date.UTC(2026, 11, 18, 10, 32, 0) + log.length * 1000).toISOString()

  function table(id) {
    if (!tables.has(id)) tables.set(id, { seq: 0, cells: new Map() })
    return tables.get(id)
  }
  function writeCell(tableId, cell) {
    const T = table(tableId)
    T.seq += 1
    const c = Object.assign({}, cell, { seq: T.seq, updatedAt: now() })
    T.cells.set(c.fileId + ':' + c.columnId, c)
    return c
  }
  function fileOf(id) { return o.files.find((f) => String(f.id) === String(id)) }

  // ------------------------------------------------------------ docs.*
  function docView(d) {
    let size = 0
    d.entries.forEach((e) => { size += JSON.stringify(e.value).length })
    return { id: d.id, name: d.name, kind: d.kind, version: d.version, updatedAt: d.updatedAt, updatedBy: 'Me', entryCount: d.entries.size, sizeChars: size }
  }
  function docGet(id) {
    const d = docs.get(id)
    if (!d) throw bridgeError('not_found', 'Document not found')
    return d
  }

  // ------------------------------------------------------------ extract.*
  function activeRun(tableId) {
    for (const r of runs.values()) if (r.tableId === tableId && ACTIVE.includes(r.status)) return r
    return null
  }
  function latestRun(tableId) {
    let last = null
    for (const r of runs.values()) if (r.tableId === tableId) last = r
    return activeRun(tableId) || last
  }
  const priced = (r) => !o.unknownPrice.includes(r.id) && r.channel !== 'own'
  function statusView(r) {
    if (!r) return { run: null, files: [] }
    const files = r.files.map((f) => Object.assign({}, f, { windows: f.windowsDone + '/' + f.windowsTotal, retryable: !!f.failureClass && !UNREADABLE.includes(f.failureClass) }))
    const done = r.files.filter((f) => f.status === 'done' || f.status === 'failed').length
    const cellsDone = r.files.reduce((n, f) => n + (f.status === 'done' || f.status === 'failed' ? f.cols.length : 0), 0)
    const finished = !ACTIVE.includes(r.status)
    return {
      run: {
        id: r.id, tableId: r.tableId, status: r.status, phase: r.status === 'awaiting_confirmation' ? 'confirming' : r.status === 'running' ? 'extracting' : finished ? 'finished' : 'reading',
        language: r.language,
        counts: { filesTotal: r.files.length, filesRead: done, filesPartial: r.files.filter((f) => f.charsRead < f.charsTotal && f.status === 'done').length, filesFailed: r.files.filter((f) => f.status === 'failed').length, filesDone: done, cellsTotal: r.cellsTotal, cellsDone, calls: r.calls },
        estimate: { calls: r.estCalls, windows: r.files.length, cents: priced(r) ? r.estCalls * o.centsPerCall : null, currency: o.currency },
        cost: { estimateCents: priced(r) ? r.estCalls * o.centsPerCall : null, settledCents: !r.settled ? null : r.channel !== 'own' ? r.calls * o.centsPerCall : r.calls ? null : 0, settled: !!r.settled, channel: r.channel, currency: o.currency, ...(o.ocr ? { ocr: 'billed_separately' } : {}) },
        needsConfirmation: r.status === 'awaiting_confirmation',
        remainingFiles: r.files.filter((f) => f.status !== 'done' && f.status !== 'failed').length,
        createdAt: r.createdAt, confirmedAt: null, finishedAt: finished ? now() : null, error: r.error || null,
        ...(o.tableCost ? { tableCost: tableCostOf(r) } : {})
      },
      files
    }
  }
  /** 这张表所有运行的花费：结束的按实际发出的调用（没调用 AI 的重读是 0），进行中的按预估（同宿主 ExtractionRunService.tableCost） */
  function tableCostOf(cur) {
    let cents = 0; let n = 0; let settled = true; let unknown = 0; let own = 0
    for (const r of runs.values()) {
      if (r.tableId !== cur.tableId) continue
      if (r.channel === 'own') { if (r.calls > 0) own++; continue }
      const active = ACTIVE.includes(r.status)
      if (o.unknownPrice.includes(r.id)) { if (r.calls > 0) unknown++ } else cents += (active ? r.estCalls : r.calls) * o.centsPerCall
      if (!r.settled) settled = false
      n++
    }
    return { cents: unknown ? null : Math.round(cents * 100) / 100, unknownRuns: unknown, ownRuns: own, settled, currency: o.currency, runs: n, ...(o.ocr ? { excludedRuns: o.excludedRuns, ocr: 'billed_separately' } : {}) }
  }
  function finishFile(r, f) {
    const cls = o.failures[f.fileId]
    const frac = o.partial[f.fileId]
    // 读不出正文的文件不调用模型（扫描件没开 OCR、空文件、损坏……），这样的运行什么也没花
    if (!cls || !UNREADABLE.includes(cls)) r.calls += Math.max(1, Math.ceil(f.cols.length / 10))
    if (cls) {
      f.status = 'failed'; f.failureClass = cls
      f.failureDetail = o.failureDetails && f.fileId in o.failureDetails ? o.failureDetails[f.fileId] : 'fixed host sentence'
      f.cols.forEach((col) => writeCell(r.tableId, baseCell(f.fileId, col, r, { basis: 'not_read', verified: false, value: { type: col.type }, quotes: [], failure: { class: cls, detail: f.failureDetail, retryable: !UNREADABLE.includes(cls) } })))
      return
    }
    f.status = 'done'
    f.windowsDone = f.windowsTotal
    f.charsRead = frac ? Math.floor(f.charsTotal * frac) : f.charsTotal
    f.fullyRead = !frac
    if (frac) f.failureClass = 'too_large'
    f.cols.forEach((col) => {
      // 依赖列检查：依赖列是未约定或没读成时自动跳过（dependency_skipped）；支持律师修订/人工列 dependencyValues 覆盖
      if (col.dependsOnColumnIds && col.dependsOnColumnIds.length) {
        const T = table(r.tableId)
        const rowDeps = (r.dependencyValues && r.dependencyValues[String(f.fileId)]) || {}
        for (const depId of col.dependsOnColumnIds) {
          const ov = rowDeps[depId]
          const depCell = ov ? { basis: ov.basis || 'clause', value: { text: ov.text || '', reason: ov.reason || '' } } : T.cells.get(f.fileId + ':' + depId)
          if (!depCell || depCell.basis === 'silent' || depCell.basis === 'not_read') {
            writeCell(r.tableId, baseCell(f.fileId, col, r, {
              basis: 'not_read', verified: false, value: { type: col.type }, quotes: [],
              failure: { class: 'dependency_skipped', detail: 'Skipped: dependency ' + depId + ' not stated', retryable: false, dependencyColumnId: depId }
            }))
            return
          }
        }
      }
      const a = o.answer(f.fileId, col, { partial: !!frac, groupFileIds: f.groupFileIds, playbookFileId: col.playbookFileId, tableInstructions: r.tableInstructions, dependencyValues: (r.dependencyValues && r.dependencyValues[String(f.fileId)]) || {} })
      const looked = { windows: f.windowsTotal + '/' + f.windowsTotal, chars: f.charsRead + '/' + f.charsTotal }
      let cell = Object.assign({ verified: true, quotes: [], value: { type: col.type } }, a, { looked: Object.assign(looked, a.looked || {}) })
      if (frac && cell.basis === 'silent') cell = Object.assign(cell, { basis: 'not_read', failure: { class: 'too_large', detail: 'fixed host sentence', retryable: false } })
      writeCell(r.tableId, baseCell(f.fileId, col, r, cell))
    })
  }
  function baseCell(fileId, col, r, rest) {
    return Object.assign({ fileId: String(fileId), columnId: col.id, runId: r.id, promptHash: o.hash(col, r.tableInstructions), status: 'done', stamp: stamps.get(String(fileId)) }, rest)
  }
  function settle(r) {
    if (r.files.some((f) => f.status === 'queued' || f.status === 'running' || f.status === 'reading')) return
    r.status = r.files.some((f) => f.status === 'failed' || f.charsRead < f.charsTotal) ? 'partial' : 'done'
  }
  /** 推进所有活动运行一步：正在读的读完，再从队列里拿 filesPerStep 份开始读 */
  function step() {
    for (const r of runs.values()) {
      if (r.status !== 'running' && r.status !== 'reading' && r.status !== 'queued') continue
      r.status = 'running'
      r.files.filter((f) => f.status === 'running').forEach((f) => finishFile(r, f))
      r.files.filter((f) => f.status === 'queued').slice(0, o.filesPerStep).forEach((f) => {
        f.status = 'running'
        f.cols.forEach((col) => {
          const prev = table(r.tableId).cells.get(f.fileId + ':' + col.id)
          writeCell(r.tableId, Object.assign({}, prev || baseCell(f.fileId, col, r, { basis: null, verified: false, value: { type: col.type }, quotes: [] }), { status: 'running', runId: r.id }))
        })
      })
      settle(r)
    }
  }
  function stopUnfinished(r, status) {
    r.status = status
    r.files.forEach((f) => {
      if (f.status === 'done' || f.status === 'failed') return
      f.status = 'cancelled'
      f.cols.forEach((col) => {
        const prev = table(r.tableId).cells.get(f.fileId + ':' + col.id)
        if (prev && prev.basis) writeCell(r.tableId, Object.assign({}, prev, { status: 'done' }))
        else writeCell(r.tableId, baseCell(f.fileId, col, r, { basis: 'not_read', verified: false, value: { type: col.type }, quotes: [], failure: { class: 'cancelled', detail: 'stopped', retryable: true } }))
      })
    })
  }

  // ------------------------------------------------------------ 调用入口
  async function call(method, params = {}) {
    log.push({ method, params: JSON.parse(JSON.stringify(params, (k, v) => (v instanceof Uint8Array ? '[bytes:' + v.length + ']' : v))) })
    if (o.unknown.includes(method) || o.unknown.includes(method.split('.')[0] + '.*')) throw bridgeError('unknown_method', 'Unknown method: ' + method)
    switch (method) {
      case 'context.get': return { projectId: o.projectId }
      case 'files.list': return { files: o.files.map((f) => ({ id: String(f.id), path: f.path, name: f.name || f.path.split('/').pop(), size: f.size || 1000 })) }
      case 'storage.get': return { key: params.key, value: o.kv[params.key] === undefined ? null : JSON.parse(JSON.stringify(o.kv[params.key])) }
      case 'storage.set': o.kv[params.key] = params.value; return {}
      case 'events.subscribe': case 'events.unsubscribe': return { subscribed: [] }
      case 'ui.openFile': case 'ui.toast': return {}
      // film r2 宿主新增（fix-host-brief #7）：打开设置的某一节；老宿主用 unknown: ['ui.openSettings'] 模拟
      case 'ui.openSettings': if (params.section !== 'ocr') throw bridgeError('invalid_params', 'Unknown section'); return {}
      // film r2 宿主新增（fix-host-brief #5）：运行前的预估，与 extract.start 同一算法，只读
      case 'extract.estimate': {
        const files = params.fileIds || params.files || []
        const cols = params.columns || []
        if (!files.length || !cols.length) throw bridgeError('invalid_params', 'Nothing to estimate')
        const calls = files.length * Math.max(1, Math.ceil(cols.length / 10))
        const channel = o.ai.channel || 'platform'
        return { calls, cents: channel === 'own' ? null : Math.round(calls * o.centsPerCall * 100) / 100, currency: o.currency, channel, approximate: true }
      }
      case 'files.download':
        // 桌面版等另存为对话框有了结果才回复：存好 saved:true（宿主自己提示存在哪里），关掉对话框报 cancelled
        if (o.download === 'cancelled') throw bridgeError('cancelled', 'Save cancelled')
        if (o.download === 'failed') throw bridgeError('download_failed', 'The file was not saved')
        return o.download === 'saved' ? { started: true, name: params.name, saved: true } : { started: true, name: params.name }
      case 'ai.status': return Object.assign({}, o.ai)
      case 'ai.signIn': { const ok = await o.onSignIn(); if (ok) o.ai = { ready: true, channel: 'platform' }; return { connected: !!ok } }

      case 'docs.list': return { docs: [...docs.values()].filter((d) => !params.kind || d.kind === params.kind).map(docView) }
      case 'docs.create': {
        const id = 'doc' + (++nDoc)
        const d = { id, name: params.name, kind: params.kind, version: 0, entries: new Map(), updatedAt: now() }
        docs.set(id, d)
        return { doc: docView(d) }
      }
      case 'docs.get': {
        const d = docGet(params.id)
        let keys = [...d.entries.keys()].sort()
        if (params.prefix) keys = keys.filter((k) => k.startsWith(params.prefix))
        if (params.keys) keys = keys.filter((k) => params.keys.includes(k))
        if (params.after) keys = keys.filter((k) => k > params.after)
        const limit = Math.min(params.limit || 500, 2000)
        const page = keys.slice(0, limit)
        const out = { doc: docView(d), entries: page.map((k) => ({ key: k, value: JSON.parse(JSON.stringify(d.entries.get(k).value)), version: d.entries.get(k).version })) }
        if (keys.length > limit) out.next = page[page.length - 1]
        return out
      }
      case 'docs.patch': {
        const d = docGet(params.id)
        const set = params.set || {}; const remove = params.remove || []
        if (Object.keys(set).length + remove.length > 500) throw bridgeError('quota_exceeded', 'Too many entries in one patch')
        const conflicts = []
        Object.entries(params.ifVersions || {}).forEach(([k, v]) => {
          const cur = d.entries.get(k)
          const have = cur ? cur.version : 0
          if (have !== v) conflicts.push({ key: k, version: have, value: cur ? cur.value : null, updatedBy: 'Li Wei' })
        })
        if (conflicts.length) return { version: d.version, entries: [], conflicts }
        d.version += 1
        const entries = []
        Object.entries(set).forEach(([k, v]) => {
          if (!/^[A-Za-z0-9:._-]{1,160}$/.test(k)) throw bridgeError('invalid_params', 'Bad key ' + k)
          if (JSON.stringify(v).length > 16000) throw bridgeError('quota_exceeded', 'Value too large')
          const cur = d.entries.get(k)
          const e = { value: JSON.parse(JSON.stringify(v)), version: (cur ? cur.version : 0) + 1 }
          d.entries.set(k, e)
          entries.push({ key: k, version: e.version })
        })
        remove.forEach((k) => d.entries.delete(k))
        d.updatedAt = now()
        return { version: d.version, entries }
      }
      case 'docs.rename': docGet(params.id).name = params.name; return {}
      case 'docs.delete': docs.delete(params.id); tables.delete(params.id); return {}

      case 'extract.parseDrl': {
        if (!o.ai.ready) throw bridgeError('ai_unavailable', 'Sign in first')
        if (o.parseDrl) return await o.parseDrl(params)
        const src = params.fileId ? ((fileOf(params.fileId) || {}).name || params.fileId) : (params.fileName || 'DRL.txt')
        return {
          sourceName: src,
          columns: [
            { title: '适用法律', prompt: '本合同适用哪一司法管辖区的法律？', type: 'text' },
            { title: '控制权变更', prompt: '是否存在控制权变更触发条款？', type: 'yesno' }
          ]
        }
      }
      case 'extract.suggestColumns': {
        if (!o.ai.ready) throw bridgeError('ai_unavailable', 'Sign in first')
        if (o.suggestColumns) return await o.suggestColumns(params)
        return {
          tableInstructions: '买方视角审阅，重点识别交割前置障碍与排他限制。',
          columns: [
            { id: 'coc_consent', title: '控制权变更同意要求', prompt: '如目标公司发生控制权变更或股权转让，是否需要取得对方书面同意或仅需提前通知？', type: 'choice', choices: ['需书面同意', '仅需通知', '无限制', '未约定'] },
            { id: 'exclusivity', title: '排他与不竞争限制', prompt: '合同是否约定排他合作、独家采购或限制在特定区域/行业竞争的义务？', type: 'yesno' },
            { id: 'liability_cap', title: '违约赔偿上限', prompt: '合同约定的违约金或累计赔偿责任上限金额是多少？', type: 'amount', amountFormat: 'wan' }
          ]
        }
      }
      case 'extract.improvePrompt': {
        if (!o.ai.ready) throw bridgeError('ai_unavailable', 'Sign in first')
        if (o.improvePrompt) return await o.improvePrompt(params)
        return {
          prompt: '请核查合同是否包含控制权变更条款（含实际控制人变更、股权转让超过一定比例或视为转让情形），并说明触发后是否需对方事先书面同意、提前通知期限及未获同意的法律后果。',
          guidance: '重点关注定义条款与转让限制条款中的“视为转让”约定。'
        }
      }
      case 'extract.start': {
        const tableId = params.tableId
        docGet(tableId)
        if (!o.ai.ready) throw bridgeError('ai_unavailable', 'Sign in first')
        if (activeRun(tableId)) throw bridgeError('run_in_progress', 'An extraction is already running for this table')
        if (params.files.length > 2500 || params.columns.length > 50) throw bridgeError('invalid_params', 'Too large')
        const skip = new Set((params.skip || []).map(([f, c]) => f + ':' + c))
        const fg = params.fileGroups || {}
        const id = 'run' + (++nRun)
        const aiCols = params.columns.filter((c) => c.type !== 'manual')
        const files = params.files.map((fid) => {
          const total = Math.max((o.text(fid) || '').length, 10000)
          return { fileId: String(fid), groupFileIds: fg[String(fid)] || null, status: 'queued', charsRead: 0, charsTotal: total, windowsDone: 0, windowsTotal: 1, fullyRead: false, failureClass: null, failureDetail: null,
            cols: aiCols.filter((c) => !skip.has(fid + ':' + c.id)) }
        })
        const cellsTotal = files.reduce((n, f) => n + f.cols.length, 0)
        if (cellsTotal > 100000) throw bridgeError('invalid_params', 'Too many cells')
        const estCalls = files.reduce((n, f) => n + Math.max(1, Math.ceil(f.cols.length / 10)), 0)
        const r = { id, channel: o.ai.channel || 'platform', tableId, language: params.language, tableInstructions: params.tableInstructions || '', dependencyValues: params.dependencyValues || {}, files, cellsTotal, estCalls, calls: 0, status: estCalls > o.confirmAbove ? 'awaiting_confirmation' : 'reading', createdAt: now(), columns: aiCols, skip: params.skip || [] }
        runs.set(id, r)
        files.forEach((f) => f.cols.forEach((col) => {
          const prev = table(tableId).cells.get(f.fileId + ':' + col.id)
          writeCell(tableId, Object.assign({}, prev || baseCell(f.fileId, col, r, { basis: null, verified: false, value: { type: col.type }, quotes: [] }), { status: 'pending', runId: id }))
        }))
        return { runId: id }
      }
      case 'extract.status': {
        if (o.autoStep) step()
        if (params.runId) { const r = runs.get(params.runId); if (!r) throw bridgeError('not_found', 'Run not found'); return statusView(r) }
        return statusView(latestRun(params.tableId))
      }
      case 'extract.results': {
        const T = table(params.tableId)
        const since = params.sinceSeq || 0
        const maxSeq = T.seq
        const limit = Math.min(params.limit || 1000, 1000)
        const all = [...T.cells.values()].filter((c) => c.seq > since && c.seq <= maxSeq).sort((a, b) => a.seq - b.seq)
        const page = all.slice(0, limit).map((c) => {
          const out = JSON.parse(JSON.stringify(c))
          if (out.status === 'done' && out.stamp && stamps.get(out.fileId) !== out.stamp) out.status = 'stale_file'
          delete out.stamp
          return out
        })
        const res = { cells: page, maxSeq }
        if (all.length > limit) res.next = page[page.length - 1].seq
        return res
      }
      case 'extract.confirm': {
        const r = runs.get(params.runId)
        if (!r || r.status !== 'awaiting_confirmation') throw bridgeError('invalid_state', 'Not awaiting confirmation')
        if (!(await o.onConfirm(r))) throw bridgeError('declined', 'The user declined the cost')
        r.status = 'reading'
        return {}
      }
      case 'extract.cancel': {
        const r = runs.get(params.runId)
        if (!r || !ACTIVE.includes(r.status)) throw bridgeError('invalid_state', 'Not running')
        stopUnfinished(r, 'cancelled')
        return {}
      }
      case 'extract.resume': {
        const r = runs.get(params.runId)
        if (!r || !['interrupted', 'cancelled', 'partial', 'failed'].includes(r.status)) throw bridgeError('invalid_state', 'Cannot resume')
        r.files.forEach((f) => { if (f.status === 'cancelled' || f.status === 'queued' || (f.status === 'failed' && !UNREADABLE.includes(f.failureClass)) || (f.status === 'done' && f.failureClass === 'model_error')) { f.status = 'queued'; f.failureClass = null } })
        r.error = null
        r.status = 'reading'
        return {}
      }
      case 'extract.passage': {
        const text = o.text(params.fileId) || ''
        let at = -1
        for (let i = 0, from = 0; i < (params.occurrence || 1); i++) { at = text.indexOf(params.quote, from); if (at < 0) break; from = at + 1 }
        if (at < 0) throw bridgeError('not_found', 'The quote was not found in the document')
        const b = params.before == null ? 200 : params.before; const a = params.after == null ? 200 : params.after
        const out = { before: text.slice(Math.max(0, at - b), at), match: text.slice(at, at + params.quote.length), after: text.slice(at + params.quote.length, at + params.quote.length + a) }
        if (o.pageOf) { const p = o.pageOf(params.fileId, at); if (p) out.page = p }
        return out
      }
      // Track C: tabular.* collaboration & external share (enabled when opts.collab is truthy)
      case 'tabular.members': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        const cfg = typeof o.collab === 'object' ? o.collab : {}
        const members = cfg.members || [
          { userId: 1, displayName: '张律师', role: 'OWNER', owner: true, isCurrentUser: true },
          { userId: 2, displayName: '李律师', role: 'PARTICIPANT', owner: false, isCurrentUser: false }
        ]
        return {
          currentUserId: cfg.currentUserId != null ? cfg.currentUserId : 1,
          canWrite: cfg.canWrite !== false,
          canShare: cfg.canShare !== false,
          members
        }
      }
      case 'tabular.assignments.list': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        const m = collabAssignments.get(params.tableId) || new Map()
        return { assignments: Object.fromEntries(m.entries()) }
      }
      case 'tabular.assignments.set': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        const cfg = typeof o.collab === 'object' ? o.collab : {}
        const members = cfg.members || [
          { userId: 1, displayName: '张律师', role: 'OWNER' },
          { userId: 2, displayName: '李律师', role: 'PARTICIPANT' }
        ]
        if (!collabAssignments.has(params.tableId)) collabAssignments.set(params.tableId, new Map())
        const m = collabAssignments.get(params.tableId)
        if (!collabAudit.has(params.tableId)) collabAudit.set(params.tableId, [])
        const au = collabAudit.get(params.tableId)
        const updated = {}
        const target = params.assigneeUserId == null ? null : members.find((x) => String(x.userId) === String(params.assigneeUserId))
        if (params.assigneeUserId != null && !target) throw bridgeError('invalid_params', 'Not a project member')
        ;(params.fileIds || []).forEach((fid) => {
          const k = String(fid)
          const old = m.get(k)
          if (target) {
            const rec = { fileId: k, assigneeUserId: target.userId, assigneeName: target.displayName, assignedBy: 1, assignedByName: '张律师', assignedAt: now() }
            m.set(k, rec)
            updated[k] = rec
          } else {
            m.delete(k)
            updated[k] = null
          }
          au.unshift({ id: 'au' + (++nAudit), fileId: k, columnId: null, eventType: 'ASSIGNEE_CHANGED', actorType: 'USER', actorUserId: 1, actorName: '张律师', oldValue: old ? old.assigneeName : null, newValue: target ? target.displayName : null, createdAt: now() })
        })
        return { assignments: updated }
      }
      case 'tabular.comments.counts': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        const list = collabComments.get(params.tableId) || []
        const counts = {}
        list.forEach((c) => {
          const k = c.fileId + ':' + c.columnId
          if (!counts[k]) counts[k] = { open: 0, total: 0 }
          counts[k].total++
          if (!c.resolved && !c.parentId) counts[k].open++
        })
        return { counts }
      }
      case 'tabular.comments.list': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        let list = collabComments.get(params.tableId) || []
        if (params.fileId != null && params.columnId) {
          list = list.filter((c) => String(c.fileId) === String(params.fileId) && c.columnId === params.columnId)
        }
        return { comments: JSON.parse(JSON.stringify(list)) }
      }
      case 'tabular.comments.add': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        if (!collabComments.has(params.tableId)) collabComments.set(params.tableId, [])
        if (!collabAudit.has(params.tableId)) collabAudit.set(params.tableId, [])
        const cm = { id: 'cm' + (++nComment), fileId: String(params.fileId), columnId: params.columnId, parentId: params.parentId || null, authorUserId: 1, authorName: '张律师', body: params.body, resolved: false, createdAt: now() }
        collabComments.get(params.tableId).push(cm)
        collabAudit.get(params.tableId).unshift({ id: 'au' + (++nAudit), fileId: cm.fileId, columnId: cm.columnId, eventType: 'COMMENT_ADDED', actorType: 'USER', actorUserId: 1, actorName: '张律师', newValue: cm.body, createdAt: now() })
        return { comment: cm }
      }
      case 'tabular.comments.resolve': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        const list = collabComments.get(params.tableId) || []
        const cm = list.find((x) => x.id === params.commentId)
        if (!cm) throw bridgeError('not_found', 'Comment not found')
        cm.resolved = params.resolved !== false
        return { comment: Object.assign({}, cm) }
      }
      case 'tabular.audit.record': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        if (!collabAudit.has(params.tableId)) collabAudit.set(params.tableId, [])
        const ev = { id: 'au' + (++nAudit), fileId: String(params.fileId), columnId: params.columnId, eventType: params.eventType, actorType: 'USER', actorUserId: 1, actorName: '张律师', oldValue: params.oldValue || null, newValue: params.newValue || null, createdAt: now() }
        collabAudit.get(params.tableId).unshift(ev)
        return { event: ev }
      }
      case 'tabular.audit.list': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        let list = collabAudit.get(params.tableId) || []
        if (params.fileId != null && params.columnId) {
          list = list.filter((e) => String(e.fileId) === String(params.fileId) && (e.columnId === params.columnId || e.columnId == null))
        }
        return { events: JSON.parse(JSON.stringify(list)) }
      }
      case 'tabular.shares.list': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        return { shares: JSON.parse(JSON.stringify(collabShares.get(params.tableId) || [])) }
      }
      case 'tabular.shares.create': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        if (!collabShares.has(params.tableId)) collabShares.set(params.tableId, [])
        const id = 'sh' + (++nShare)
        const tok = 'tok_' + id + '_random256bit'
        const sh = {
          id, title: params.title || 'Share', tokenPrefix: tok.slice(0, 8), status: 'ACTIVE',
          selectedColumns: params.selectedColumns || [], includeQuotes: !!params.includeQuotes, allowExport: !!params.allowExport,
          viewMode: params.viewMode || 'SNAPSHOT', hasPasscode: !!params.passcode,
          expiresAt: new Date(Date.now() + (params.expiresInDays || 7) * 86400000).toISOString(),
          accessCount: 0, createdAt: now()
        }
        collabShares.get(params.tableId).unshift(sh)
        return { share: sh, token: tok, sharePath: '/share/tabular/' + tok, shareUrl: 'https://example.test/share/tabular/' + tok }
      }
      case 'tabular.shares.revoke': {
        if (!o.collab) throw bridgeError('unknown_method', 'Unknown method: ' + method)
        const list = collabShares.get(params.tableId) || []
        const sh = list.find((x) => x.id === params.shareId)
        if (!sh) throw bridgeError('not_found', 'Share not found')
        sh.status = 'REVOKED'
        sh.revokedAt = now()
        return { share: Object.assign({}, sh) }
      }
      case 'tabular.templates.list': {
        return { templates: JSON.parse(JSON.stringify(savedTemplates)), currentUserId: 1 }
      }
      case 'tabular.templates.save': {
        const id = params.id || ('tpl' + (++nTpl))
        const tpl = {
          id, projectId: Number(o.projectId) || 5, sameProject: true,
          scope: params.scope === 'project' ? 'project' : 'team',
          name: String(params.name || '').trim(),
          description: String(params.description || '').trim(),
          tableInstructions: String(params.tableInstructions || '').trim(),
          columns: JSON.parse(JSON.stringify(params.columns || [])),
          columnCount: (params.columns || []).length,
          createdBy: 1, createdByName: '张律师', updatedBy: 1, updatedByName: '张律师',
          createdAt: now(), updatedAt: now(), canManage: true
        }
        const idx = savedTemplates.findIndex((x) => x.id === id)
        if (idx >= 0) savedTemplates[idx] = tpl
        else savedTemplates.unshift(tpl)
        return { template: JSON.parse(JSON.stringify(tpl)) }
      }
      case 'tabular.templates.delete': {
        const idx = savedTemplates.findIndex((x) => x.id === params.templateId)
        if (idx < 0) throw bridgeError('not_found', 'Template not found')
        savedTemplates.splice(idx, 1)
        return { deleted: true, id: params.templateId }
      }
    }
    throw bridgeError('unknown_method', 'Unknown method: ' + method)
  }

  const listeners = new Map() // 事件名 → Set(handler)：sdkFor 的 events.on 登记，emit 触发（宿主的 files.changed 等）
  return {
    call, step, log, docs, runs, tables, opts: o, listeners,
    /** 宿主推送事件（窗口回到前台、SSE refresh_files 时宿主发 files.changed） */
    emit(name, payload) { (listeners.get(name) || new Set()).forEach((fn) => fn(payload)) },
    /** 后端重启：所有活动运行标为 interrupted（不自动继续） */
    interrupt() { for (const r of runs.values()) if (ACTIVE.includes(r.status)) stopUnfinished(r, 'interrupted') },
    /** 调用额度用完（contract-changes 17/18）：正在读的文件只答出第一列，其余格与没开始的文件都是 not_read + model_error；状态 partial，run.error 说明原因 */
    budgetStop(error) {
      for (const r of runs.values()) {
        if (!ACTIVE.includes(r.status)) continue
        const me = (f, col) => writeCell(r.tableId, baseCell(f.fileId, col, r, { basis: 'not_read', verified: false, value: { type: col.type }, quotes: [], failure: { class: 'model_error', detail: 'fixed host sentence', retryable: true } }))
        r.files.forEach((f) => {
          if (f.status === 'done' || f.status === 'failed') return
          if (f.status === 'running') {
            const [first, ...rest] = f.cols
            if (first) { const a = o.answer(f.fileId, first, {}); writeCell(r.tableId, baseCell(f.fileId, first, r, Object.assign({ verified: true, quotes: [], value: { type: first.type } }, a, { looked: { windows: '1/1', chars: f.charsTotal + '/' + f.charsTotal } }))) }
            rest.forEach((col) => me(f, col))
            f.status = 'done'; f.charsRead = f.charsTotal; f.failureClass = 'model_error'
          } else {
            f.cols.forEach((col) => me(f, col))
            f.status = 'failed'; f.failureClass = 'model_error'
          }
        })
        r.status = r.files.some((f) => f.status === 'done') ? 'partial' : 'failed'
        r.error = error || 'The run reached its call limit and stopped.'
      }
    },
    finishAll() { for (let i = 0; i < 1000; i++) { if (![...runs.values()].some((r) => ACTIVE.includes(r.status) && r.status !== 'awaiting_confirmation')) return; step() } },
    touch(fileId) { stamps.set(String(fileId), 's' + Math.random()) },
    calls: (method) => log.filter((l) => l.method === method)
  }
}

/** 默认答案：每份文件按列给一个确定的结果，够界面用 */
export function defaultAnswer(fileId, col) {
  if (col.type === 'yesno') return { basis: 'clause', verified: true, value: { type: 'yesno', bool: true, text: 'Yes', reason: 'Clause 9' }, quotes: [{ text: 'quote ' + fileId, locator: { type: 'docx', quote: 'quote ' + fileId, occurrence: 1 }, window: 1 }] }
  return { basis: 'clause', verified: true, value: { type: col.type, text: 'Answer ' + fileId + ' ' + col.id, reason: 'Found in clause 9' }, quotes: [{ text: 'quote ' + fileId, locator: { type: 'docx', quote: 'quote ' + fileId, occurrence: 1 }, window: 1 }] }
}

/** 给 JSDOM 或浏览器里的面板用：把假宿主包成 SDK 的样子（ready / call / files.list / storage / events / theme） */
export function sdkFor(host, context) {
  const call = (m, p) => host.call(m, p || {})
  return {
    version: 'fake',
    context,
    ready: async () => context,
    call,
    files: { list: async () => (await call('files.list')).files, read: (path) => call('files.read', { path }) },
    storage: { get: async (key) => (await call('storage.get', { key })).value, set: (key, value) => call('storage.set', { key, value }) },
    events: { on(name, fn) { if (!host.listeners) return () => {}; if (!host.listeners.has(name)) host.listeners.set(name, new Set()); host.listeners.get(name).add(fn); return () => host.listeners.get(name).delete(fn) } },
    theme: { get: () => ({ mode: context.theme || 'light', tokens: {} }), onChange() { return () => {} } },
    ui: { toast: (message) => call('ui.toast', { message }), openFile: (path) => call('ui.openFile', { path }) }
  }
}
