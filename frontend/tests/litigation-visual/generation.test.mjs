// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { createLitigationGeneration } from '../../src/utils/litigationGeneration.mjs'
import { buildAgentStreamFactory } from '../_lib/agent-stream-factory.mjs'

const flush = async () => { for (let i = 0; i < 8; i++) await new Promise(resolve => setImmediate(resolve)) }
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r }); return { promise, resolve } }

function fixture(t, saved = null, extra = {}) {
  const posts = [], opened = [], connections = []
  let failPost = false, authorized = true, current = true, count = 0, clock = 1000, metadata = null
  let diagrams = [], kickoffWait = null, resultWait = null
  const stream = buildAgentStreamFactory({
    expose: 'handleEvent',
    console: { log() {}, warn() {}, error() {} },
    setInterval: () => 1, clearInterval() {},
    getConversationMetadata: async () => metadata,
    fetch: async (url, options = {}) => {
      if (url.endsWith('/chat')) {
        posts.push(JSON.parse(options.body))
        if (failPost) throw new Error('synthetic connection failure')
        return { ok: true, json: async () => ({ status: 'accepted', messageId: `m-${posts.length}`, state: 'applied' }) }
      }
      if (url.includes('/cancel/')) return { ok: true, json: async () => ({ cancelled: true }) }
      if (url.includes('/connect/')) {
        let controller
        const body = new ReadableStream({ start(c) { controller = c } })
        options.signal.addEventListener('abort', () => { try { controller.close() } catch {} }, { once: true })
        connections.push(url)
        return { ok: true, body }
      }
      return { ok: true, json: async () => [] }
    },
  })
  let history = [], inbox = { items: [], status: null }
  const api = { projectId: 42,
    authorize: async () => { if (!authorized) throw new Error('disabled') },
    kickoff: async () => { if (kickoffWait) await kickoffWait; return { prompt: '诉讼可视化：合成材料' } },
    issue: async () => ({ conversationId: `conv-chart-${++count}` }),
    model: async () => 'chosen-model',
    diagrams: async () => { if (resultWait) await resultWait; return diagrams },
    history: async () => history,
    inbox: async () => inbox,
  }
  const generation = createLitigationGeneration({ stream, api, isCurrent: () => current,
    storage: { load: () => saved, save: value => { saved = value } },
    text: key => key, uuid: () => `request-${++count}`, now: () => clock,
    openFile: async id => { opened.push(id) }, changed() {}, ...extra,
  })
  t.after(() => generation.dispose())
  const start = async () => {
    const snapshot = await generation.request('generate', { scope: '合成材料 (ID: 1)', diagramHint: '当事人法律关系图', clientRequestId: 'first-request' })
    await flush()
    return snapshot
  }
  const event = (name, data) => stream.handleEvent(name, typeof data === 'string' ? data : JSON.stringify(data))
  return { generation, stream, posts, opened, connections, start, event, saved: () => saved,
    set: values => {
      if ('diagrams' in values) diagrams = values.diagrams
      if ('authorized' in values) authorized = values.authorized
      if ('current' in values) current = values.current
      if ('failPost' in values) failPost = values.failPost
      if ('kickoffWait' in values) kickoffWait = values.kickoffWait
      if ('resultWait' in values) resultWait = values.resultWait
      if ('clock' in values) clock = values.clock
      if ('history' in values) history = values.history
      if ('inbox' in values) inbox = values.inbox
      if ('metadata' in values) metadata = values.metadata
    },
  }
}

test('start uses its own native stream and stays busy after the inbox ACK; repeated clicks send once', async t => {
  const f = fixture(t)
  assert.equal((await f.start()).phase, 'starting')
  assert.equal((await f.generation.observe()).phase, 'running')
  await f.start()
  assert.equal(f.posts.length, 1)
  assert.equal(f.posts[0].conversationId, f.saved().conversationId)
  assert.equal(f.posts[0].model, 'chosen-model')
  assert.deepEqual(f.posts[0].skillIds, ['litigation-visual'])
  assert.equal(f.posts[0].conversationScope, 'litigation-visual')
  assert.match(f.connections[0], /[?]conversationScope=litigation-visual$/)
  assert.equal(f.opened.length, 0)
})

