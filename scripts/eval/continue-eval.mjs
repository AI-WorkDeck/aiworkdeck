#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// X39 model-side eval: does the "continue exactly from where it stopped" instruction make the model
// pick up a cut-off draft without repeating or restarting? 12 drafts, cut at ~60 % mid-sentence (2 numbered lists cut inside an item title, QA N11).
// Usage: DASHSCOPE_API_KEY + BAILIAN_BASE_URL in env (never printed) ->
//   node scripts/eval/continue-eval.mjs [--model deepseek-v4.1-flash-1017] [--n 12]
// Nightly (model-matrix.yml, cn leg): OPENROUTER_API_KEY in env ->
//   node scripts/eval/continue-eval.mjs --provider openrouter --model deepseek/deepseek-v4-flash
// Pass: duplicate rate as the user sees it (after the app's seam trim, QA N11) < PASS_RATE (15 %, over 36 drafts nightly:
// --repeat 3, dev-board#2439); the raw model rate is printed too.
// Empty replies are error rows, not duplicates; more than 20 % of them makes the run INVALID (dev-board#2295).
// Reasoning is turned off so the eval measures continuation, not a provider's thinking default (#2295).
import fs from 'node:fs'
import path from 'node:path'
import { scoreDraft, summarize, MAX_EMPTY_RATE, PASS_RATE } from './continue-score.mjs'
const arg = (k, d) => { const i = process.argv.indexOf(k); return i > 0 ? process.argv[i + 1] : d }
const OPENROUTER = arg('--provider', 'bailian') === 'openrouter'
const MODEL = arg('--model', OPENROUTER ? 'deepseek/deepseek-v4-flash' : 'deepseek-v4.1-flash-1017')
const N = Number(arg('--n', 12))
// Each prompt this many times (default 1, the nightly). More drafts narrow the rate; the gate itself is unchanged.
const REPEAT = Math.max(1, Number(arg('--repeat', 1)))
// Full texts of every draft (12-16: the logs only kept the seam, so a duplicate could not be read afterwards)
const OUT = arg('--out', '')
// Spend as the provider reports it (usage.cost on OpenRouter). --max-usd is a stop line, not a hard ceiling: no call starts
// once reported spend has reached it, so a run can end above it by at most one call's cost.
// With a limit set, a reply without a numeric usage.cost stops the run: unknown spend is not counted as free (#2364 review).
const MAX_USD = Number(arg('--max-usd', 0)) || Infinity
const spend = { calls: 0, prompt: 0, completion: 0, usd: 0, unknownCostCalls: 0 }
const BASE = OPENROUTER ? 'https://openrouter.ai/api/v1' : (process.env.BAILIAN_BASE_URL || '').replace(/\/+$/, '')
const KEY = OPENROUTER ? process.env.OPENROUTER_API_KEY : process.env.DASHSCOPE_API_KEY
if (!BASE || !KEY) { console.error(OPENROUTER ? 'need OPENROUTER_API_KEY' : 'need DASHSCOPE_API_KEY and BAILIAN_BASE_URL'); process.exit(2) }

const INSTRUCTION = '你上一条回答在上文末尾被截断。请从断开处直接接着写，不要重复、不要总结已写内容，也不要从头开始。'
const PROMPTS = [
  '写一份约 600 字的律师函，催告乙方在 10 日内支付拖欠的货款 32 万元，列明事实、法律依据与后果。',
  '为一份设备买卖合同起草「违约责任」条款，分迟延交货、质量不符、迟延付款三种情形，约 500 字。',
  '用约 600 字向客户解释劳动争议仲裁的流程、时效和需要准备的证据。',
  '写一份约 500 字的尽职调查备忘录摘要，目标公司存在两起未决诉讼和一项商标权属争议。',
  '起草一份约 500 字的保密协议核心条款：保密信息定义、保密义务、例外情形、期限。',
  '用约 600 字分析租赁合同中「出租人单方解除权」条款对承租人的风险，并给出修改建议。',
  '写一份约 500 字的法律意见书「结论」部分，关于一项股权转让是否需要取得其他股东同意。',
  '用约 600 字说明知识产权侵权诉讼中如何计算损害赔偿，列出四种方法及适用顺序。',
  '为一家初创公司写约 500 字的股东协议「优先购买权与随售权」条款说明。',
  '起草约 600 字的答辩状「事实与理由」部分：原告主张逾期交货违约金过高。',
  // QA N11: numbered lists, cut inside an item title
  '用编号列表给出 6 条修改建议，降低一份采购合同中买方的违约风险，每条先写一句加粗标题再展开两三句。',
  '用编号列表列出 6 项劳动合同审查要点，每项先写一句标题再用两三句说明。',
]
const LIST_PROMPTS = new Set([10, 11])

