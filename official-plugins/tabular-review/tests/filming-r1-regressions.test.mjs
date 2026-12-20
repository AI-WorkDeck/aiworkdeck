// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Regression tests for Round-1 real-app filming findings (dev-board#2569):
// R1-1 blank setup keeps DRL import button visible & hides 0-col apply button
// R1-3 DRL dropdown preserves selectedFileId after parsing
// R1-4 Incremental Sync excludedFolders discovers new sibling folders while excluding unchecked ones
// R1-6 File Group row sub-label shows companion amendment filename instead of duplicating primary filename
import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { seededHost, openPanel, tick } from './lib/panel-env.mjs'

const require = createRequire(import.meta.url)
const M = require('../web/table-model.js')

test('R1-1 & R1-3: blank template keeps DRL import button visible, hides 0-col apply, and preserves selected DRL file after parse', async (t) => {
  const host = await seededHost({
    files: [
      { id: '10', path: '00-尽调指引与标准/并购尽调清单-DRL.docx', name: '并购尽调清单-DRL.docx' },
      { id: '11', path: '01-核心客户与供应合同/A.docx', name: 'A.docx' }
    ],
    noTable: true,
    parseDrl: () => ({
      sourceName: '并购尽调清单-DRL.docx',
      columns: [
        { title: '控制权变更条款', prompt: '控制权变更如何约定？', type: 'text' },
        { title: '违约金与责任上限', prompt: '违约金与赔偿上限？', type: 'text' }
      ]
    })
  })
  const ui = await openPanel(host, { language: 'zh-CN' })
  t.after(() => ui.close())

  // Switch to 空白 template — DRL import button must stay visible (R1-1)
  ui.q('[data-tpl="blank"]').click()
  await tick()
  const drlBtn = ui.q('[data-act="openSetupDrl"]')
  assert.ok(drlBtn, 'DRL import button must remain visible on blank template')

  // Open DRL inline in setup — apply button should be hidden until parsed items exist
  drlBtn.click()
  await tick()
  assert.equal(ui.q('[data-act="drlApply"]'), null, 'disabled 0-col apply button should not appear before parse')

  // Select DRL file and parse — dropdown must retain selectedFileId (R1-3)
  const sel = ui.q('#drl-file')
  sel.value = '10'
  sel.dispatchEvent(new sel.ownerDocument.defaultView.Event('change', { bubbles: true }))
  ui.q('[data-act="drlParseFile"]').click()
  await tick(4)

  assert.equal(ui.q('#drl-file').value, '10', 'DRL dropdown must retain selected fileId after parse')
  assert.ok(ui.q('[data-act="drlApply"]'), 'apply button appears once DRL items are parsed')
  assert.match(ui.q('.drl-box').textContent, /并购尽调清单-DRL\.docx/)
})

test('R1-4: detectNewFiles with excludedFolders discovers new sibling folders while keeping unchecked folders excluded', () => {
  const table = {
    meta: {
      createdAt: '2026-12-20T00:00:00Z',
      syncScope: {
        all: false,
        folders: ['01-核心客户与供应合同'],
        excludedFolders: ['00-尽调指引与标准']
      }
    },
    rows: [{ fileId: '1', pathAtAdd: '01-核心客户与供应合同/A.docx', order: 0 }]
  }
  const fileList = [
    { id: '1', path: '01-核心客户与供应合同/A.docx', name: 'A.docx' },
    { id: '2', path: '00-尽调指引与标准/DRL.docx', name: 'DRL.docx' },
    { id: '3', path: '05-补充上传合同/B.docx', name: 'B.docx' },
    { id: '4', path: '01-核心客户与供应合同/C.docx', name: 'C.docx' }
  ]
  const res = M.detectNewFiles(table, fileList)
  assert.deepEqual(res.newFiles.map((f) => f.id), ['3', '4'], 'must discover new sibling folder 05-补充上传合同 while keeping 00-尽调指引与标准 excluded')
})

test('R1-6: File Group row sub-label shows companion amendment filename instead of duplicating primary filename', async (t) => {
  const host = await seededHost({
    files: [
      { id: '1', path: '01-核心客户/华锐/01-主合同.docx', name: '01-主合同.docx' },
      { id: '2', path: '01-核心客户/华锐/02-第一号补充协议.docx', name: '02-第一号补充协议.docx' }
    ],
    cols: [{ id: 'q1', title: '控制权变更', prompt: '控制权变更？', type: 'text' }]
  })
  await host.call('docs.patch', {
    id: host.tableId,
    set: { 'row:1': { fileId: '1', groupFileIds: ['1', '2'], pathAtAdd: '01-核心客户/华锐/01-主合同.docx', order: 0 } },
    remove: ['row:2']
  })
  const ui = await openPanel(host, { language: 'zh-CN' })
  t.after(() => ui.close())

  const sub = ui.q('.fcol .fmeta')
  assert.ok(sub, 'file meta sub-label must render')
  assert.equal(sub.textContent.trim(), '+ 02-第一号补充协议.docx')
})
