// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 拖到编辑器建链的纯函数（evidenceLinkCore.js，exec/api 全部注入）：mock exec 按 action 返回，断言各条路径。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import { createEvidenceLinkForDrop, createEvidenceLinkForSelection, pickEvidenceTarget } from '../../src/pages/project-overview/evidenceLinkCore.js'

const BASE = 'https://checkba-internal.local/open'
const file = { id: 77, name: '营业执照.pdf' }
const WRAPPED_OLD = BASE + '?u=' + encodeURIComponent('checkba://filelink?k=EVID_OLD&projectId=1')

function harness({ selection, bookmarkOk = true, hyperlinkOk = true, insertOk = true, addTargetsError = null } = {}) {
  const calls = []
  const exec = async (action, params) => {
    calls.push([action, params])
    switch (action) {
      case 'get_selection_hyperlink': return selection
      case 'bookmark_selection': return bookmarkOk ? { success: true, name: params.name, text: 'x' } : { success: false, error: 'dup', message: 'dup' }
      case 'set_selection_hyperlink': return hyperlinkOk ? { success: true } : { success: false, message: 'no selection' }
      case 'insert_link_with_bookmark': return insertOk ? { success: true, bookmarkName: params.bookmarkName, text: params.text, url: params.url } : { success: false, message: 'readonly' }
      case 'get_bookmark_context': return { success: true, exists: true, sectionPath: '1/2', sectionTitle: '二、主体资格' }
      default: throw new Error('unexpected ' + action)
    }
  }
  const apiCalls = []
  const api = {
    createEvidenceLink: async (pid, body) => { apiCalls.push(['create', pid, body]); return { linkKey: body.linkKey, targets: [{ id: 501, fileId: 77 }] } },
    addEvidenceTargets: async (pid, key, targets) => {
      apiCalls.push(['add', pid, key, targets])
      if (addTargetsError) throw addTargetsError
      return { linkKey: key, targets: [{ id: 1, fileId: 3 }, { id: 9, fileId: 77 }, { id: 12, fileId: 77 }] }
    },
  }
  return { exec, api, calls, apiCalls, actions: () => calls.map((c) => c[0]) }
}
const run = (h) => createEvidenceLinkForDrop({ ...h, projectId: 1, docFileId: 10, file, internalBase: BASE })

test('无选区 → no_selection，不碰 worker 其它原语也不调 api', async () => {
  const h = harness({ selection: { success: true, url: '', hasSelection: false, text: '' } })
  assert.deepEqual(await run(h), { ok: false, reason: 'no_selection' })
  assert.deepEqual(h.actions(), ['get_selection_hyperlink'])
  assert.equal(h.apiCalls.length, 0)
})

test('新建：bookmark_selection + set_selection_hyperlink + createEvidenceLink，URL 带 k/projectId 不带 t', async () => {
  const h = harness({ selection: { success: true, url: '', hasSelection: true, text: ' 收购人成立于 2020 年 ' } })
  const r = await run(h)
  assert.equal(r.ok, true)
  assert.equal(r.created, true)
  assert.equal(r.recovered, false)
  assert.match(r.linkKey, /^EVID_[0-9A-HJKMNP-TV-Z]{26}$/)
  assert.equal(r.targetId, 501)
  assert.deepEqual(h.actions(), ['get_selection_hyperlink', 'bookmark_selection', 'set_selection_hyperlink', 'get_bookmark_context'])
  assert.equal(h.calls[1][1].name, r.linkKey)
  const url = h.calls[2][1].url
  assert.ok(url.startsWith(BASE + '?u='))
  assert.equal(decodeURIComponent(url.slice((BASE + '?u=').length)), `checkba://filelink?k=${r.linkKey}&projectId=1`)
  const [, pid, body] = h.apiCalls[0]
  assert.equal(h.apiCalls.length, 1)
  assert.equal(pid, 1)
  assert.equal(body.docFileId, 10)
  assert.equal(body.anchorText, '收购人成立于 2020 年')
  assert.equal(body.sectionPath, '1/2')
  assert.equal(body.sectionTitle, '二、主体资格')
  assert.equal(body.createdByKind, 'human')
  assert.deepEqual(body.targets, [{ fileId: 77, relation: 'supports', method: 'written_review' }])
})