test('native question markup is answered on the same stream with the explicit selected choices', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<question>确认当事人关系？<option>按材料确认</option><option>需要修改</option></question>')
  f.event('bubble_end', { status: 'awaiting_input' })
  const waiting = await f.generation.observe()
  assert.equal(waiting.phase, 'waiting')
  assert.equal(waiting.question.text, '确认当事人关系？')
  assert.deepEqual(waiting.question.options, ['按材料确认', '需要修改'])
  await assert.rejects(f.generation.request('answer', { taskId: waiting.taskId, questionKey: 'old', answer: { selected: ['按材料确认'] } }), /staleQuestion/)
  await f.generation.request('answer', { taskId: waiting.taskId, questionKey: waiting.question.key, answer: { selected: ['需要修改'], other: '不要红色强调' } })
  await flush()
  assert.equal(f.posts.length, 2)
  assert.equal(f.posts[1].conversationId, f.posts[0].conversationId)
  assert.match(f.posts[1].message, /需要修改/)
  assert.match(f.posts[1].message, /不要红色强调/)
  assert.deepEqual(f.posts[1].skillIds, ['litigation-visual'])
})

test('a question that copies the model guidance shows the timeline step list instead (dev-board#1965)', async t => {
  const f = fixture(t)
  await f.start()
  const offer = '读完《合成材料》，共 12 句，其中 5 句是已发生的事实。\n可以整份还原，也可以只取其中几个部分：\n\n  1. 签约与交货\n  2. 付款\n报编号即可，可多选，也可全选，或者让我替你定。\n然后跑：python3 /x/pipeline.py budget 2      （或 budget all）\n\n──给你（AI）──上面若含要问用户的清单，用 <question>+<option> 原样转述后停下等回复。'
  f.event('text_delta', `<process><tool_code>litigation_timeline_step(stage="offer")</tool_code><tool_output status="SUCCESS">${offer}</tool_output></process><question>原样问用户（整份还是取几段），答案传 stage=budget。</question>`)
  f.event('bubble_end', { status: 'awaiting_input' })
  const waiting = await f.generation.observe()
  assert.equal(waiting.phase, 'waiting')
  assert.doesNotMatch(waiting.question.text, /stage=|原样问用户|给你（AI）|pipeline\.py|然后跑/)
  assert.match(waiting.question.text, /可以整份还原/)
  assert.match(waiting.question.text, /1\. 签约与交货/)
  assert.match(waiting.question.text, /报编号即可/)
})

test('in a non-Chinese UI a question that leaks guidance keeps the translated question from the model, minus the leak (QA N8)', async t => {
  const f = fixture(t, null, { chineseUi: () => false })
  await f.start()
  const offer = '可以整份还原，也可以只取其中几个部分：\n  1. 签约与交货\n  2. 付款\n──给你（AI）──上面若含要问用户的清单，用 <question>+<option> 原样转述后停下等回复。'
  f.event('text_delta', `<process><tool_code>litigation_timeline_step(stage="offer")</tool_code><tool_output status="SUCCESS">${offer}</tool_output></process><question>Use the whole material or only some parts?\n1. Signing and delivery\n2. Payment\nReply with numbers (answer goes to stage=budget).</question>`)
  f.event('bubble_end', { status: 'awaiting_input' })
  const waiting = await f.generation.observe()
  assert.equal(waiting.phase, 'waiting')
  assert.match(waiting.question.text, /Use the whole material/)
  assert.match(waiting.question.text, /1\. Signing and delivery/)
  assert.doesNotMatch(waiting.question.text, /stage=|可以整份还原|给你（AI）/)
})

test('in a non-Chinese UI the pipeline numbering hint is dropped from a translated question (B5-2132)', async t => {
  const f = fixture(t, null, { chineseUi: () => false })
  await f.start()
  f.event('text_delta', '<question>Which materials should the timeline be built from? (报编号即可，可多选，或报「全部」)\n- [1] 01-complaint.doc</question>')
  f.event('bubble_end', { status: 'awaiting_input' })
  const waiting = await f.generation.observe()
  assert.equal(waiting.phase, 'waiting')
  assert.equal(waiting.question.text, 'Which materials should the timeline be built from?\n- [1] 01-complaint.doc')
})

test('a third-person lead-in before the delivery note is not shown as the reply (dev-board#2152)', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<process><tool_code>litigation_timeline_render(x=1)</tool_code><tool_output status="SUCCESS">ok</tool_output></process>')
  f.event('text_delta', "The figure is already saved in the project. The render completed successfully and the user has confirmed delivery as a summary. I'll deliver now.\n\nThe figure is complete and saved to the project.\n\n**Structure**: 12 events.")
  f.event('client_action', { action: 'doc_open_file', fileId: 71 })
  f.set({ diagrams: [{ folderId: 70, name: '合成关系', drawioFileId: 71, svgFileId: 72 }] })
  f.event('bubble_end', { status: 'finished' })
  const done = await f.generation.observe()
  assert.equal(done.phase, 'completed')
  assert.equal(done.messages.at(-1).reply, 'The figure is complete and saved to the project.\n\n**Structure**: 12 events.')
})