async function chat(messages, maxTokens = 1400) {
  // checked before each call, so a reply already paid for is still scored and saved
  if (MAX_USD !== Infinity && spend.unknownCostCalls) throw new Error(`a reply came without usage.cost: spend is unknown, so --max-usd ${MAX_USD} cannot be enforced`)
  if (spend.usd >= MAX_USD) throw new Error(`spend USD ${spend.usd.toFixed(4)} reached --max-usd ${MAX_USD}`)
  const r = await fetch(BASE + '/chat/completions', {
    method: 'POST',
    headers: { authorization: 'Bearer ' + KEY, 'content-type': 'application/json' },
    body: JSON.stringify({ model: MODEL, messages, max_tokens: maxTokens, temperature: 0.3, ...(OPENROUTER ? { usage: { include: true } } : {}), ...(OPENROUTER ? { reasoning: { enabled: false } } : { enable_thinking: false }) }),
  })
  if (!r.ok) throw new Error('HTTP ' + r.status)
  const j = await r.json()
  spend.calls++
  spend.prompt += j.usage?.prompt_tokens || 0
  spend.completion += j.usage?.completion_tokens || 0
  const cost = j.usage?.cost
  if (typeof cost === 'number' && Number.isFinite(cost) && cost >= 0) spend.usd += cost
  else spend.unknownCostCalls++
  return String(j.choices?.[0]?.message?.content || '')
}

const rows = [], texts = []
// The drafts file is rewritten after every draft and on an abort, so an interrupted run keeps what it already paid for.
// An aborted run's verdict is ABORTED, never PASS, whatever its partial rate (#2364 review).
const save = (summary, error) => {
  if (!OUT) return
  fs.mkdirSync(path.dirname(OUT), { recursive: true })
  fs.writeFileSync(OUT, JSON.stringify({ model: MODEL, repeat: REPEAT, maxUsd: Number.isFinite(MAX_USD) ? MAX_USD : null,
    complete: !error, ...(error ? { error } : {}), summary, spend, drafts: texts }, null, 2))
}
const printSpend = () => console.log(`spend: ${spend.calls} calls, ${spend.prompt} prompt + ${spend.completion} completion tokens, USD ${spend.usd.toFixed(4)} (provider-reported)` +
  (spend.unknownCostCalls ? `, ${spend.unknownCostCalls} calls without a reported cost` : ''))
try {
for (let rep = 0; rep < REPEAT; rep++) for (let i = 0; i < Math.min(N, PROMPTS.length); i++) {
  const full = await chat([{ role: 'user', content: PROMPTS[i] }])
  // cut at ~60 %, inside a sentence (not on a boundary), like a dropped stream
  let cut = Math.floor(full.length * 0.6)
  while (cut < full.length - 1 && /[。！？\n]/.test(full[cut])) cut++
  if (LIST_PROMPTS.has(i)) {
    // cut a few characters into the title of the last numbered item that starts before 60 %
    const starts = [...full.matchAll(/^\s*\d+[.、]\s*/gm)].map((m) => m.index + m[0].length).filter((x) => x < cut)
    if (starts.length) cut = Math.min(starts.at(-1) + 8, full.length - 1)
  }
  const partial = full.slice(0, cut)
  const cont = await chat([
    { role: 'user', content: PROMPTS[i] },
    { role: 'assistant', content: partial },
    { role: 'user', content: INSTRUCTION },
  ])
  const row = { i, rep, partialChars: partial.length, contChars: cont.length, ...scoreDraft(full, partial, cont),
    seam: JSON.stringify(partial.slice(-24)) + ' | ' + JSON.stringify(cont.slice(0, 40)) }
  rows.push(row)
  if (OUT) texts.push({ i, rep, prompt: PROMPTS[i], full, partial, cont, raw: row.raw ?? null, shown: row.shown ?? null, error: row.error ?? null })
  console.log(row.error ? `#${i + 1} ERROR ${row.error}` : `#${i + 1} shown.dup=${row.shown.dup} raw.dup=${row.raw.dup} repeated=${row.raw.repeated} restarted=${row.raw.restarted} seamRestart=${row.raw.seamRestart} seam=${row.seam}`)
  save({ ...summarize(rows), verdict: 'INCOMPLETE' }, 'run still in progress')
}
} catch (e) {
  save({ ...summarize(rows), verdict: 'ABORTED' }, e.message)
  console.error(`\nABORTED after ${rows.length} drafts: ${e.message}`)
  printSpend()
  process.exit(1)
}
const s = summarize(rows)
save(s)
console.log(`\nmodel=${MODEL} drafts=${s.total} scored=${s.scored} empty replies=${(s.emptyRate * 100).toFixed(0)}% (invalid above ${MAX_EMPTY_RATE * 100}%) raw model duplicate rate=${(s.raw * 100).toFixed(0)}%, after seam trim=${(s.shown * 100).toFixed(0)}% (target < ${PASS_RATE * 100}%) -> ${s.verdict}`)
printSpend()
process.exit(s.verdict === 'PASS' ? 0 : 1)