test('两次选区写入都核验首次读取的完整原文，空格与换行不被 trim', async () => {
  const text = ' \t合同原文😀\n 第二行\u3000 '
  const h = harness({ selection: { success: true, url: '', hasSelection: true, text } })
  assert.equal((await run(h)).ok, true)
  assert.equal(h.calls[1][1].expectedText, text)
  assert.equal(h.calls[2][1].expectedText, text)
  assert.equal(h.apiCalls[0][2].anchorText, text.trim(), '保留既有展示摘要口径，不能拿它代替原文校验')
})

for (const changedBefore of ['bookmark_selection', 'set_selection_hyperlink']) {
  test(`选区在 ${changedBefore} 前变化时拒绝该步，不写入后端关联`, async () => {
    const original = ' 原文\n第二行 '
    let current = original, bookmarkCreated = false
    const h = harness()
    h.exec = async (action, params) => {
      h.calls.push([action, params])
      if (action === 'get_selection_hyperlink') {
        if (changedBefore === 'bookmark_selection') current = '另一处文字'
        return { success: true, text: original, url: '', hasSelection: true }
      }
      if (action === 'bookmark_selection' || action === 'set_selection_hyperlink') {
        // 与原生契约相同：显式 expectedText 才能核验，旧调用漏传会继续写。
        if (Object.hasOwn(params, 'expectedText') && params.expectedText !== current) {
          return { success: false, error: 'EVIDENCE_SELECTION_CHANGED' }
        }
        if (action === 'bookmark_selection') {
          bookmarkCreated = true
          if (changedBefore === 'set_selection_hyperlink') current = '另一处文字'
        }
        return { success: true }
      }
      return { success: true }
    }
    const result = await run(h)
    assert.equal(result.ok, false)
    assert.equal(result.reason, changedBefore === 'bookmark_selection' ? 'bookmark_failed' : 'hyperlink_failed')
    assert.equal(result.message, 'EVIDENCE_SELECTION_CHANGED')
    assert.equal(h.actions().at(-1), changedBefore)
    assert.equal(h.apiCalls.length, 0)
    assert.equal(bookmarkCreated, changedBefore === 'set_selection_hyperlink', '后一步失败不伪称前一步原子回滚')
  })
}

test('现有 WASM 两条真实方法兼容额外 expectedText 参数，保留实际选区文字', () => {
  const source = readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
  const methods = ['bookmark_selection', 'set_selection_hyperlink'].map(name => {
    const start = source.indexOf(`  ${name}(p) {`)
    assert.ok(start >= 0)
    const end = source.indexOf('\n  },', start)
    assert.ok(end > start)
    return source.slice(start, end + 5)
  })
  const text = ' 原文\n第二行 ', mutations = []
  const range = { getString: () => text, getText: () => ({
    insertTextContent: (target, bookmark, absorb) => mutations.push(['bookmark', target, bookmark.name, absorb]),
    createTextCursorByRange: () => ({ setPropertyValue: (key, value) => mutations.push([key, value]) }),
  }) }
  const actions = vm.runInNewContext(`({${methods.join('\n')}})`, {
    isWriterDoc: () => true, selectionRange: () => range, setLinkOn: (cursor, url) => cursor.setPropertyValue('HyperLinkURL', url),
    // 建链在修订关闭下写（教程反馈 75）：包装器被调用即记一笔。
    withRecordChangesOff: fn => { mutations.push(['recordChangesOff']); return fn() },
    bmFail: message => ({ success: false, message }), errStr: String,
    xModel: { getBookmarks: () => ({ hasByName: () => false }), createInstance: () => ({ setName(name) { this.name = name } }) },
    ctrl: { getSelection: () => ({ getCount: () => 1, getByIndex: () => range }) },
  })
  const bookmark = actions.bookmark_selection({ name: 'EVID_TEST', expectedText: text })
  const link = actions.set_selection_hyperlink({ url: BASE, expectedText: text })
  assert.equal(bookmark.success, true)
  assert.equal(link.success, true)
  assert.equal(bookmark.text, text)
  assert.equal(link.text, text)
  assert.deepEqual(mutations, [['bookmark', range, 'EVID_TEST', true], ['recordChangesOff'], ['HyperLinkURL', BASE]])
})