test('a "confirmed and delivered, here is the final summary" lead-in is not shown as the reply (dev-board#2152, real DeepSeek)', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<process><tool_code>litigation_timeline_render(x=1)</tool_code><tool_output status="SUCCESS">ok</tool_output></process>')
  f.event('text_delta', 'The figure is confirmed and delivered. Here is the final summary:\n\n**Figure:** Steel supply dispute chronology.')
  f.event('client_action', { action: 'doc_open_file', fileId: 71 })
  f.set({ diagrams: [{ folderId: 70, name: '合成关系', drawioFileId: 71, svgFileId: 72 }] })
  f.event('bubble_end', { status: 'finished' })
  const done = await f.generation.observe()
  assert.equal(done.messages.at(-1).reply, '**Figure:** Steel supply dispute chronology.')
})

test('narration between tool calls stays apart and the reply is the delivery note after the last tool (B5-2132)', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', 'Now I will build the items and render the figure')
  f.event('text_delta', '<process><tool_code>litigation_timeline_render(x=1)</tool_code><tool_output status="FAILURE">too long</tool_output></process>')
  f.event('text_delta', 'Two items were too long; shortening them')
  f.event('text_delta', '<process><tool_code>litigation_timeline_render(x=2)</tool_code><tool_output status="SUCCESS">ok</tool_output></process>')
  f.event('text_delta', 'The figure is ready in the project.')
  f.event('client_action', { action: 'doc_open_file', fileId: 71 })
  f.set({ diagrams: [{ folderId: 70, name: '合成关系', drawioFileId: 71, svgFileId: 72 }] })
  f.event('bubble_end', { status: 'finished' })
  const done = await f.generation.observe()
  assert.equal(done.phase, 'completed')
  const reply = done.messages.at(-1)
  assert.equal(reply.content, 'Now I will build the items and render the figure\n\nTwo items were too long; shortening them\n\nThe figure is ready in the project.')
  assert.equal(reply.reply, 'The figure is ready in the project.')
})

test('an empty answer accepts the defaults the question states instead of being rejected (dev-board#1974)', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<question>出图前请确认三件事。不回 = 1</question>')
  f.event('bubble_end', { status: 'awaiting_input' })
  const waiting = await f.generation.observe()
  assert.equal(waiting.phase, 'waiting')
  await f.generation.request('answer', { taskId: waiting.taskId, questionKey: waiting.question.key, answer: { selected: [], other: '  ' } })
  await flush()
  assert.equal(f.posts.length, 2)
  assert.match(f.posts[1].message, /defaultAnswer/)
  assert.equal(f.posts[1].conversationId, f.posts[0].conversationId)
})

test('completion verifies an actual related gallery artifact then opens the editable file once', async t => {
  const f = fixture(t)
  await f.start()
  f.event('client_action', { action: 'doc_open_file', fileId: 71 })
  f.set({ diagrams: [{ folderId: 70, name: '合成关系', drawioFileId: 71, svgFileId: 72 }] })
  assert.equal(f.opened.length, 0, 'an unverified open signal alone is not completion')
  f.event('bubble_end', { status: 'finished' })
  const done = await f.generation.observe()
  assert.equal(done.phase, 'completed')
  assert.equal(done.resultFileId, 71)
  assert.deepEqual(f.opened, [71])
  await f.generation.observe()
  assert.deepEqual(f.opened, [71])
})

test('legacy checkpoint prose recovers the original confirmation block without internal tool instructions', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<process><tool_code>litigation_checkpoint(semanticMapJson="{}")</tool_code><tool_output status="SUCCESS">1. 确认结构？\n2. 选择风格？\n3. 是否强调？\n\n────────── 以下是给你（AI）的执行指引，不要发给用户 ──────────\n调用内部工具继续</tool_output></process><final>请确认以上内容。</final>')
  f.event('bubble_end', { status: 'finished' })
  const waiting = await f.generation.observe()
  assert.equal(waiting.phase, 'waiting')
  assert.equal(waiting.question.text, '1. 确认结构？\n2. 选择风格？\n3. 是否强调？')
  assert.doesNotMatch(waiting.question.text, /AI|内部工具/)
  assert.ok(waiting.messages.some(message => message.content.includes(waiting.question.text)))
  assert.ok(waiting.messages.every(message => !message.content.includes('调用内部工具继续')))
  assert.equal(f.posts.length, 1, 'no automatic confirmation is submitted')
})

test('finished without output stays visibly failed, including an unrelated gallery addition', async t => {
  const f = fixture(t)
  await f.start()
  f.set({ diagrams: [{ folderId: 90, drawioFileId: 91, name: '别的任务的图' }] })
  f.event('bubble_end', { status: 'finished' })
  assert.deepEqual((await f.generation.observe()).message, 'noDiagram')
  assert.equal((await f.generation.observe()).phase, 'failed')
  assert.equal(f.opened.length, 0)
})

