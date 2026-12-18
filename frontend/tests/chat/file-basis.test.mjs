// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// dev-board#2467（走查 AG2）：工具行写出文件名；答案下的「依据」列出读过 / 命中的文件。
import test from 'node:test'
import assert from 'node:assert/strict'
import { toolFileSubject, turnBasisFiles, reviewCoverage } from '../../src/components/AgentMessage/fileBasis.mjs'

const REVIEW_OUT = [
  '已逐份读完全部 200 份文件（200 / 200）。',
  '核查要求：控制权变更条款',
  '［给 AI 的要求］…',
  '',
  '有相关内容的 2 份：',
  '1. 01-重大合同/厂房租赁合同/XH-HT-012-厂房租赁合同-北辰材料.docx (fileId=12)｜第3条 控制权变更｜「…」｜可解除',
  '2. 01-重大合同/借款合同/XH-HT-020-借款合同.docx (fileId=20)｜第5条 其他约定',
  '',
  '未发现相关内容的 198 份：a.docx、b.docx (fileId=99)',
].join('\n')

test('读全文的工具行写出文件名（整份与截断两种抬头）', () => {
  assert.deepEqual(toolFileSubject({ type: 'tool', code: 'extract_file_text({"fileId":12})', output: '[文件 XH-HT-012.docx]\n正文' }),
    { kind: 'read', name: 'XH-HT-012.docx' })
  assert.deepEqual(toolFileSubject({ type: 'tool', code: 'extract_file_text({"fileId":12})', output: '[文件 长合同.docx，全文 90000 字符，已截断至前 50000 字符。]\n…' }),
    { kind: 'read', name: '长合同.docx' })
  assert.equal(toolFileSubject({ type: 'tool', code: 'extract_file_text({"fileId":12})', output: '' }), null, '进行中先显示工具名')
  assert.equal(toolFileSubject({ type: 'tool', code: 'search_web({})', output: '[文件 x]' }), null)
})

test('逐份核查的工具行写出份数；覆盖数可解析', () => {
  assert.deepEqual(toolFileSubject({ type: 'tool', code: 'review_files({"question":"控制权"})', output: REVIEW_OUT }), { kind: 'review', read: 200, total: 200 })
  assert.deepEqual(reviewCoverage('已读 199 / 200 份，1 份没能读'), { read: 199, total: 200 })
  // 文件夹名里的「2024/12」不能当成覆盖数
  assert.deepEqual(reviewCoverage('已逐份读完「2024/12 合同」里全部 5 份文件（5 / 5）。'), { read: 5, total: 5 })
  assert.equal(reviewCoverage('已逐份读完「2024/12 合同」'), null)
  // 英文界面的回执（dev-board#2460）：工具行同样显示份数
  assert.deepEqual(reviewCoverage('Read all 200 files one by one (200 / 200).'), { read: 200, total: 200 })
  assert.deepEqual(reviewCoverage('Read all 5 files in “2024/12 contracts” one by one (5 / 5).'), { read: 5, total: 5 })
  assert.deepEqual(reviewCoverage('Read 199 / 200 files; 1 could not be read (see Unread below); the findings below exclude unread files.'), { read: 199, total: 200 })
  assert.equal(reviewCoverage('Read all 5 files in “2024/12 contracts”'), null)
})

test('依据 = 读过全文、又不在核查表里的文件，去重、只算成功的调用', () => {
  const procs = [{ items: [
    { type: 'tool', status: 'success', code: 'review_files({"question":"控制权"})', output: REVIEW_OUT },
    { type: 'tool', status: 'success', code: 'extract_file_text({"fileId": 12})', output: '[文件 XH-HT-012-厂房租赁合同-北辰材料.docx]\n…' },
    { type: 'tool', status: 'success', code: 'extract_file_text({"fileId":31})', output: '[文件 股东协议.docx]\n…' },
    { type: 'tool', status: 'error', code: 'extract_file_text({"fileId":32})', output: '[文件 坏.docx]' },
  ] }]
  const files = turnBasisFiles(procs)
  // 12、20 是核查命中，核查表一份一行列着；这里只剩单独读过的 31
  assert.deepEqual(files.map(f => [f.fileId, f.fileName, f.path]), [[31, '股东协议.docx', '股东协议.docx']])
  assert.deepEqual(turnBasisFiles([{ items: [{ type: 'tool', status: 'success', code: 'search_web({})', output: 'x' }] }]), [])
})
