// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// services/api.js 引用了 uni.* 与 @/ 别名，node 无法 import，只能做源码级契约断言。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const SRC = readFileSync(
  resolve(dirname(fileURLToPath(import.meta.url)), '../../src/services/api.js'), 'utf8')

const NAMES = ['getProjectOverviewStats', 'getProjectProfile', 'saveProjectProfileField',
  'getProjectConversations', 'getProjectTasks']

test('五个函数都有具名导出', () => {
  for (const n of NAMES) assert.match(SRC, new RegExp('export function ' + n + '\\('), '缺具名导出: ' + n)
})

test('五个函数都进了默认导出对象', () => {
  const start = SRC.indexOf('export default {')
  assert.ok(start > 0, '找不到 export default 对象')
  const end = SRC.indexOf('\n}', start)
  const block = SRC.slice(start, end)
  for (const n of NAMES) assert.ok(block.includes(n), '默认导出对象里缺: ' + n)
})

test('URL 与后端契约逐字一致', () => {
  assert.ok(SRC.includes('`/api/projects/${projectId}/overview/stats`'))
  assert.ok(SRC.includes('`/api/projects/${projectId}/profile`'))
  assert.ok(SRC.includes('`/api/projects/${projectId}/profile/${encodeURIComponent(fieldKey)}`'))
  assert.ok(SRC.includes('`/api/projects/${projectId}/conversations`'))
  assert.ok(SRC.includes('`/api/projects/${projectId}/tasks`'))
})

test('saveProjectProfileField 是 PUT + JSON body {value, expected}；expected 总是带上，没有就是 null', () => {
  const i = SRC.indexOf('export function saveProjectProfileField(')
  const body = SRC.slice(i, i + 420)
  assert.match(body, /method:\s*'PUT'/)
  assert.match(body, /data:\s*\{\s*value,\s*expected: expected == null \? null : expected\s*\}/)
  assert.match(body, /'Content-Type':\s*'application\/json'/)
})

test('完成与撤销手填的下一步各是一个 POST；业务错误带上响应里的 data', () => {
  assert.match(SRC, /export function completeProjectNextStep\(projectId, data\) \{\s*return request\(\{ url: `\/api\/projects\/\$\{projectId\}\/profile\/nextStep\/complete`, method: 'POST', data, logBody: false \}\)/)
  assert.match(SRC, /export function restoreProjectNextStep\(projectId, data\) \{\s*return request\(\{ url: `\/api\/projects\/\$\{projectId\}\/profile\/nextStep\/restore`, method: 'POST', data, logBody: false \}\)/)
  assert.match(SRC, /bizErr\.code = res\.data\.code;\s*\/\/[^\n]*\n\s*if \(res\.data\.data != null\) bizErr\.data = res\.data\.data;/)
})

test('getProjectConversations 走 params 而不是拼字符串', () => {
  const i = SRC.indexOf('export function getProjectConversations(')
  const body = SRC.slice(i, i + 420)
  assert.match(body, /params:\s*\{/)
  assert.match(body, /limit:\s*options\.limit\s*\|\|\s*20/)
  assert.match(body, /options\.before\s*\?\s*\{\s*before:\s*options\.before\s*\}/)
  assert.match(body, /options\.beforeId\s*\?\s*\{\s*beforeId:\s*options\.beforeId\s*\}/)
  assert.ok(!/conversations\?limit=/.test(body), 'query 不许拼进 url')
})

test('createTask 把请求体原样发给后端，不挑字段（概览的 origin 靠它带过去）', () => {
  const i = SRC.indexOf('export function createTask(data)')
  assert.ok(i > 0)
  assert.match(SRC.slice(i, SRC.indexOf('\n}', i)), /method: 'POST',\s*data\s*\}\)/)
})
