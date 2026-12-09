// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { formatAskUserAnswer } from './askUserAnswer.mjs'
import { visibleChatTimeline } from '../components/AgentMessage/chatTimeline.mjs'

const ACTIVE = new Set(['starting', 'running', 'waiting', 'checking', 'stopping', 'paused'])
const copy = value => JSON.parse(JSON.stringify(value))

// The map pipeline predates structured questions. Its checkpoint result already
// contains the exact user-facing questions; use that block if the model leaves
// it in ordinary prose. Never surface the internal next-step instructions.
function checkpointQuestion(bubble) {
  const tools = (bubble?.processes || []).flatMap(p => p.items || []).filter(i => i.type === 'tool')
  const checkpoint = tools.findLast(i => i.status === 'success' && /^\s*litigation_checkpoint\s*\(/.test(i.code))
  if (!checkpoint || tools.some(i => i.status === 'success' && /^\s*litigation_render\s*\(/.test(i.code))) return null
  const marker = '\n\n────────── 以下是给你（AI）的执行指引'
  const end = checkpoint.output.indexOf(marker)
  if (end < 0) return null
  const text = checkpoint.output.slice(0, end).trim()
  return text ? { text, options: [], descriptions: [], answered: false } : null
}

// Last resort while the run is AWAITING_INPUT but the reply has no structured
// question: ask with the reply's own prose and accept a free-form answer instead
// of failing the run (dev-board#1713). Drop the internal guidance block and any
// line naming tools or protocol so the confirmation never shows AI-internal text.
const INTERNAL_LINE = /litigation_\w+|modelFilesJson|questionProtocol|给你（AI）|不要发给用户|<\/?[a-z_]+[\s>]/i
function proseQuestion(bubble) {
  if (!bubble || bubble.role === 'USER') return null
  const body = String(bubble.content || '').split(/─{2,}[^\n]*给你（AI）/)[0]
  const text = body.split('\n').filter(line => !INTERNAL_LINE.test(line)).join('\n').trim()
  return text ? { text, options: [], descriptions: [], answered: false } : null
}

// A <question> that repeats the tool guidance (dev-board#1965: 「原样问用户（整份还是取几段），
// 答案传 stage=budget。」) is not a question. Show the timeline step's own list instead:
// its text before the AI guidance block, without the pipeline command hints.
const LEAKED_GUIDANCE = /stage\s*=|litigation_\w+|modelFilesJson|给你（AI）|不要发给用户/
function timelineStepQuestion(bubble) {
  const tools = (bubble?.processes || []).flatMap(p => p.items || []).filter(i => i.type === 'tool'
    && i.status === 'success' && /^\s*litigation_timeline_(?:start|step)\s*\(/.test(i.code))
  const output = String(tools.at(-1)?.output || '')
  const body = output.split(/─{2,}\s*(?:以下是)?给你（AI）|── 句子清单/)[0]
  const text = body.split('\n').filter(line => !/pipeline\.py/.test(line))
    .map(line => line.replace(/然后跑[:：].*$/, '').trimEnd())
    .filter(line => !INTERNAL_LINE.test(line)).join('\n').trim()
  return text ? { text, options: [], descriptions: [], answered: false } : null
}

// B5-2132: the pipeline's numbering hint is Chinese (「报编号即可，可多选，或报「全部」」). The model translates
// the question but often keeps the hint; outside a Chinese UI drop it to the end of its line.
const PIPELINE_HINT = /[ \t]*[（(]?[ \t]*报编号即可[^\n]*/g

// dev-board#2152: the delivery note opened with 'The render completed successfully and the user has confirmed
// delivery as a summary. I'll deliver now.' Leading paragraphs that talk about the lawyer in the third person or
// announce the delivery are dropped; the prompt asks for this too. Never drops the last paragraph.
// Real DeepSeek run 48256927549 also opened with 'The figure is confirmed and delivered. Here is the final summary:'.
const META_LEAD = /\bthe user\b|\bI(?:'ll| will) (?:now )?deliver\b|\bdeliver(?:ing)? now\b|\bconfirmed and delivered\b|\bhere is the (?:final )?summary\b|用户已|用[户戶]確認|我现在交付|现在交付|現在交付/i
function dropMetaLead(reply) {
  const paras = reply.split(/\n\s*\n/)
  while (paras.length > 1 && META_LEAD.test(paras[0])) paras.shift()
  return paras.join('\n\n')
}

// The model's text between tool calls is stored as one string. Chat renders each slice beside its tool
// block; this panel shows plain text, so keep the slices apart (B5-2132: 'render the figureTwo items').
// The reply is the text after the last tool block: the delivery note, not the narration before it.
function answerText(bubble) {
  const content = bubble.content || ''
  const slices = [], reply = []
  for (const entry of visibleChatTimeline(bubble)) {
    if (entry.type === 'execution') reply.length = 0
    if (entry.type !== 'text') continue
    const slice = content.slice(entry.start, entry.end).trim()
    if (slice) { slices.push(slice); reply.push(slice) }
  }
  return { content: slices.join('\n\n'), reply: dropMetaLead(reply.join('\n\n')) }
}

// QA N8 (dev-board#2053): an answer that declines the diagram. Options are written by the model in the
// UI language, so this matches the stop wording rather than an option index. Narrow on purpose: an
// unmatched stop still shows the honest failure card; a false match would hide a real failure.
const STOP_CHOICE = /不出图|不画了|不用画|不要画|先不画|不生成|don'?t\s+(?:draw|make|create|generate)|do\s+not\s+(?:draw|make|create|generate)|no\s+(?:diagram|chart|figure)\b/i

// Owns a dedicated native Agent stream, never a ChatInterface or its preferences.
// Persist the submission ID before sending: a lost HTTP receipt is retried through
// the existing inbox idempotency boundary, not by starting another conversation.
export function createLitigationGeneration({ stream, api, storage, isCurrent, openFile, changed,
  text, chineseUi = () => true, uuid = () => crypto.randomUUID(), now = () => Date.now() }) {
  stream.setConversationScope('litigation-visual')
  let task = null
  let disposed = false
  let submitting = false
  let checking = null
  let restoring = null
  const current = () => !disposed && isCurrent()
  const persist = () => { if (current() && task) storage.save(copy(task)) }
  const last = () => stream.bubbles.value.at(-1)
  const pending = (prompt, clientRequestId = uuid(), extra = {}) => ({ ...extra, clientRequestId,
    displayText: extra.displayText || prompt, prompt: `${prompt}\n\n${text('questionProtocol')}` })
  const requireCurrent = () => { if (!current()) throw new Error(text('contextChanged')) }
  const transcript = () => stream.bubbles.value.map(bubble => {
    if (bubble.role === 'USER') return { role: bubble.role, content: bubble.displayContent || '' }
    const answer = answerText(bubble)
    const extra = [bubble.question?.text || checkpointQuestion(bubble)?.text,
      ...(bubble.artifacts || []).filter(artifact => ['implementation_plan', 'plan'].includes(artifact.type))
        .map(artifact => artifact.data?.content)]
    return { role: bubble.role, content: [answer.content, ...extra].filter(Boolean).join('\n\n').trim(),
      reply: [answer.reply, ...extra].filter(Boolean).join('\n\n').trim() }
  }).filter(message => message.content)
  const view = () => task ? copy({ messages: transcript(), taskId: task.id, phase: task.phase, message: task.message || '',
    question: task.question || null, startedAt: task.startedAt, resultFileId: task.resultFileId || null }) : { phase: 'idle' }
  // Output from this round, or (for answer rounds) from an earlier round of the same generation.
  const hasOutput = () => !!(task.outputIds.length || stream.fileChanges.value.length
    || (task.intent !== 'message' && task.deliveredIds?.length))
  const setPhase = (phase, message = '') => { task.phase = phase; task.message = message; persist() }

  stream.onClientAction(action => {
    if (!current() || !task || !ACTIVE.has(task.phase)) return
    // Only the diagram delivery signal is relevant. Never forward editor commands
    // from this task to the user's currently focused document.
    if (action.action === 'doc_open_file' && action.fileId) {
      task.outputIds = [...new Set([...task.outputIds, String(action.fileId)])]
      persist()
    }
  })

  async function recover({ terminal = false } = {}) {
    if (restoring) return restoring
    restoring = (async () => {
      if (!task.scoped) {
        await api.issue(task.conversationId)
        requireCurrent()
        task.scoped = true
        persist()
      }
      const [inbox, history] = await Promise.all([api.inbox(task.conversationId), api.history(task.conversationId)])
      requireCurrent()
      const entry = inbox.items?.find(item => item.clientRequestId === task.pending?.clientRequestId)
      task.accepted ||= !!entry || !!task.pending?.clientRequestId && history.some(message => message.clientRequestId === task.pending.clientRequestId)
      stream.resetSSE()
      stream.setConversationId(task.conversationId)
      stream.clearBubbles()
      let userRequestId = null
      let userCount = 0
      for (const message of history) {
        if (message.role?.toUpperCase() === 'ASSISTANT') {
          const bubble = stream.parseAssistantHistory(message.content || '', message.reasoning)
          if (message.id != null) bubble.id = message.id
          bubble.dbMessageId = message.id
          bubble.originClientRequestId = message.clientRequestId || userRequestId
          stream.bubbles.value.push(bubble)
        } else {
          const previous = last()
          if (previous?.question) previous.question.answered = true
          userRequestId = message.clientRequestId
          userCount++
          const displayContent = message.displayContent || (userCount === 1 ? text('startPrompt')
            : String(message.content || '').split(`\n\n${text('questionProtocol')}`)[0])
          stream.bubbles.value.push({ role: 'USER', content: message.content, displayContent, clientRequestId: message.clientRequestId })
        }
      }
      await stream.loadConversationMetadata(task.conversationId)
      requireCurrent()
      // Metadata spans the conversation; only this round may certify a new result.
      const latest = last()
      const currentRound = latest?.originClientRequestId === task.pending?.clientRequestId || (task.round || 1) === 1
      stream.fileChanges.value = stream.fileChanges.value.filter(change => currentRound && (
        change.assistantMessageId != null ? latest?.dbMessageId != null && String(change.assistantMessageId) === String(latest.dbMessageId)
          : (task.round || 1) === 1))
      if (terminal) return
      stream.agentRunStatus.value = inbox.status || null
      stream.isStreaming.value = inbox.status === 'RUNNING'
      stream.agentAwaitingInput.value = inbox.status === 'AWAITING_INPUT'
      // No matching receipt means the persisted request may never have reached
      // the server. Keep its ID and offer retry instead of waiting indefinitely.
      if (!task.accepted) setPhase('failed', text('failed'))
      else if (!inbox.status) {
        if (last()?.question && !last().question.answered) {
          stream.agentAwaitingInput.value = true
          setPhase('running')
        } else if (hasOutput()) {
          stream.agentRunStatus.value = 'FINISHED'
          setPhase('running')
        } else setPhase('paused', text('paused'))
      } else if (task.phase !== 'stopping') setPhase('running')
      if (!await stream.reattachSSE(task.conversationId)) throw new Error(text('reconnect'))
      requireCurrent()
    })().finally(() => { restoring = null })
    return restoring
  }

  async function restore() {
    if (restoring) return restoring
    if (task || disposed) return
    const saved = storage.load()
    if (!saved?.id || !saved.conversationId) return
    task = saved
    stream.setConversationId(task.conversationId)
    try { await recover({ terminal: !ACTIVE.has(task.phase) && task.phase !== 'failed' }) }
    catch (error) { if (current()) setPhase('failed', error.message) }
  }

  async function checkResult() {
    if (checking) return checking
    const captured = task
    setPhase('checking')
    checking = (async () => {
      try {
        const diagrams = await api.diagrams()
        if (!current() || task !== captured) return
        // A pre-existing gallery entry, or another concurrent task's new diagram,
        // must not turn a failed generation into success. Correlate actual file IDs.
        // A diagram an earlier answer round of this generation delivered still counts: the model may
        // deliver and then ask (QA 0.94.1 N19: round 9 wrote the files and asked, round 10 only replied).
        // A free-form follow-up (intent 'message') must not re-certify an old diagram.
        const earlier = task.intent === 'message' ? [] : task.deliveredIds || []
        const ids = new Set([...task.outputIds, ...earlier, ...stream.fileChanges.value.map(f => String(f.fileId || ''))])
        const changedNames = stream.fileChanges.value.map(f => f.fileName).filter(Boolean)
        const diagram = diagrams.find(d => [d.drawioFileId, d.svgFileId, d.pngFileId].some(id => id && ids.has(String(id)))
          || (!task.baselineFolders?.includes(String(d.folderId)) && changedNames.some(name => name === d.name || name.startsWith(d.name + '.'))))
        if (!diagram) {
          if (task.intent === 'message' && last()?.content?.trim()) {
            task.question = null
            setPhase('completed')
            return
          }
          if (task.declined) {
            task.question = null
            setPhase('cancelled')
            return
          }
          setPhase('failed', text('noDiagram'))
          return
        }
        task.resultFileId = diagram.drawioFileId || diagram.svgFileId
        task.question = null
        setPhase('completed')
        changed()
        if (!task.opened) {
          task.opened = true
          persist()
          try { await openFile(task.resultFileId) }
          catch { if (current()) { task.message = text('openFailed'); persist() } }
        }
      } catch (error) {
        if (current() && task === captured) setPhase('failed', error.message)
      }
    })().finally(() => { checking = null })
    return checking
  }

  async function observe() {
    requireCurrent()
    await restore()
    if (!task || submitting || !ACTIVE.has(task.phase)) return view()
    const status = stream.agentRunStatus.value
    // The inbox snapshot may say RUNNING just before the reconnect reports a
    // terminal state. That authoritative state ends this task's local busy flag.
    if (status && status !== 'RUNNING') stream.isStreaming.value = false
    const bubble = last()
    const question = bubble?.question || (status === 'FINISHED' ? checkpointQuestion(bubble) : null)
    if (status === 'CANCELLED') setPhase('cancelled')
    else if (status === 'ERROR') setPhase('failed', bubble?.content?.trim() || text('failed'))
    else if (task.phase === 'stopping') {
      if (status === 'FINISHED') await checkResult()
      else if (!stream.isStreaming.value && [null, 'AWAITING_INPUT', 'PAUSED', 'INTERRUPTED', 'AWAITING_APPROVAL'].includes(status)) setPhase('cancelled', task.message)
      else if (now() - task.stoppingAt > 15000) task.message = text('stopUnconfirmed')
    } else if (status === 'AWAITING_APPROVAL') {
      const plan = (bubble?.artifacts || []).findLast(artifact => ['implementation_plan', 'plan'].includes(artifact.type)
        && artifact.status === 'draft' && artifact.data?.content?.trim())
      if (plan) {
        task.question = { text: plan.data.content.trim(), options: [], descriptions: [], answered: false,
          key: `${task.pending?.clientRequestId || task.conversationId}:approval:${plan.id || 'current'}` }
        setPhase('waiting')
      } else setPhase('paused', text('paused'))
    } else if (['PAUSED', 'INTERRUPTED'].includes(status)) setPhase('paused', text('paused'))
    else if ((status === 'AWAITING_INPUT' || stream.agentAwaitingInput.value || question) && !stream.isStreaming.value) {
      let q = question
      if ((!q || q.answered) && status === 'AWAITING_INPUT') {
        // The live bubble may have lost the markup; re-read the persisted history once per round.
        const round = task.pending?.clientRequestId || task.conversationId
        if (task.questionRecovered !== round) {
          task.questionRecovered = round
          try { await recover(); requireCurrent() } catch { if (!current()) return view() }
          // The server already has the answer (last message is the user's, or the run is going): the
          // awaiting signal was the previous round's. "Failed" is terminal and would hide the result
          // this round still delivers (patrol 1203-1630, 1205-1350).
          if (stream.isStreaming.value || stream.agentRunStatus.value === 'RUNNING' || last()?.role === 'USER') {
            setPhase('running')
            return view()
          }
          q = last()?.question
        }
        if (!q || q.answered) q = proseQuestion(last())
      }
      if (q && !q.answered && LEAKED_GUIDANCE.test(q.text)) {
        // The step list is printed by the pipeline in Chinese. In other UI languages keep the model's
        // translated question and drop only the leaked lines (QA N8); fall back to the list if nothing is left.
        const kept = chineseUi() ? '' : q.text.split('\n').filter(line => !LEAKED_GUIDANCE.test(line)).join('\n').trim()
        q = kept ? { ...q, text: kept } : timelineStepQuestion(last())
      }
      if (q && !q.answered && !chineseUi()) q = { ...q, text: q.text.replace(PIPELINE_HINT, '').trim() }
      if (!q || q.answered) setPhase('failed', text('missingQuestion'))
      else {
        task.question = { ...copy(q), text: q.text,
          key: `${task.pending.clientRequestId}:${q.id || q.text}` }
        setPhase('waiting')
      }
    } else if (status === 'FINISHED' && !stream.isStreaming.value) await checkResult()
    else if (!status && !stream.isStreaming.value) {
      if (hasOutput()) await checkResult()
      else setPhase(task.accepted ? 'paused' : 'failed', text(task.accepted ? 'paused' : 'failed'))
    } else if (status === 'RUNNING' || stream.isStreaming.value) {
      setPhase('running', stream.linkStatus.value.state === 'reconnecting' ? text('reconnect') : '')
    }
    return view()
  }

  async function submit() {
    if (submitting) return
    submitting = true
    const captured = task
    setPhase('starting')
    try {
      await api.authorize()
      requireCurrent()
      if (captured !== task || task.phase === 'stopping') return
      const receipt = await stream.sendMessage({ ...task.pending, projectId: task.projectId,
        modelId: task.modelId, mode: 'AGENT', skillIds: ['litigation-visual'] })
      if (!current() || task !== captured) return
      if (!receipt) {
        setPhase('failed', last()?.content?.trim() || text('failed'))
      } else {
        task.accepted = true
        if (task.phase !== 'stopping') setPhase('running')
        else await stream.abort()
      }
    } catch (error) {
      if (current() && task === captured) setPhase('failed', error.message)
    } finally {
      submitting = false
      if (current()) await observe()
    }
  }

  async function generate(params) {
    if (task && ACTIVE.has(task.phase)) return view()
    const input = { scope: String(params.scope || '').slice(0, 10000), diagramHint: String(params.diagramHint || '').slice(0, 2000) }
    if (task?.phase === 'failed' && task.pending && JSON.stringify(input) === JSON.stringify(task.input)) {
      // Reconcile before replaying a lost ACK. sendMessage would otherwise mark
      // an already delivered question answered and replace it with an empty turn.
      try { await recover(); await observe() }
      catch (error) { setPhase('failed', error.message); return view() }
      if (ACTIVE.has(task.phase) || task.phase === 'completed') return view()
      if (task.accepted) { task.pending = pending(text('continuePrompt'), uuid(), { displayText: text('continueDisplay') }); task.accepted = false }
      task.question = null
      persist()
      void submit()
      return view()
    }
    const previous = task
    // Every "start" is a fresh conversation (dev-board#1713): reusing the previous
    // one let its reasoning leak into the next confirmation. Follow-ups use `message`.
    task = { id: uuid(), projectId: api.projectId, phase: 'starting', input, startedAt: now(),
      round: 1, intent: 'generate', outputIds: [], pending: null, accepted: false }
    const captured = task
    // Return the acknowledgement immediately; the work is owned by the workbench,
    // so hiding/recreating the plugin iframe does not lose progress or errors.
    submitting = true
    void (async () => {
      try {
        await api.authorize()
        requireCurrent()
        task.baselineFolders = (await api.diagrams()).map(d => String(d.folderId))
        requireCurrent()
        const kickoff = await api.kickoff(input)
        requireCurrent()
        if (!kickoff?.prompt) throw new Error(text('failed'))
        const issued = await api.issue()
        requireCurrent()
        if (!issued?.conversationId) throw new Error(text('failed'))
        task.conversationId = issued.conversationId
        task.scoped = true
        task.modelId = await api.model()
        requireCurrent()
        task.pending = pending(kickoff.prompt, params.clientRequestId || uuid(), {
          displayText: [text('startPrompt'), input.diagramHint, input.scope].filter(Boolean).join(' · ') })
        stream.clearBubbles()
        stream.fileChanges.value = []
        stream.setConversationId(task.conversationId)
        stream.agentRunStatus.value = null
        stream.agentAwaitingInput.value = false
        persist()
      } catch (error) {
        if (current() && task === captured) setPhase('failed', error.message)
      } finally { submitting = false }
      if (current() && task === captured && task.phase === 'starting') await submit()
      else if (current() && task === captured && task.phase === 'stopping') setPhase('cancelled')
    })()
    return view()
  }

  return {
    observe,
    async request(operation, params = {}) {
      requireCurrent()
      await restore()
      if (operation === 'generation') return observe()
      if (operation === 'generate') return generate(params)
      if (!task || params.taskId !== task.id) throw new Error(text('contextChanged'))
      if (operation === 'stop') {
        if (!ACTIVE.has(task.phase)) return view()
        if (['waiting', 'paused'].includes(task.phase) && !stream.isStreaming.value) {
          task.question = null
          setPhase('cancelled')
          return view()
        }
        task.stoppingAt = now()
        setPhase('stopping')
        if (task.conversationId) void stream.abort()
        else if (!submitting) setPhase('cancelled')
        return view()
      }
      if (operation === 'message') {
        if (task.phase !== 'completed') throw new Error(text('staleQuestion'))
        const message = String(params.message || '').trim().slice(0, 4000)
        if (!message) throw new Error(text('emptyAnswer'))
        task.pending = pending(message)
        task.declined = false
        task.intent = 'message'
        task.accepted = false
        task.question = null
      } else if (operation === 'answer') {
        if (task.phase !== 'waiting' || params.questionKey !== task.question?.key) throw new Error(text('staleQuestion'))
        const q = task.question
        const answer = params.answer || {}
        const selected = Array.isArray(answer.selected) ? answer.selected : []
        if (selected.some(value => !q.options.includes(value)) || (!q.multiSelect && selected.length > 1)) throw new Error(text('staleQuestion'))
        // Nothing chosen = the user accepts the defaults the question states (dev-board#1974).
        const other = String(answer.other || '').trim().slice(0, 4000) || (selected.length ? '' : text('defaultAnswer'))
        const formatted = formatAskUserAnswer({ id: q.id, question: q.text, selected, other })
        if (!formatted) throw new Error(text('emptyAnswer'))
        task.pending = pending(formatted.prompt, uuid(), { displayText: formatted.displayText })
        task.accepted = false
        task.question = null
        task.declined = STOP_CHOICE.test([...selected, other].join(' '))
      } else if (operation === 'continue') {
        if (!['failed', 'paused'].includes(task.phase)) return view()
        if (task.phase === 'failed') return generate(task.input)
        if (task.accepted) { task.pending = pending(text('continuePrompt'), uuid(), { displayText: text('continueDisplay') }); task.accepted = false }
        if (!task.pending) return generate(task.input)
      } else throw new Error('Unknown litigation operation')
      task.deliveredIds = [...new Set([...(task.deliveredIds || []), ...task.outputIds,
        ...stream.fileChanges.value.map(f => String(f.fileId || '')).filter(Boolean)])]
      task.outputIds = []
      task.opened = false
      task.round = (task.round || 1) + 1
      stream.fileChanges.value = []
      persist()
      void submit()
      return view()
    },
    async revoke(message) {
      if (!task || !ACTIVE.has(task.phase)) return
      if (['waiting', 'paused'].includes(task.phase) && !stream.isStreaming.value) {
        task.question = null
        setPhase('cancelled', message)
        return
      }
      task.stoppingAt = now()
      setPhase('stopping', message)
      await stream.abort()
    },
    dispose() {
      // The saved dedicated conversation can be reattached when the project is
      // reopened. Do not cancel an already accepted run merely for hiding a pane.
      persist()
      disposed = true
      stream.setConversationId(null)
      stream.resetSSE()
    }
  }
}