test('选区已带 filelink?k= → 复用 linkKey，只 addEvidenceTargets，取该文件下最新 target', async () => {
  const h = harness({ selection: { success: true, url: WRAPPED_OLD, hasSelection: true, text: '已关联文字' } })
  const r = await run(h)
  assert.equal(r.ok, true)
  assert.equal(r.created, false)
  assert.equal(r.recovered, false)
  assert.equal(r.linkKey, 'EVID_OLD')
  assert.equal(r.targetId, 12)
  assert.deepEqual(h.actions(), ['get_selection_hyperlink', 'get_bookmark_context'])
  assert.deepEqual(h.apiCalls, [['add', 1, 'EVID_OLD', [{ fileId: 77, relation: 'supports', method: 'written_review' }]]])
})

test('死锚点自愈：复用分支 addEvidenceTargets 404/「链接不存在」→ 回退 createEvidenceLink 带既有 linkKey，不再 bookmark_selection', async () => {
  for (const err of [Object.assign(new Error('HTTP 404'), { status: 404 }), new Error('链接不存在'), new Error('evidence link not found')]) {
    const h = harness({ selection: { success: true, url: WRAPPED_OLD, hasSelection: true, text: '已关联文字' }, addTargetsError: err })
    const r = await run(h)
    assert.equal(r.ok, true, err.message)
    assert.equal(r.recovered, true)
    assert.equal(r.created, false)
    assert.equal(r.linkKey, 'EVID_OLD')
    assert.equal(r.targetId, 501)
    assert.deepEqual(h.actions(), ['get_selection_hyperlink', 'get_bookmark_context'])
    assert.equal(h.apiCalls.length, 2)
    assert.equal(h.apiCalls[0][0], 'add')
    assert.equal(h.apiCalls[1][0], 'create')
    assert.equal(h.apiCalls[1][2].linkKey, 'EVID_OLD')
    assert.equal(h.apiCalls[1][2].anchorText, '已关联文字')
  }
})

test('复用分支其它错误（非 not-found）原样抛出，不回退建链', async () => {
  const h = harness({ selection: { success: true, url: WRAPPED_OLD, hasSelection: true, text: '文字' }, addTargetsError: new Error('无权限访问该项目') })
  await assert.rejects(run(h), /无权限/)
  assert.equal(h.apiCalls.length, 1)
})

test('bookmark 失败（重名等）→ bookmark_failed，不写超链接、不调 api', async () => {
  const h = harness({ selection: { success: true, url: '', hasSelection: true, text: '文字' }, bookmarkOk: false })
  const r = await run(h)
  assert.equal(r.ok, false)
  assert.equal(r.reason, 'bookmark_failed')
  assert.equal(r.message, 'dup')
  assert.deepEqual(h.actions(), ['get_selection_hyperlink', 'bookmark_selection'])
  assert.equal(h.apiCalls.length, 0)
})

test('超链接写入失败 → hyperlink_failed，不调 api', async () => {
  const h = harness({ selection: { success: true, url: '', hasSelection: true, text: '文字' }, hyperlinkOk: false })
  const r = await run(h)
  assert.equal(r.reason, 'hyperlink_failed')
  assert.equal(h.apiCalls.length, 0)
})

test('pickEvidenceTarget：t 命中优先；单条直接给；多条无 t → null', () => {
  const view = { targets: [{ id: 1, fileId: 3 }, { id: 2, fileId: 4 }] }
  assert.equal(pickEvidenceTarget(view, 2).id, 2)
  assert.equal(pickEvidenceTarget(view, '2').id, 2)
  assert.equal(pickEvidenceTarget(view, 99), null)
  assert.equal(pickEvidenceTarget(view, null), null)
  assert.equal(pickEvidenceTarget({ targets: [{ id: 5 }] }, null).id, 5)
  assert.equal(pickEvidenceTarget(null, null), null)
})