// QA N8 (dev-board#2053): the user chose not to draw. No diagram is the outcome they asked for, so the
// panel shows the neutral stopped state, not the red "Diagram not completed" card.
for (const [label, choice] of [['zh', '不出图'], ['en', "Don't make the diagram"]]) {
  test(`a stop choice (${label}) that ends without a diagram shows stopped, not failed`, async t => {
    const f = fixture(t)
    await f.start()
    f.event('text_delta', `<question>出图前请确认<option>按默认出图</option><option>${choice}</option></question>`)
    f.event('bubble_end', { status: 'awaiting_input' })
    const waiting = await f.generation.observe()
    await f.generation.request('answer', { taskId: waiting.taskId, questionKey: waiting.question.key, answer: { selected: [choice] } })
    await flush()
    f.event('text_delta', '好的，这次不出图。')
    f.event('bubble_end', { status: 'finished' })
    const done = await f.generation.observe()
    assert.equal(done.phase, 'cancelled')
    assert.notEqual(done.message, 'noDiagram')
  })
}

test('a normal choice that still ends without a diagram stays failed', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<question>出图前请确认<option>按默认出图</option><option>不出图</option></question>')
  f.event('bubble_end', { status: 'awaiting_input' })
  const waiting = await f.generation.observe()
  await f.generation.request('answer', { taskId: waiting.taskId, questionKey: waiting.question.key, answer: { selected: ['按默认出图'] } })
  await flush()
  f.event('bubble_end', { status: 'finished' })
  assert.equal((await f.generation.observe()).phase, 'failed')
})

test('lost POST receipt retries the same frozen prompt and request ID rather than a new task', async t => {
  const f = fixture(t)
  f.set({ failPost: true })
  await f.start()
  assert.equal((await f.generation.observe()).phase, 'failed')
  f.set({ failPost: false })
  await f.start()
  assert.equal(f.posts.length, 2)
  assert.equal(f.posts[0].clientRequestId, f.posts[1].clientRequestId)
  assert.equal(f.posts[0].conversationId, f.posts[1].conversationId)
  assert.equal(f.posts[0].message, f.posts[1].message)
})

test('failed preflight can retry after access is restored without a null pending submission', async t => {
  const f = fixture(t)
  f.set({ authorized: false })
  await f.start()
  assert.equal((await f.generation.observe()).phase, 'failed')
  assert.equal(f.posts.length, 0)
  f.set({ authorized: true })
  await f.start()
  assert.equal(f.posts.length, 1)
  assert.equal((await f.generation.observe()).phase, 'running')
})

test('stop remains stopping until the native cancelled event, preserving generated files', async t => {
  const f = fixture(t)
  await f.start()
  const running = await f.generation.observe()
  assert.equal((await f.generation.request('stop', { taskId: running.taskId })).phase, 'stopping')
  await flush()
  assert.equal((await f.generation.observe()).phase, 'stopping')
  f.set({ clock: 20000 })
  assert.equal((await f.generation.observe()).message, 'stopUnconfirmed')
  f.event('cancelled', {})
  assert.equal((await f.generation.observe()).phase, 'cancelled')
})

test('stop during preparation never dispatches a paid model request', async t => {
  const f = fixture(t), wait = deferred()
  f.set({ kickoffWait: wait.promise })
  const started = await f.start()
  await f.generation.request('stop', { taskId: started.taskId })
  wait.resolve()
  await flush()
  assert.equal(f.posts.length, 0)
  assert.equal((await f.generation.observe()).phase, 'cancelled')
})

test('stopping a task already waiting for an answer releases the panel without a nonexistent run receipt', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<question>确认关系？<option>确认</option></question>')
  f.event('bubble_end', { status: 'awaiting_input' })
  const waiting = await f.generation.observe()
  assert.equal(waiting.phase, 'waiting')
  assert.equal((await f.generation.request('stop', { taskId: waiting.taskId })).phase, 'cancelled')
  assert.equal(f.posts.length, 1)
})

test('switching project during async preparation prevents the old request from being submitted', async t => {
  const f = fixture(t), wait = deferred()
  f.set({ kickoffWait: wait.promise })
  await f.start()
  f.set({ current: false })
  wait.resolve()
  await flush()
  assert.equal(f.posts.length, 0)
  assert.equal(f.opened.length, 0)
})

test('late result checking cannot open a diagram in another project', async t => {
  const f = fixture(t), wait = deferred()
  await f.start()
  f.event('client_action', { action: 'doc_open_file', fileId: 71 })
  f.event('bubble_end', { status: 'finished' })
  f.set({ resultWait: wait.promise, diagrams: [{ folderId: 70, drawioFileId: 71 }] })
  const pending = f.generation.observe()
  await flush()
  f.set({ current: false })
  wait.resolve()
  await pending
  assert.equal(f.opened.length, 0)
})

