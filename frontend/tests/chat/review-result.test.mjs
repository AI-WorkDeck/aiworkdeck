// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「审合同并修订」结果卡的纯逻辑（dev-board#2460 方案 B 流程一第 3–4 步）
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { parseDecisions, countEdits, formatDuration, clientText, exportNames, adoptPrompt } from '../../src/utils/reviewResult.js'

const t = (key, p = {}) => key + JSON.stringify(p)
const REPORT = `本次审查立场：乙方。

**已完成修订（含批注）**
1. 第一条 保密信息 — 已收窄。

**需要你定（未改，仅建议）**

1. 第六条 违约金｜人民币伍佰万元｜改为赔偿直接损失，以伍拾万元为限｜与可能的损失相当
- 第三条 保密期限｜永久有效｜一般信息五年；商业秘密保密至公开之日｜永久义务难以履行
第八条 管辖 ｜ 甲方所在地人民法院 ｜ 被告住所地人民法院 ｜ 对双方对等

说明：第五条改为授权代表。`

test('decision lines are parsed and removed from the answer together with their heading', () => {
  const { items, text } = parseDecisions(REPORT)
  assert.equal(items.length, 3)
  assert.deepEqual(items[0], { clause: '第六条 违约金', now: '人民币伍佰万元', suggest: '改为赔偿直接损失，以伍拾万元为限', reason: '与可能的损失相当' })
  assert.equal(items[2].clause, '第八条 管辖')
  assert.doesNotMatch(text, /需要你定|伍佰万|保密期限｜/)
  assert.match(text, /已完成修订/)
  assert.match(text, /说明：第五条改为授权代表。/)
})

test('an answer without decision lines is left alone; markdown tables are not items', () => {
  const plain = '| 条款 | 现在 | 建议 | 理由 |\n|---|---|---|---|\n| 第六条 | 500 万 | 50 万 | 过高 |'
  assert.deepEqual(parseDecisions(plain), { items: [], text: plain })
  assert.deepEqual(parseDecisions('第六条｜只有两段'), { items: [], text: '第六条｜只有两段' })
})

test('edits count only successful text edits', () => {
  const processes = [{ items: [
    { type: 'tool', status: 'success', code: 'doc_replace_at_anchor(anchorId="a")' },
    { type: 'tool', status: 'success', code: 'doc_modify_paragraph(index=3)' },
    { type: 'tool', status: 'error', code: 'doc_replace_at_anchor(anchorId="b")' },
    { type: 'tool', status: 'success', code: 'doc_add_comment(anchorId="a")' },
    { type: 'thinking' },
  ] }]
  assert.equal(countEdits(processes), 2)
  assert.equal(countEdits(undefined), 0)
})

test('duration, client text, adopt prompt and export names', () => {
  assert.equal(formatDuration(t, 128_000), 'chat.reviewDurationMin{"m":2,"s":8}')
  assert.equal(formatDuration(t, 400), 'chat.reviewDurationSec{"s":1}')
  const items = parseDecisions(REPORT).items
  const client = clientText(t, items.slice(0, 2))
  assert.match(client, /^chat\.reviewClientIntro\{"count":2\}/)
  assert.match(client, /1\. 第六条 违约金\n {3}chat\.reviewDecisionNow\{\}：人民币伍佰万元/)
  assert.match(adoptPrompt(t, items[0], 'A-我方修订v1.docx'), /"output":"A-我方修订v1.docx","clause":"第六条 违约金"/)
  assert.deepEqual(exportNames('东岳电子-保密协议-我方修订v1.docx', '清洁稿'),
    { redline: '东岳电子-保密协议-我方修订v1.docx', clean: '东岳电子-保密协议-清洁稿.docx' })
  assert.deepEqual(exportNames('NDA-our-redline-v2.docx', 'clean'), { redline: 'NDA-our-redline-v2.docx', clean: 'NDA-clean.docx' })
})

test('a decision that repeats the card labels drops them (live run wrote 建议建议改为…)', () => {
  const { items } = parseDecisions('第三条｜现在：永久有效｜建议改为：自生效之日起三年｜负担过重\nClause 8｜Currently: Party A courts｜Suggest: arbitration｜neutral')
  assert.deepEqual(items.map(i => [i.now, i.suggest]), [['永久有效', '自生效之日起三年'], ['Party A courts', 'arbitration']])
})

test('exporting the revision keeps the name the copy got and never renames it', async () => {
  // 从 ChatInterface 里取出真正的 runReviewExport，接口换成假的跑一遍
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  const start = chat.indexOf('    const runReviewExport = async')
  const end = chat.indexOf('\n    }\n', start) + 6
  assert.ok(start > 0 && end > start, 'runReviewExport found')
  const run = { copyId: '9', copyName: '合同-我方修订v1.docx', parentId: 3, exported: [] }
  const reviewExport = { open: true, turn: {}, names: exportNames(run.copyName, '清洁稿'), busy: false, error: '' }
  const renames = []
  const deps = {
    reviewExport, reviewRunOf: () => ({ run }), props: { projectId: 1 }, t: (k) => k, emit: () => {}, saveReviewRuns: () => {},
    getProjectFiles: async () => [{ id: 5, isFolder: true, name: 'chat.reviewExportFolder', parentId: 3 }],
    createFolder: async () => { throw new Error('folder exists') }, cleanCopyFile: async () => { throw new Error('not asked for') },
    batchCopyFiles: async () => ({ files: [{ id: 11, name: '合同-我方修订v1 (1).docx' }] }),
    renameFile: async (projectId, id, name) => { renames.push(name); throw new Error(`该文件夹下已存在同名文件/文件夹: ${name}`) },
    console: { warn: () => {} },
  }
  await new Function(...Object.keys(deps), chat.slice(start, end) + '\nreturn runReviewExport')(...Object.values(deps))({ redline: true, clean: false })
  assert.deepEqual(renames, [])
  assert.equal(reviewExport.error, '')
  assert.equal(reviewExport.open, false)
  assert.deepEqual(run.exported, [{ id: '11', name: '合同-我方修订v1 (1).docx' }])
})
