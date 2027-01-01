// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「最近的前端报错」随反馈离开本机：文件名、用户写的字、令牌都不能带出去，定位用的固定说法与位置要留下（dev-board#2939）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { getRecentErrors, recordFrontendError } from '../../src/utils/errorBuffer.js'

const last = (entry) => { recordFrontendError(entry); return getRecentErrors().at(-1) }

test('file names, user text and tokens never enter the buffer', () => {
  const secrets = ['张三离婚协议.docx', '请把违约金改成三十万', 'awdt_S3CRETVALUE', 'S3CRETSIG', 'zhangsan', 'Acme merger.pdf']
  const messages = [
    '打不开 张三离婚协议.docx', 'Cannot open Acme merger.pdf', '请把违约金改成三十万',
    `Unexpected token '请', "请把违约金改成三十万" is not valid JSON`,
    'Failed to fetch https://files.example.com/a?Signature=S3CRETSIG', 'Request failed with status code 401 token=awdt_S3CRETVALUE',
    "Cannot read properties of undefined (reading '张三离婚协议.docx')", 'TypeError: Failed to fetch 张三离婚协议.docx',
  ]
  for (const message of messages) {
    last({
      kind: 'error', message, source: 'file:///Users/zhangsan/张三离婚协议.docx?token=awdt_S3CRETVALUE:3:4',
      stack: `Error: ${message}\n请把违约金改成三十万\n    at open (file:///Users/zhangsan/app/index-a1.js?token=awdt_S3CRETVALUE:10:20)\n    at 张三离婚协议.docx (Acme merger.pdf:1:2)`,
    })
  }
  const sent = JSON.stringify(getRecentErrors())
  for (const secret of secrets) assert.ok(!sent.includes(secret), `${secret} in ${sent}`)
})

test('what locates the error stays', () => {
  const e = last({
    kind: 'error', message: "Uncaught TypeError: Cannot read properties of undefined (reading 'sheet')", source: 'http://127.0.0.1:5269/assets/index-a1B2.js:10:20',
    stack: "TypeError: Cannot read properties of undefined (reading 'sheet')\n    at Proxy.openFile (http://127.0.0.1:5269/assets/index-a1B2.js:10:20)\n    at async http://127.0.0.1:5269/assets/vendor.js:3:4",
  })
  assert.equal(e.message, "Uncaught TypeError: Cannot read properties of undefined (reading 'sheet')")
  assert.equal(e.source, 'index-a1B2.js:10:20')
  assert.equal(e.stack, 'at Proxy.openFile (index-a1B2.js:10:20)\nat ? (vendor.js:3:4)')
  assert.equal(last({ message: 'Failed to fetch' }).message, 'Failed to fetch')
  assert.equal(last({ message: 'Request failed with status code 502' }).message, 'Request failed with status code 502')
  assert.equal(last({ stack: 'run@http://h/app.js:1:2' }).stack, 'at run (app.js:1:2)')
  assert.equal(last({ message: '保存失败' }).message, '[4 chars]')
})

test('message lines that look like stack frames are dropped', () => {
  for (const line of [
    'zhangsan@acme.com 10:30:00', 'awdt_S3CRETVALUE@127.0.0.1:8080:1:2', 'please change the price@10:30:00',
    'at zhangsan@acme.com 10:30:00', '    at Acme merger.pdf:1:2', 'at please change the price (10:30:00)', 'at Acme-merger.html:3:4',
    'please change the price@Acme-merger.html:3:4', 'at open (http://h/张三离婚协议.docx:1:2)',
  ]) assert.equal(last({ message: 'x', stack: `Error: 保存失败\n${line}` }).stack, '', line)
  const frames = last({ stack: ['please change the price@http://h/app.js:1:2', 'awdt_S3CRETVALUE@http://h/app.js:3:4', '    at async Proxy.save (file:///Users/zhangsan/app/index-a1.js:5:6)', '    at new Sheet (http://h/app.js:7:8)'].join('\n') })
  assert.equal(frames.stack, 'at ? (app.js:1:2)\nat ? (app.js:3:4)\nat async Proxy.save (index-a1.js:5:6)\nat new Sheet (app.js:7:8)')
})