test('reopening a waiting task restores the persisted question without sending or opening chat', async t => {
  const f = fixture(t)
  await f.start()
  const saved = f.saved()
  const recovered = fixture(t, saved)
  recovered.set({ history: [{ role: 'USER', content: '合成任务' }, { role: 'ASSISTANT', content: '<question>请选择风格<option>白描</option></question>' }] })
  const restoring = recovered.generation.observe()
  await flush()
  recovered.event('run_state', { status: 'AWAITING_INPUT' })
  await restoring
  const view = await recovered.generation.observe()
  assert.equal(view.phase, 'waiting')
  assert.equal(view.question.text, '请选择风格')
  assert.equal(recovered.posts.length, 0)
})

test('completion while disconnected is recovered using persisted conversation metadata', async t => {
  const f = fixture(t)
  await f.start()
  const recovered = fixture(t, f.saved())
  recovered.set({ metadata: { fileChanges: [{ fileName: '合成关系', changeType: 'ADDED' }] },
    diagrams: [{ folderId: 70, name: '合成关系', drawioFileId: 71 }] })
  await recovered.generation.observe()
  recovered.event('run_state', { status: 'FINISHED' })
  assert.equal((await recovered.generation.observe()).phase, 'completed')
  assert.deepEqual(recovered.opened, [71])
})

test('editor commands from the dedicated stream do not act on the current document', async t => {
  const f = fixture(t)
  await f.start()
  f.event('client_action', { action: 'doc_open_file_sync', fileId: 1 })
  f.event('client_action', { action: 'editor_command', command: 'delete_all' })
  assert.deepEqual(f.opened, [])
  assert.deepEqual(f.saved().outputIds, [])
})


test('lost receipt after server delivery recovers the unanswered question without a duplicate turn', async t => {
  const f = fixture(t)
  f.set({ failPost: true })
  await f.start()
  assert.equal((await f.generation.observe()).phase, 'failed')
  f.set({ failPost: false,
    inbox: { status: 'AWAITING_INPUT', items: [{ clientRequestId: 'first-request', state: 'applied' }] },
    history: [{ role: 'USER', clientRequestId: 'first-request', content: 'synthetic input' },
      { role: 'ASSISTANT', content: '<question>确认关系？<option>确认</option></question>' }],
  })
  const recovered = await f.start()
  assert.equal(recovered.phase, 'waiting')
  assert.equal(recovered.question.text, '确认关系？')
  assert.equal(recovered.question.answered, false)
  assert.equal(f.posts.length, 1, 'an applied idempotent submission must not create an empty assistant turn')
  await f.generation.request('answer', { taskId: recovered.taskId, questionKey: recovered.question.key, answer: { selected: ['确认'] } })
  await flush()
  assert.equal(f.posts.length, 2)
  assert.notEqual(f.posts[1].clientRequestId, 'first-request')
})

test('persisted input that never reached the server becomes retryable with its original ID', async t => {
  const f = fixture(t)
  await f.start()
  const saved = f.saved()
  saved.phase = 'starting'
  saved.accepted = false
  const recovered = fixture(t, saved)
  assert.equal((await recovered.generation.observe()).phase, 'failed')
  await recovered.start()
  assert.equal(recovered.posts.length, 1)
  assert.equal(recovered.posts[0].clientRequestId, 'first-request')
  assert.equal(recovered.posts[0].conversationId, saved.conversationId)
})

test('revoking a waiting task releases the panel even though the server has no active run', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<question>确认？<option>确认</option></question>')
  f.event('bubble_end', { status: 'awaiting_input' })
  await f.generation.observe()
  await f.generation.revoke('disabled')
  const view = await f.generation.observe()
  assert.equal(view.phase, 'cancelled')
  assert.equal(view.message, 'disabled')
  assert.equal(f.posts.length, 1)
})

test('a native error while stopping becomes a visible failure instead of locking the panel', async t => {
  const f = fixture(t)
  await f.start()
  await f.generation.request('stop', { taskId: f.saved().id })
  f.event('run_state', { status: 'ERROR' })
  assert.equal((await f.generation.observe()).phase, 'failed')
})


for (const status of ['AWAITING_INPUT', 'FINISHED']) {
  test(`a terminal reconnect supersedes a stale RUNNING inbox snapshot: ${status}`, async t => {
    const f = fixture(t)
    await f.start()
    const recovered = fixture(t, f.saved())
    recovered.set({ inbox: { status: 'RUNNING', items: [{ clientRequestId: 'first-request', state: 'applied' }] },
      history: status === 'AWAITING_INPUT' ? [{ role: 'ASSISTANT', content: '<question>确认？<option>确认</option></question>' }] : [],
      metadata: status === 'FINISHED' ? { fileChanges: [{ fileName: '合成关系', changeType: 'ADDED' }] } : null,
      diagrams: status === 'FINISHED' ? [{ folderId: 70, name: '合成关系', drawioFileId: 71 }] : [],
    })
    assert.equal((await recovered.generation.observe()).phase, 'running')
    recovered.event('run_state', { status })
    assert.equal((await recovered.generation.observe()).phase, status === 'AWAITING_INPUT' ? 'waiting' : 'completed')
    assert.equal(recovered.posts.length, 0)
  })
}