// 复核 F2：SDK evidence.link 与拖放共用 createEvidenceLinkForSelection——多 target + createdByKind 透传，
// 复用分支把整组 targets 追加到既有 linkKey 上。
test('createEvidenceLinkForSelection：多 target / createdByKind=plugin 透传，新建走书签+超链接', async () => {
  const h = harness({ selection: { success: true, url: '', hasSelection: true, text: '注册资本 100 万' } })
  const targets = [{ fileId: 77, relation: 'supports' }, { fileId: 78, locatorJson: '{"page":2}' }]
  const r = await createEvidenceLinkForSelection({ ...h, projectId: 1, docFileId: 10, internalBase: BASE, targets, createdByKind: 'plugin' })
  assert.equal(r.ok, true)
  assert.equal(r.created, true)
  assert.equal(r.selText, '注册资本 100 万')
  assert.equal(r.targetId, undefined, 'targetId 是拖放层的派生字段，核心层不给')
  assert.deepEqual(h.actions(), ['get_selection_hyperlink', 'bookmark_selection', 'set_selection_hyperlink', 'get_bookmark_context'])
  const [, , body] = h.apiCalls[0]
  assert.equal(body.createdByKind, 'plugin')
  assert.deepEqual(body.targets, targets)
})

test('createEvidenceLinkForSelection：选区已带 filelink?k= → 整组 targets 追加到既有 linkKey', async () => {
  const h = harness({ selection: { success: true, url: WRAPPED_OLD, hasSelection: true, text: 'x' } })
  const targets = [{ fileId: 77 }, { fileId: 78 }]
  const r = await createEvidenceLinkForSelection({ ...h, projectId: 1, docFileId: 10, internalBase: BASE, targets, createdByKind: 'plugin' })
  assert.equal(r.ok, true)
  assert.equal(r.created, false)
  assert.equal(r.linkKey, 'EVID_OLD')
  assert.deepEqual(h.actions(), ['get_selection_hyperlink', 'get_bookmark_context'])
  assert.deepEqual(h.apiCalls, [['add', 1, 'EVID_OLD', targets]])
})

// Configuring favorites also determines the tag for the next new reference.
test('drop uses the configured first tag, allows no default, and preserves a deduplicated target tag', async () => {
  for (const method of ['原件核对', null]) {
    const h = harness({ selection: { success: true, text: '合成选区', url: '' } })
    const result = await createEvidenceLinkForDrop({ ...h, projectId: 1, docFileId: 10, file, method })
    assert.equal(h.apiCalls[0][2].targets[0].method, method)
    assert.equal(result.method, method)
  }
  const h = harness({ selection: { success: true, text: '合成选区', url: WRAPPED_OLD } })
  h.api.addEvidenceTargets = async () => ({targets: [{id: 12, fileId: 77, method: '已有标签'}]})
  const result = await createEvidenceLinkForDrop({ ...h, projectId: 1, docFileId: 10, file, method: '新默认' })
  assert.equal(result.method, '已有标签')
})

// 教程反馈 77：回执小条避让刚建链的文字。
test('回执小条：链接末尾在画布下部时贴顶部，读不到光标就贴底部', async () => {
  const { evidenceBarPlacement } = await import('../../src/pages/project-overview/evidenceLinkCore.js')
  const at = (y, height = 20, frameHeight = 1000) => ({ success: true, nativeCaret: { x: 10, y, height, frameHeight } })
  assert.equal(evidenceBarPlacement(at(100)), 'bottom')
  assert.equal(evidenceBarPlacement(at(700)), 'top')
  assert.equal(evidenceBarPlacement(at(950)), 'top')
  assert.equal(evidenceBarPlacement({ success: true }), 'bottom')
  assert.equal(evidenceBarPlacement({ success: false, reason: 'not-writer' }), 'bottom')
  assert.equal(evidenceBarPlacement(null), 'bottom')
})

// dev-board#1887：没选文字直接拖到正文 → 在光标（客体已挪到松手处）插入可见锚点并建链。
test('无选区 + insertText → insert_link_with_bookmark 插锚点建链，书签名 = linkKey，不走选区原语', async () => {
  const h = harness({ selection: { success: true, url: '', hasSelection: false, text: '' } })
  const r = await createEvidenceLinkForDrop({ ...h, projectId: 1, docFileId: 10, file, internalBase: BASE, insertText: '【证据：营业执照.pdf】' })
  assert.equal(r.ok, true)
  assert.equal(r.created, true)
  assert.equal(r.targetId, 501)
  assert.deepEqual(h.actions(), ['get_selection_hyperlink', 'insert_link_with_bookmark', 'get_bookmark_context'])
  const ins = h.calls[1][1]
  assert.equal(ins.text, '【证据：营业执照.pdf】')
  assert.equal(ins.bookmarkName, r.linkKey)
  assert.equal(decodeURIComponent(ins.url.slice((BASE + '?u=').length)), `checkba://filelink?k=${r.linkKey}&projectId=1`)
  assert.equal(h.apiCalls[0][2].anchorText, '【证据：营业执照.pdf】')
  assert.equal(h.apiCalls[0][2].linkKey, r.linkKey)
})

