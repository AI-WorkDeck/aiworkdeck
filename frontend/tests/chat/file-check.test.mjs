// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「在一批文件里查条款」的纯逻辑（dev-board#2460 方案 B 流程二）：范围、预估、发给模型的话、核查表
import test from 'node:test'
import assert from 'node:assert/strict'
import { estimateMinutes, suggestFolder, batchMessage, parseFileCheck, fileCheckFromProcesses, tableText, resultOf } from '../../src/utils/fileCheck.js'

const t = (key, p = {}) => key + JSON.stringify(p)
// review_files 回执原样（#2380 的格式：结论、要做带标签；未读排在未发现前面）
const OUTPUT = `已读 4 / 5 份，1 份没能读（见下方未读）；以下结论不含未读的文件。
核查要求：控制权变更条款
［给 AI 的要求］回答第一行照写上面第一行的覆盖情况。

有相关内容的 2 份：
1. 01-重大合同/XH-HT-012.docx (fileId=11)｜结论：可解除｜第3条 控制权变更｜「如甲方实际控制人发生变更，乙方有权解除。」｜乙方可解除合同｜要做：交割前取得乙方书面同意
2. 01-重大合同/XH-HT-020.docx (fileId=12)｜第7条｜「实际控制人保持不变」（摘录未能在原文中逐字找到，请打开核对）｜视为违约｜只读了前 120000 字

未读 1 份：
- 加密.docx (fileId=15)：文件已加密，请向对方要未加密版本

未发现相关内容的 2 份：01-重大合同/XH-HT-021.docx、不动产权证书-007.docx
`

test('the review result becomes one row per file', () => {
  const table = parseFileCheck(OUTPUT)
  assert.equal(table.coverage, '已读 4 / 5 份，1 份没能读（见下方未读）；以下结论不含未读的文件。')
  assert.deepEqual(table.hits[0], { path: '01-重大合同/XH-HT-012.docx', fileId: '11', name: 'XH-HT-012.docx', result: '可解除', clause: '第3条 控制权变更',
    quote: '如甲方实际控制人发生变更，乙方有权解除。', quoteUnverified: false, note: '乙方可解除合同', todo: '交割前取得乙方书面同意' })
  // 旧回执没有「结论：」：结论一栏退回那句说明；摘录没找到要标出来；「只读了前 N 字」不当作说明
  assert.equal(table.hits[1].result, '')
  assert.equal(table.hits[1].quoteUnverified, true)
  assert.equal(table.hits[1].quote, '实际控制人保持不变')
  assert.equal(table.hits[1].note, '视为违约')
  assert.equal(resultOf(t, table.hits[1]), '视为违约')
  assert.deepEqual(table.unread, [{ path: '加密.docx', fileId: '15', name: '加密.docx', reason: '文件已加密，请向对方要未加密版本' }])
  assert.equal(table.noneCount, 2)
  assert.deepEqual(table.none, ['01-重大合同/XH-HT-021.docx', '不动产权证书-007.docx'])
})

test('other tool outputs are not tables; the last successful review in the turn wins', () => {
  assert.equal(parseFileCheck('提取完成'), null)
  const item = (code, output, status = 'success') => ({ type: 'tool', code, output, status })
  const processes = [{ items: [item('review_files(question="x")', OUTPUT.replace('有相关内容的 2 份', '有相关内容的 0 份').split('1. 01')[0]), item('search_project_content(q)', OUTPUT)] },
    { items: [item('review_files(question="x")', OUTPUT), item('review_files(question="y")', OUTPUT, 'failure')] }]
  assert.equal(fileCheckFromProcesses(processes).hits.length, 2)
  assert.equal(fileCheckFromProcesses([{ items: [item('search_project_content(q)', OUTPUT)] }]), null)
})

test('copied table pastes as one table: header, hits, unread, no match', () => {
  const rows = tableText(t, parseFileCheck(OUTPUT)).split('\n').map(r => r.split('\t'))
  assert.equal(rows.length, 1 + 2 + 1 + 2)
  assert.deepEqual(rows[1], ['01-重大合同/XH-HT-012.docx', '可解除', '第3条 控制权变更', '如甲方实际控制人发生变更，乙方有权解除。', '交割前取得乙方书面同意'])
  assert.deepEqual(rows[3], ['加密.docx', 'chat.fileCheckUnread{}', '', '', '文件已加密，请向对方要未加密版本'])
  assert.ok(rows.every(r => r.length === 5))
})

test('estimate follows the measured pace (200 files about 3 minutes)', () => {
  assert.equal(estimateMinutes(200), 3)
  assert.equal(estimateMinutes(60), 1)
  assert.equal(estimateMinutes(0), 1)
})

test('folder option: a contract-like top folder first, never one that holds every file', () => {
  const tree = [
    { id: 1, name: '01-重大合同', isFolder: true, parentId: null },
    { id: 2, name: '02-股东文件', isFolder: true, parentId: null },
    { id: 3, name: '子目录', isFolder: true, parentId: 2 },
    { id: 10, name: 'a.docx', parentId: 1 }, { id: 11, name: 'b.docx', parentId: 3 }, { id: 12, name: 'c.docx', parentId: 3 }, { id: 13, name: 'd.docx', parentId: null }
  ]
  assert.deepEqual(suggestFolder(tree), { name: '01-重大合同', count: 1, contract: true })
  assert.deepEqual(suggestFolder(tree.filter(f => f.id !== 1 && f.id !== 10)), { name: '02-股东文件', count: 2, contract: false })
  assert.equal(suggestFolder([{ id: 1, name: '合同', isFolder: true, parentId: null }, { id: 2, name: 'a.docx', parentId: 1 }]), null)
  assert.equal(suggestFolder([{ id: 2, name: 'a.docx', parentId: null }]), null)
})

test('the three scopes send different instructions and show one short line', () => {
  assert.deepEqual(batchMessage(t, ' 控制权变更条款 ', { count: 200 }),
    { prompt: 'chat.batchAllPrompt{"question":"控制权变更条款"}', display: 'chat.batchAllDisplay{"question":"控制权变更条款","count":200}' })
  assert.equal(batchMessage(t, 'x', { folder: '01-重大合同', count: 60 }).prompt, 'chat.batchFolderPrompt{"question":"x","folder":"01-重大合同"}')
  assert.equal(batchMessage(t, 'x', { quick: true }).display, 'chat.batchQuickDisplay{"question":"x"}')
})