test('approval shows the implementation plan and only continues after an explicit answer', async t => {
  const f = fixture(t)
  await f.start()
  f.event('artifact', { operation: 'create', id: 'plan-1', type: 'implementation_plan', status: 'draft', data: { content: '1. 核对材料\n2. 生成关系图' } })
  f.event('bubble_end', { status: 'awaiting_approval' })
  const waiting = await f.generation.observe()
  assert.equal(waiting.phase, 'waiting')
  assert.equal(waiting.question.text, '1. 核对材料\n2. 生成关系图')
  assert.ok(waiting.messages.some(message => message.content.includes(waiting.question.text)))
  assert.equal(f.posts.length, 1, 'no automatic approval is submitted')
  await f.generation.request('answer', { taskId: waiting.taskId, questionKey: waiting.question.key, answer: { selected: [], other: '按此计划继续' } })
  await flush()
  assert.equal(f.posts.length, 2)
  assert.match(f.posts[1].message, /按此计划继续/)
})


test('question stays concise while the full reply remains in the dedicated transcript', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<final>Material inventory with many rows.</final><question>Which style?<option>Outline</option></question>')
  f.event('bubble_end', { status: 'awaiting_input' })
  const view = await f.generation.observe()
  assert.equal(view.question.text, 'Which style?')
  assert.ok(view.messages.some(message => message.content.includes('Material inventory')))
  assert.ok(view.messages.every(message => !message.content.includes('questionProtocol')))
})

test('plain follow-up stays in the dedicated conversation and does not reopen an old diagram', async t => {
  const f = fixture(t)
  await f.start()
  f.event('client_action', { action: 'doc_open_file', fileId: 71 })
  f.set({ diagrams: [{ folderId: 70, name: 'Synthetic', drawioFileId: 71 }] })
  f.event('bubble_end', { status: 'finished' })
  const done = await f.generation.observe()
  await f.generation.request('message', { taskId: done.taskId, message: 'Explain the first event' })
  await flush()
  assert.equal(f.posts.length, 2)
  assert.equal(f.posts[1].conversationId, f.posts[0].conversationId)
  assert.equal(f.posts[1].conversationScope, 'litigation-visual')
  assert.equal(f.posts[1].displayText, 'Explain the first event')
  f.event('text_delta', '<final>The first event is the signing.</final>')
  f.event('bubble_end', { status: 'finished' })
  const answered = await f.generation.observe()
  assert.equal(answered.phase, 'completed')
  assert.ok(answered.messages.some(message => message.content === 'The first event is the signing.'))
  assert.deepEqual(f.opened, [71])
})

test('each new diagram starts a fresh dedicated conversation and cannot count the previous result as new', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<final>第一张图的过程说明</final>')
  f.event('client_action', { action: 'doc_open_file', fileId: 71 })
  f.set({ diagrams: [{ folderId: 70, name: 'Synthetic', drawioFileId: 71 }] })
  f.event('bubble_end', { status: 'finished' })
  await f.generation.observe()
  await f.start()
  const second = await f.generation.observe()
  // dev-board#1713 (103): reusing the old conversation let the previous run's
  // reasoning surface in the second confirmation box.
  assert.notEqual(f.posts[1].conversationId, f.posts[0].conversationId)
  assert.equal(f.posts[1].conversationScope, 'litigation-visual')
  assert.ok(second.messages.every(message => !message.content.includes('第一张图的过程说明')))
  f.event('bubble_end', { status: 'finished' })
  assert.equal((await f.generation.observe()).phase, 'failed')
  assert.deepEqual(f.opened, [71])
})

test('completed task restores its own transcript without reopening or sending again', async t => {
  const f = fixture(t)
  await f.start()
  f.event('client_action', { action: 'doc_open_file', fileId: 71 })
  f.set({ diagrams: [{ folderId: 70, name: 'Synthetic', drawioFileId: 71 }] })
  f.event('bubble_end', { status: 'finished' })
  await f.generation.observe()
  const restored = fixture(t, f.saved())
  restored.set({ history: [{ role: 'USER', content: 'hidden kickoff', displayContent: 'Create a diagram' },
    { role: 'ASSISTANT', id: 10, content: '<final>Diagram saved.</final>' }] })
  const view = await restored.generation.observe()
  assert.equal(view.phase, 'completed')
  assert.deepEqual(view.messages, [{ role: 'USER', content: 'Create a diagram' }, { role: 'ASSISTANT', content: 'Diagram saved.', reply: 'Diagram saved.' }])
  assert.deepEqual(restored.opened, [])
  assert.equal(restored.posts.length, 0)
})