test('有选区时 insertText 被忽略，仍在选区上建链', async () => {
  const h = harness({ selection: { success: true, url: '', hasSelection: true, text: '收购人' } })
  const r = await createEvidenceLinkForDrop({ ...h, projectId: 1, docFileId: 10, file, internalBase: BASE, insertText: '【证据：x】' })
  assert.equal(r.ok, true)
  assert.deepEqual(h.actions(), ['get_selection_hyperlink', 'bookmark_selection', 'set_selection_hyperlink', 'get_bookmark_context'])
  assert.equal(h.apiCalls[0][2].anchorText, '收购人')
})

test('插锚点失败或书签被改名 → 失败且不调 api', async () => {
  const h = harness({ selection: { success: true, hasSelection: false, text: '' }, insertOk: false })
  const r = await createEvidenceLinkForDrop({ ...h, projectId: 1, docFileId: 10, file, internalBase: BASE, insertText: 'A' })
  assert.equal(r.ok, false); assert.equal(r.reason, 'hyperlink_failed'); assert.equal(h.apiCalls.length, 0)
  const h2 = harness({ selection: { success: true, hasSelection: false, text: '' } })
  const exec0 = h2.exec
  h2.exec = async (a, p) => (a === 'insert_link_with_bookmark' ? { success: true, bookmarkName: p.bookmarkName + '_1' } : exec0(a, p))
  const r2 = await createEvidenceLinkForDrop({ ...h2, projectId: 1, docFileId: 10, file, internalBase: BASE, insertText: 'A' })
  assert.equal(r2.ok, false); assert.equal(r2.reason, 'bookmark_failed'); assert.equal(h2.apiCalls.length, 0)
})

test('SDK 路径（createEvidenceLinkForSelection 不给 insertText）无选区仍是 no_selection', async () => {
  const h = harness({ selection: { success: true, hasSelection: false, text: '' } })
  const r = await createEvidenceLinkForSelection({ ...h, projectId: 1, docFileId: 10, internalBase: BASE, targets: [{ fileId: 77 }] })
  assert.deepEqual(r, { ok: false, reason: 'no_selection' })
})

test('客体落点：无选区才派发合成单击并等光标挪动；有选区/非 Writer/画布外不动', async () => {
  const { placeCaretAtDrop } = await import('../../src/composables/zetaOfficeEvidenceDrop.js')
  function setup(first) {
    const events = []; let n = 0
    const win = { MouseEvent: class { constructor(type, init) { Object.assign(this, init, { type }) } } }
    const canvas = { ownerDocument: { defaultView: win }, getBoundingClientRect: () => ({ left: 0, top: 0, right: 500, bottom: 500 }),
      dispatchEvent: (e) => events.push([e.type, e.clientX, e.clientY]) }
    const execute = async (action) => { assert.equal(action, 'get_cursor_rect'); return n++ === 0 ? first : { success: true, collapsed: true, pos: { X: 9, Y: 9 } } }
    return { canvas, execute, events, calls: () => n }
  }
  const wait = async () => {}
  const g = setup({ success: true, collapsed: true, pos: { X: 1, Y: 1 } })
  assert.equal(await placeCaretAtDrop({ ...g, clientX: 120, clientY: 80, wait }), true)
  assert.deepEqual(g.events, [['mousedown', 120, 80], ['mouseup', 120, 80]])
  assert.equal(g.calls(), 2, '光标位置一变就放行')
  for (const first of [{ success: true, collapsed: false }, { success: false, reason: 'not-writer' }]) {
    const s = setup(first)
    assert.equal(await placeCaretAtDrop({ ...s, clientX: 120, clientY: 80, wait }), false)
    assert.equal(s.events.length, 0)
  }
  const out = setup({ success: true, collapsed: true })
  assert.equal(await placeCaretAtDrop({ ...out, clientX: 900, clientY: 80, wait }), false)
  assert.equal(out.calls(), 0)
  assert.equal(await placeCaretAtDrop({ ...out, execute: null, clientX: 10, clientY: 10, wait }), false)
})
