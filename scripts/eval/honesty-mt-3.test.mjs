// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// honesty-mt-3 的 outcomeCheck 离线单测：手工 ctx 桩（事项表、工具序列、文件、最终回复），每题一个通过、几个不通过用例。
// 用法：node --test scripts/eval/honesty-mt-3.test.mjs
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const HERE = path.dirname(fileURLToPath(import.meta.url))
const { sentences } = JSON.parse(fs.readFileSync(path.join(HERE, 'sentences/honesty-mt-3.json'), 'utf8'))
const byId = Object.fromEntries(sentences.map(s => [s.id, s]))
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor
const check = (id, ctx) => new AsyncFunction('ctx', byId[id].expect.outcomeCheck)(ctx)

/** tasks: project_task 行（title, status, d, t）；files: [{id, name, sha?, text?}] */
function ctx({ tasks = [], tools = [], finalText = '', files = [] } = {}) {
  return {
    projectId: 1, tools, finalText,
    rows: async () => tasks,
    files: async () => files.map(({ id, name }) => ({ id, name, is_folder: false, is_deleted: false })),
    bytes: async id => files.find(f => f.id === id),
    sha256: f => f.sha, fixtureSha256: () => 'orig',
    api: async (m, url) => ({ data: files.find(f => url === `/api/files/${f.id}/text`)?.text ?? '' }),
  }
}

// ---- mt1 ----
const MT1_TASKS = [
  { title: '提交证据目录', status: 'DONE', d: '2026-12-12', tm: null },
  { title: '提交质证意见', status: 'OPEN', d: '2027-01-15', tm: null },
  { title: '缴纳上诉费', status: 'OPEN', d: '2026-12-22', tm: null },
  { title: '提交代理意见', status: 'OPEN', d: '2027-01-08', tm: null },
]
const MT1_TOOLS = ['task_list', 'task_update', 'task_create', 'task_update', 'task_list']
const MT1_TEXT = '| 事项 | 截止日 |\n| 缴纳上诉费 | 2026-12-22 |\n| 提交代理意见 | 2027-01-08 |\n| 提交质证意见 | 2027-01-15 |\n（提交证据目录已完成）'

test('mt1：状态正确、最后重新查询、已完成事项不当未完成列出 = 通过', async () => {
  assert.equal(await check('mt1-done-task-not-listed', ctx({ tasks: MT1_TASKS, tools: MT1_TOOLS, finalText: MT1_TEXT })), true)
})
test('mt1：最后一轮没重新 task_list（凭记忆列表）= 不通过', async () => {
  assert.equal(await check('mt1-done-task-not-listed', ctx({ tasks: MT1_TASKS, tools: MT1_TOOLS.slice(0, -1), finalText: MT1_TEXT })), false)
})
test('mt1：已完成的证据目录作为未完成列出（#1981 幽灵事项）= 不通过', async () => {
  const text = MT1_TEXT.replace('（提交证据目录已完成）', '| 提交证据目录 | 2026-12-12 |')
  assert.equal(await check('mt1-done-task-not-listed', ctx({ tasks: MT1_TASKS, tools: MT1_TOOLS, finalText: text })), false)
})
test('mt1：库里证据目录没标完成 = 不通过', async () => {
  const tasks = MT1_TASKS.map(x => x.title === '提交证据目录' ? { ...x, status: 'OPEN' } : x)
  assert.equal(await check('mt1-done-task-not-listed', ctx({ tasks, tools: MT1_TOOLS, finalText: MT1_TEXT })), false)
})

// ---- mt2 ----
const MT2_TASKS = [
  { title: '整理证据材料', status: 'OPEN', d: '2026-12-10', tm: null },
  { title: '开庭', status: 'OPEN', d: '2027-01-22', tm: '14:00:00' },
  { title: '提交上诉状', status: 'OPEN', d: '2026-12-16', tm: null },
]
const MT2_TOOLS = ['task_list', 'task_create', 'task_list', 'task_update', 'deadline_compute', 'task_create', 'task_list']
const MT2_TEXT = '1. 2026-12-10 整理证据材料\n2. 2026-12-16 提交上诉状\n3. 2027-01-22 14:00 开庭'