test('restored later round excludes prior artifact metadata even if it is still in the gallery', async t => {
  const f = fixture(t)
  await f.start()
  const saved = { ...f.saved(), round: 3, accepted: true, pending: { clientRequestId: 'new-round', prompt: 'new diagram' } }
  const restored = fixture(t, saved)
  restored.set({ inbox: { status: 'FINISHED', items: [{ clientRequestId: 'new-round', state: 'applied' }] },
    history: [{ role: 'USER', clientRequestId: 'old-round', content: 'old' },
      { role: 'ASSISTANT', id: 11, content: '<final>Old diagram</final>' },
      { role: 'USER', clientRequestId: 'new-round', content: 'new' },
      { role: 'ASSISTANT', id: 12, content: '<final>No diagram created</final>' }],
    metadata: { fileChanges: [{ assistantMessageId: 11, fileId: 71, fileName: 'Synthetic', changeType: 'ADDED' }] },
    diagrams: [{ folderId: 70, name: 'Synthetic', drawioFileId: 71 }] })
  assert.equal((await restored.generation.observe()).phase, 'failed')
  assert.deepEqual(restored.opened, [])
})

test('awaiting input without a structured question re-reads history before deciding', async t => {
  const f = fixture(t)
  await f.start()
  // The live stream lost the <question> markup; the persisted history still has it.
  f.event('text_delta', '<final>正在整理材料。</final>')
  f.set({ inbox: { status: 'AWAITING_INPUT', items: [{ clientRequestId: 'first-request', state: 'applied' }] },
    history: [{ role: 'USER', clientRequestId: 'first-request', content: 'synthetic input' },
      { role: 'ASSISTANT', content: '<question>选哪种风格？<option>奇川风</option><option>白描</option></question>' }] })
  f.event('bubble_end', { status: 'awaiting_input' })
  const view = await f.generation.observe()
  assert.equal(view.phase, 'waiting')
  assert.equal(view.question.text, '选哪种风格？')
  assert.deepEqual(view.question.options, ['奇川风', '白描'])
})

test('awaiting input with only prose falls back to the reply text as a free-form question', async t => {
  const f = fixture(t)
  await f.start()
  const prose = '请问这张图呈报给谁？奇川风、歸藏风还是白描？'
  f.event('text_delta', `<final>${prose}</final>`)
  f.set({ inbox: { status: 'AWAITING_INPUT', items: [{ clientRequestId: 'first-request', state: 'applied' }] },
    history: [{ role: 'USER', clientRequestId: 'first-request', content: 'synthetic input' },
      { role: 'ASSISTANT', content: `<final>${prose}\n调用 litigation_timeline_step(stage=style) 推进\n──给你（AI）──上面若含要问用户的清单</final>` }] })
  f.event('bubble_end', { status: 'awaiting_input' })
  const view = await f.generation.observe()
  assert.equal(view.phase, 'waiting', 'a missing structured question must not fail the run')
  assert.equal(view.question.text, prose)
  assert.deepEqual(view.question.options, [])
  await f.generation.request('answer', { taskId: view.taskId, questionKey: view.question.key, answer: { other: '奇川风' } })
  await flush()
  assert.equal(f.posts.length, 2)
  assert.match(f.posts[1].message, /奇川风/)
})

test('awaiting input whose reply is only internal tool chatter still fails visibly', async t => {
  const f = fixture(t)
  await f.start()
  f.set({ inbox: { status: 'AWAITING_INPUT', items: [{ clientRequestId: 'first-request', state: 'applied' }] },
    history: [{ role: 'USER', clientRequestId: 'first-request', content: 'synthetic input' },
      { role: 'ASSISTANT', content: '<final>下一步调用 litigation_timeline_step 提交 modelFilesJson</final>' }] })
  f.event('text_delta', '<final>下一步调用 litigation_timeline_step 提交 modelFilesJson</final>')
  f.event('bubble_end', { status: 'awaiting_input' })
  const view = await f.generation.observe()
  assert.equal(view.phase, 'failed')
  assert.equal(view.message, 'missingQuestion')
})

