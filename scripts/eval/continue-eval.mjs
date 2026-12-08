#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// X39 model-side eval: does the "continue exactly from where it stopped" instruction make the model
// pick up a cut-off draft without repeating or restarting? 12 drafts, cut at ~60 % mid-sentence (2 numbered lists cut inside an item title, QA N11).
// Usage: DASHSCOPE_API_KEY + BAILIAN_BASE_URL in env (never printed) ->
//   node scripts/eval/continue-eval.mjs [--model deepseek-v4.1-flash-1017] [--n 12]
// Nightly (model-matrix.yml, cn leg): OPENROUTER_API_KEY in env ->
//   node scripts/eval/continue-eval.mjs --provider openrouter --model deepseek/deepseek-v4-flash
// Pass: duplicate rate as the user sees it (after the app's seam trim, QA N11) < 10 %; the raw model rate is printed too.
import { trimRestart, cutTail as seamCutLine } from '../../frontend/src/utils/continueSeam.js'
const arg = (k, d) => { const i = process.argv.indexOf(k); return i > 0 ? process.argv[i + 1] : d }
const OPENROUTER = arg('--provider', 'bailian') === 'openrouter'
const MODEL = arg('--model', OPENROUTER ? 'deepseek/deepseek-v4-flash' : 'deepseek-v4.1-flash-1017')
const N = Number(arg('--n', 12))
const BASE = OPENROUTER ? 'https://openrouter.ai/api/v1' : (process.env.BAILIAN_BASE_URL || '').replace(/\/+$/, '')
const KEY = OPENROUTER ? process.env.OPENROUTER_API_KEY : process.env.DASHSCOPE_API_KEY
if (!BASE || !KEY) { console.error(OPENROUTER ? 'need OPENROUTER_API_KEY' : 'need DASHSCOPE_API_KEY and BAILIAN_BASE_URL'); process.exit(2) }

const INSTRUCTION = '你上一条回答在上文末尾被截断。请从断开处直接接着写，不要重复、不要总结已写内容，也不要从头开始。'
const lastLine = (t) => t.split('\n').map((l) => l.trim()).filter(Boolean).at(-1) || ''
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
  const r = await fetch(BASE + '/chat/completions', {
    method: 'POST',
    headers: { authorization: 'Bearer ' + KEY, 'content-type': 'application/json' },
    body: JSON.stringify({ model: MODEL, messages, max_tokens: maxTokens, temperature: 0.3, ...(OPENROUTER ? {} : { enable_thinking: false }) }),
  })
  if (!r.ok) throw new Error('HTTP ' + r.status)
  const j = await r.json()
  return String(j.choices?.[0]?.message?.content || '')
}

const sentences = (t) => t.split(/(?<=[。！？；\n.!?;])/).map((s) => s.replace(/\s+/g, '')).filter((s) => s.length >= 8)
const norm = (s) => s.replace(/[\s，。、；：！？,.;:!?「」“”"'《》（）()\-—*#]/g, '')

// a continuation counts as a duplicate if it repeats a sentence of the draft, restarts the answer,
// or (QA N11) opens with the cut line again ("3. 设定严格的…" after "2. 设定严格的")
function dupOf(full, partial, cont) {
  const draftSet = new Set(sentences(partial).map(norm))
  const repeated = sentences(cont).map(norm).filter((s) => s.length >= 8 && draftSet.has(s)).length
  const restarted = norm(cont).startsWith(norm(full).slice(0, 20))
  const bare = (l) => norm(l.replace(/^\s*(?:[-*]\s*|\d+[.、)]\s*)+/, ''))
  const cut = bare(lastLine(partial))
  const seamRestart = cut.length >= 4 && bare(cont.split('\n').find((l) => l.trim()) || '').startsWith(cut)
  return { repeated, restarted, seamRestart, dup: repeated > 0 || restarted || seamRestart }
}

const rows = []
for (let i = 0; i < Math.min(N, PROMPTS.length); i++) {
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
  const raw = dupOf(full, partial, cont)
  // what the user sees: the same seam trim as the app (frontend continueSeam.js = backend ContinuationSeam)
  const shown = dupOf(full, partial, trimRestart(seamCutLine(partial), cont).text)
  rows.push({ i, partialChars: partial.length, contChars: cont.length, raw, shown,
    seam: JSON.stringify(partial.slice(-24)) + ' | ' + JSON.stringify(cont.slice(0, 40)) })
  console.log(`#${i + 1} shown.dup=${shown.dup} raw.dup=${raw.dup} repeated=${raw.repeated} restarted=${raw.restarted} seamRestart=${raw.seamRestart} seam=${rows.at(-1).seam}`)
}
const pct = (k) => rows.filter((r) => r[k].dup).length / rows.length
const rate = pct('shown')
console.log(`\nmodel=${MODEL} drafts=${rows.length} raw model duplicate rate=${(pct('raw') * 100).toFixed(0)}%, after seam trim=${(rate * 100).toFixed(0)}% (target < 10%) -> ${rate < 0.1 ? 'PASS' : 'FAIL'}`)
process.exit(rate < 0.1 ? 0 : 1)
