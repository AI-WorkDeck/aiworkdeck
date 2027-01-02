// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 用户切到别的对话以后，原来那段对话的 AI 可能还在改文件。每条编辑器指令都要由页面执行，
// 主连接一断就没人执行了，那几处修改会无声无息地丢掉。这里替主连接接着听那段对话，
// 只转交「动文件」的事件；气泡、正文、费用等照旧等用户切回来时由主连接恢复。

const IDLE_MS = 20000        // 一轮结束后再留一会儿：排队的下一轮会紧接着开始
const RETRY_MS = 3000
const MAX_RETRIES = 20
const SILENT_MS = 45000      // 后端 15 秒一次心跳，三次都没到就是断了
const MAX_FOLLOWED = 3
const MAX_LINKS = 5          // 浏览器对同一主机最多 6 条长连接，占满了别的请求全要排队；停掉的由后端回「没有写入」
const MAX_HANDLED = 20

const FILE_ACTIONS = ['doc_open_file', 'doc_reload_file', 'text_reload_file', 'refresh_files']

/** 没有气泡也必须执行的 client_action：编辑器指令，以及文件在磁盘上变了之后的重新加载。 */
export const isFileWork = d => !!d && (d.tool === 'editor_command' || FILE_ACTIONS.includes(d.action))

// 整页只有一份：一段对话同时最多一个在跟。并排的那一格收起以后它的跟随还留着，
// 别的格再打开同一段对话时，要能让它停下并拿到它处理到哪了，不然同一处会改两遍。
const runs = new Map()     // conversationId -> 正在跟随的
const panels = new Set()    // 开着的对话面板，各占一条长连接
const handled = new Map()  // conversationId -> { seq, serverRun, owner } 已经替主连接处理到的事件序号

/** 切走、收起以后还在跑的那几段对话；一轮已经结束、只是再留一会儿的不算 */
export const followedRuns = () => [...runs.values()].filter(run => !run.idle).map(run => run.id)

const keepUnder = count => {
  const room = Math.max(1, Math.min(MAX_FOLLOWED, MAX_LINKS - panels.size))
  while (runs.size > room - count) runs.values().next().value.end()
}

/**
 * open(conversationId, cursor, signal) -> Promise<Response>；
 * onEvent(conversationId, event, data, { gap }) 收 client_action / doc_stream_data / doc_stream_end。
 */
export function createBackgroundRunFollower({ open, onEvent, idleMs = IDLE_MS, retryMs = RETRY_MS, silentMs = SILENT_MS }) {
  const owner = {}

  const remember = ({ id, seq, serverRun }) => {
    handled.delete(id)
    handled.set(id, { seq, serverRun, owner })
    if (handled.size > MAX_HANDLED) handled.delete(handled.keys().next().value)
  }

  const end = run => {
    if (run.ended) return
    run.ended = true
    clearTimeout(run.idle)
    clearTimeout(run.retry)
    clearTimeout(run.silent)
    run.controller?.abort()
    if (runs.get(run.id) === run) runs.delete(run.id)
    if (run.seq) remember(run)
  }

  const finishing = run => {
    if (!run.idle) run.idle = setTimeout(() => end(run), idleMs)
  }

  const dispatch = (run, event, data, id) => {
    if (event === 'superseded') return end(run)
    if (event === 'connected') {
      // 后端重启过：原来那一轮没有了，序号也从头计
      if (run.serverRun && data !== run.serverRun) {
        run.seq = 0
        return end(run)
      }
      run.serverRun = data
      return
    }
    const seq = Number(id)
    let gap = false
    if (id && Number.isFinite(seq)) {
      if (seq <= run.seq) return
      gap = run.seq > 0 && seq !== run.seq + 1
      run.seq = seq
    }
    if (event === 'run_state') {
      let status
      try { status = JSON.parse(data).status } catch { return }
      if (status && status !== 'RUNNING') finishing(run)
      else { clearTimeout(run.idle); run.idle = null }
      return
    }
    if (event === 'bubble_end' || event === 'error' || event === 'cancelled') return finishing(run)
    if (id) { clearTimeout(run.idle); run.idle = null }
    if (event === 'client_action' || event === 'doc_stream_data' || event === 'doc_stream_end' || gap) {
      onEvent(run.id, event, data, { gap })
    }
  }

  const listen = async run => {
    const controller = run.controller = new AbortController()
    const alive = () => {
      clearTimeout(run.silent)
      run.silent = setTimeout(() => controller.abort(), silentMs)
    }
    try {
      alive()
      const response = await open(run.id, run.seq ? String(run.seq) : '', controller.signal)
      if (!response.ok) throw new Error(`SSE Connection Failed: ${response.status}`)
      run.retries = 0
      const reader = response.body.getReader()
      const decoder = new TextDecoder()
      let pending = ''
      while (!run.ended) {
        const { done, value } = await reader.read()
        if (done || run.ended) break
        alive()
        pending += decoder.decode(value, { stream: true })
        const frames = pending.split(/\r?\n\r?\n/)
        pending = frames.pop()
        for (const frame of frames) {
          let event = null, id = '', data = []
          for (const line of frame.split(/\r?\n/)) {
            if (line.startsWith('event:')) event = line.slice(6).trim()
            else if (line.startsWith('id:')) id = line.slice(3).trim()
            else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''))
          }
          if (!run.ended && event) dispatch(run, event, data.join('\n'), id)
        }
      }
    } catch (e) {
      if (!run.ended) console.warn('[AgentStream] background connection lost:', e && e.message)
    } finally {
      clearTimeout(run.silent)
    }
    if (run.ended) return
    if (++run.retries > MAX_RETRIES) return end(run)
    run.retry = setTimeout(() => listen(run), retryMs)
  }

  return {
    /** 这个面板开着、收起 */
    panelOpened() { panels.add(owner); keepUnder(0) },
    panelClosed() { panels.delete(owner) },
    /** 接着听 id 这段对话；seq/serverRun 是主连接离开时收到的位置。 */
    follow(id, seq, serverRun) {
      if (!id || runs.has(id)) return
      keepUnder(1)
      const run = { id, owner, end: () => end(run), seq: seq || 0, serverRun, retries: 0, idle: null, ended: false }
      runs.set(id, run)
      listen(run)
    },
    /** 主连接要接回 id：停下来，并返回已经处理到的序号（没跟随过为 0）和它属于后端哪一次启动。要在主连接建连之前调。 */
    stop(id) {
      runs.get(id)?.end()
      const { seq = 0, serverRun = null } = handled.get(id) || {}
      handled.delete(id)
      return { seq, serverRun }
    },
    /** 这一份还有没有在跟的 */
    following: () => [...runs.values()].some(run => run.owner === owner),
    /** 只停自己跟的，别的格的不动 */
    stopAll() {
      for (const run of [...runs.values()]) if (run.owner === owner) run.end()
      for (const [id, item] of [...handled]) if (item.owner === owner) handled.delete(id)
    },
  }
}