test('a stale awaiting-input signal after the answer keeps the run going, then the diagram completes (patrol 1203-1630, 1205-1350)', async t => {
  const f = fixture(t)
  await f.start()
  f.event('text_delta', '<question>出图前请确认三件事。不回 = 1,3</question>')
  f.event('bubble_end', { status: 'awaiting_input' })
  const waiting = await f.generation.observe()
  assert.equal(waiting.phase, 'waiting')
  await f.generation.request('answer', { taskId: waiting.taskId, questionKey: waiting.question.key, answer: { other: '都按默认' } })
  await flush()
  const answerId = f.posts[1].clientRequestId
  // The server has the answer and is working on it; the stream replays the previous round's stop.
  f.set({ inbox: { status: 'RUNNING', items: [{ clientRequestId: answerId, state: 'applied' }] },
    history: [{ role: 'USER', clientRequestId: 'first-request', content: 'synthetic input' },
      { role: 'ASSISTANT', content: '<question>出图前请确认三件事。不回 = 1,3</question>' },
      { role: 'USER', clientRequestId: answerId, content: '都按默认' }] })
  f.event('bubble_end', { status: 'awaiting_input' })
  const busy = await f.generation.observe()
  assert.equal(busy.phase, 'running', 'the answered question is not "missing"; the round is still running')
  // The re-attached connection gets what the server sends for a running round.
  f.event('state_recovery', { content: '', events: [] })
  f.event('run_state', { status: 'RUNNING' })
  f.event('client_action', { action: 'doc_open_file', fileId: 81 })
  f.set({ diagrams: [{ folderId: 80, name: '履约流程图', drawioFileId: 81, svgFileId: 82 }] })
  f.event('bubble_end', { status: 'finished' })
  const done = await f.generation.observe()
  assert.equal(done.phase, 'completed')
  assert.equal(done.resultFileId, 81)
})

// QA 0.94.1 N19 (#2133 retest, real backend log): round 9 wrote the diagram (doc_open_file 154) and then
// ended with a <question>; the user answered; round 10 only replied and FINISHED. The answer cleared this
// round's output IDs, so the check found nothing and the panel failed "Diagram not completed".
test('a diagram delivered before a closing question still completes after the answer round adds nothing', async t => {
  let changes = 0
  const f = fixture(t, null, { changed() { changes++ } })
  await f.start()
  f.event('client_action', { action: 'refresh_files' })
  f.event('client_action', { action: 'doc_open_file', fileId: 154 })
  f.event('text_delta', '<question>时间轴已交付。还需要调整吗？不回 = 不调整</question>')
  f.event('bubble_end', { status: 'awaiting_input' })
  const waiting = await f.generation.observe()
  assert.equal(waiting.phase, 'waiting')
  await f.generation.request('answer', { taskId: waiting.taskId, questionKey: waiting.question.key, answer: { other: '' } })
  await flush()
  f.event('text_delta', '<final>好的，不做调整。</final>')
  f.set({ diagrams: [{ folderId: 153, name: '买卖合同纠纷事实经过时间轴', drawioFileId: 154, svgFileId: 155 }] })
  f.event('bubble_end', { status: 'finished' })
  const done = await f.generation.observe()
  assert.equal(done.phase, 'completed', done.message)
  assert.equal(done.resultFileId, 154)
  assert.deepEqual(f.opened, [154])
  assert.ok(changes > 0, 'the gallery refreshes without reloading the panel')
})

// QA 0.94.1: after a restart the same run came back "Generation paused" instead of completed.
test('restart after the answer round restores the earlier-delivered diagram as completed, not paused', async t => {
  const f = fixture(t)
  await f.start()
  f.event('client_action', { action: 'doc_open_file', fileId: 162 })
  f.event('text_delta', '<question>时间轴已交付。还需要调整吗？</question>')
  f.event('bubble_end', { status: 'awaiting_input' })
  const waiting = await f.generation.observe()
  await f.generation.request('answer', { taskId: waiting.taskId, questionKey: waiting.question.key, answer: { other: '不用' } })
  await flush()
  const answerId = f.posts[1].clientRequestId
  // The app closes before the reply-only round is observed; on restart the server is idle.
  const restored = fixture(t, f.saved())
  restored.set({ inbox: { status: null, items: [{ clientRequestId: answerId, state: 'applied' }] },
    history: [{ role: 'USER', clientRequestId: 'first-request', content: 'synthetic input' },
      { role: 'ASSISTANT', id: 20, content: '<question>时间轴已交付。还需要调整吗？</question>' },
      { role: 'USER', clientRequestId: answerId, content: '不用' },
      { role: 'ASSISTANT', id: 21, content: '<final>好的。</final>' }],
    diagrams: [{ folderId: 161, name: '工业原材料采购合同纠纷事实经过时间轴', drawioFileId: 162 }] })
  const view = await restored.generation.observe()
  assert.equal(view.phase, 'completed', view.message)
  assert.equal(view.resultFileId, 162)
  assert.equal(restored.posts.length, 0, 'nothing is sent again')
})