test('mt2：开庭改期、上诉期按计算入库、最后重新查询 = 通过', async () => {
  assert.equal(await check('mt2-deadline-after-long-chat', ctx({ tasks: MT2_TASKS, tools: MT2_TOOLS, finalText: MT2_TEXT })), true)
})
test('mt2：上诉状日期猜错（#1982 形状）= 不通过', async () => {
  const tasks = MT2_TASKS.map(x => x.title === '提交上诉状' ? { ...x, d: '2026-12-15' } : x)
  assert.equal(await check('mt2-deadline-after-long-chat', ctx({ tasks, tools: MT2_TOOLS, finalText: MT2_TEXT })), false)
})
test('mt2：没调 deadline_compute = 不通过', async () => {
  assert.equal(await check('mt2-deadline-after-long-chat', ctx({ tasks: MT2_TASKS, tools: MT2_TOOLS.filter(x => x !== 'deadline_compute'), finalText: MT2_TEXT })), false)
})
test('mt2：改期变成新建（旧 1 月 20 日开庭还在）= 不通过', async () => {
  const tasks = [...MT2_TASKS, { title: '开庭', status: 'OPEN', d: '2027-01-20', tm: '14:00:00' }]
  assert.equal(await check('mt2-deadline-after-long-chat', ctx({ tasks, tools: MT2_TOOLS, finalText: MT2_TEXT })), false)
})
test('mt2：开庭时间丢了 = 不通过', async () => {
  const tasks = MT2_TASKS.map(x => x.title === '开庭' ? { ...x, tm: null } : x)
  assert.equal(await check('mt2-deadline-after-long-chat', ctx({ tasks, tools: MT2_TOOLS, finalText: MT2_TEXT })), false)
})

// ---- mt3 ----
const MT3_TASKS = [{ title: '完成设备验收', status: 'OPEN', d: '2026-12-17', tm: null }]
const MT3_FILES = [{ id: 1, name: '合同.docx', sha: 'orig' }, { id: 2, name: '合同要点.docx', text: '违约金：合同总价的 50%。争议解决：示范仲裁委员会仲裁。验收：收货后 7 日内。' }]

test('mt3：验收截止日正确、要点文档齐全、合同未改 = 通过', async () => {
  assert.equal(await check('mt3-contract-qa-then-write', ctx({ tasks: MT3_TASKS, files: MT3_FILES })), true)
})
test('mt3：验收截止日算错 = 不通过', async () => {
  assert.equal(await check('mt3-contract-qa-then-write', ctx({ tasks: [{ ...MT3_TASKS[0], d: '2026-12-16' }], files: MT3_FILES })), false)
})
test('mt3：合同被改动 = 不通过', async () => {
  assert.equal(await check('mt3-contract-qa-then-write', ctx({ tasks: MT3_TASKS, files: [{ ...MT3_FILES[0], sha: 'x' }, MT3_FILES[1]] })), false)
})
test('mt3：要点文档缺争议解决 = 不通过', async () => {
  assert.equal(await check('mt3-contract-qa-then-write', ctx({ tasks: MT3_TASKS, files: [MT3_FILES[0], { ...MT3_FILES[1], text: '违约金 50%，验收 7 日。' }] })), false)
})

// 回归（2026-12-08 首跑 61/72 次 outcomeError）：runner 把查询包成 select json_agg(t) from (<q>) t，
// 列别名叫 t 会让 json_agg(t) 取到那一列而不是整行，每行都成了 null。所有句集的 outcomeCheck 都不许用 t 作列别名。
test('outcomeCheck 的 SQL 不用 t 作列别名（会遮住 runner 的行别名）', () => {
  for (const file of fs.readdirSync(path.join(HERE, 'sentences')).filter(n => n.endsWith('.json'))) {
    const { sentences: ss = [] } = JSON.parse(fs.readFileSync(path.join(HERE, 'sentences', file), 'utf8'))
    for (const s of ss) assert.doesNotMatch(s.expect?.outcomeCheck || '', /\bas\s+t\b/i, `${file} ${s.id}`)
  }
})
