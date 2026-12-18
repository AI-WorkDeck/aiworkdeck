// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { describe, it } from 'node:test'
import assert from 'node:assert/strict'

import {
  MAX_SELECTION_CONTEXT_CHARS,
  MAX_SELECTION_PREVIEW_CHARS,
  normalizeSelectionText,
  buildActiveSelectionChip,
  readActiveSelection,
  readActivePointer,
  buildPointerFields,
  MAX_POINTER_PARAGRAPH_CHARS,
} from '../../src/pages/project-overview/activeSelectionContext.js'
import { buildAiSelectionRevisePrompt } from '../../src/utils/paragraphFormat.js'

describe('activeSelectionContext (dev-board#1430)', () => {
  it('normalizeSelectionText trims, normalizes CRLF, and caps at MAX_SELECTION_CONTEXT_CHARS', () => {
    assert.equal(normalizeSelectionText(''), '')
    assert.equal(normalizeSelectionText('   \n\t  '), '')
    assert.equal(normalizeSelectionText('  第一条\r\n第二条  '), '第一条\n第二条')
    const longText = '甲'.repeat(MAX_SELECTION_CONTEXT_CHARS + 50)
    assert.equal(normalizeSelectionText(longText).length, MAX_SELECTION_CONTEXT_CHARS)
  })

  it('buildActiveSelectionChip returns null when no active doc or mismatched fileId', () => {
    assert.equal(buildActiveSelectionChip({ fileId: 10, text: '违约金条款' }, null), null)
    assert.equal(
      buildActiveSelectionChip({ fileId: 10, text: '违约金条款' }, { id: '11', name: '合同.docx' }),
      null
    )
    assert.equal(
      buildActiveSelectionChip({ fileId: 10, text: '   ' }, { id: '10', name: '合同.docx' }),
      null
    )
  })

  it('buildActiveSelectionChip builds preview and length for matching active doc', () => {
    const chip = buildActiveSelectionChip(
      { fileId: 10, text: '违约金按合同总额百分之三十计算\n逾期每日万分之五' },
      { id: '10', name: '合同.docx' }
    )
    assert.ok(chip)
    assert.equal(chip.text, '违约金按合同总额百分之三十计算\n逾期每日万分之五')
    assert.equal(chip.length, 24)
    assert.equal(chip.preview, '违约金按合同总额百分之三十计算 逾期每日万分之五')

    const longRaw = '一二三四五六七八九十'.repeat(5)
    const longChip = buildActiveSelectionChip(
      { fileId: 10, text: longRaw },
      { id: '10', name: '合同.docx' }
    )
    assert.equal(longChip.preview, longRaw.slice(0, MAX_SELECTION_PREVIEW_CHARS) + '…')
  })

  it('readActiveSelection reads from LibreOfficeEditor via background get_selection', async () => {
    const calls = []
    const libreRefs = {
      'left:101': {
        ready: true,
        docLoadFailed: false,
        _reloading: false,
        file: { id: 101 },
        executor: {
          async executeCommand(action, params, opts) {
            calls.push({ action, params, opts })
            return { success: true, text: '  第八条 违约责任  ' }
          },
        },
      },
    }
    const sel = await readActiveSelection(libreRefs, {}, { side: 'left', fileId: 101 })
    assert.deepEqual(sel, { fileId: 101, text: '第八条 违约责任' })
    assert.equal(calls.length, 1)
    assert.equal(calls[0].action, 'get_selection')
    assert.deepEqual(calls[0].opts, { background: true })
  })

  it('readActiveSelection reads from PlainTextEditor getSelectionText', async () => {
    const plainRefs = {
      left: {
        phase: 'ready',
        file: { id: 202 },
        getSelectionText() {
          return '  revise this section  '
        },
      },
    }
    const sel = await readActiveSelection({}, plainRefs, { side: 'left', fileId: 202 })
    assert.deepEqual(sel, { fileId: 202, text: 'revise this section' })
  })

  it('buildAiSelectionRevisePrompt formats prompt with fileName, excerpt, and instruction', () => {
    const t = (key, params = {}) => {
      if (key === 'editor.format.aiSelectionRevisePrompt') {
        return `请针对《${params.name}》中选中的以下内容进行修订：\n「${params.selection}」\n修订要求：${params.instruction}`
      }
      return key
    }
    const prompt = buildAiSelectionRevisePrompt({
      fileName: '技术服务合同.docx',
      selectedText: '乙方应于三日内交付全部成果',
      instruction: '改为五个工作日内交付，并补充验收标准',
    }, t)
    assert.match(prompt, /《技术服务合同\.docx》/)
    assert.match(prompt, /乙方应于三日内交付全部成果/)
    assert.match(prompt, /改为五个工作日内交付，并补充验收标准/)
  })
})

describe('Writer 指针 (get_ai_pointer)', () => {
  it('buildPointerFields: 选区取实时文本并带锚点/段号', () => {
    assert.deepEqual(
      buildPointerFields({ kind: 'selection', selectionText: '  违约金条款 ', anchorId: '__ai_anchor_3', paragraphIndex: 5 }),
      { pointerAnchorId: '__ai_anchor_3', pointerParagraphIndex: 5, selectionText: '违约金条款' }
    )
  })

  it('buildPointerFields: 无选区带光标段落，超长安全截断，缺锚点/段号则省略', () => {
    const r = buildPointerFields({ kind: 'cursor', paragraphText: '甲'.repeat(MAX_POINTER_PARAGRAPH_CHARS + 10), paragraphIndex: -1 })
    assert.equal(r.cursorParagraphText.length, MAX_POINTER_PARAGRAPH_CHARS)
    assert.equal('pointerAnchorId' in r, false)
    assert.equal('pointerParagraphIndex' in r, false)
  })

  it('buildPointerFields: none / 空 / 非法输入返回 {}', () => {
    assert.deepEqual(buildPointerFields(null), {})
    assert.deepEqual(buildPointerFields({ kind: 'none' }), {})
    assert.deepEqual(buildPointerFields({ kind: 'cursor', paragraphText: '  ' }), {})
    assert.deepEqual(buildPointerFields({ kind: 'selection', selectionText: '', anchorId: 'x' }), {})
  })

  it('readActivePointer: 调 get_ai_pointer；非 Writer / 失败返回 null', async () => {
    const calls = []
    const mk = (extra = {}) => ({
      ready: true, file: { id: 7 }, docKind: 'writer',
      executor: { executeCommand: async (a) => { calls.push(a); return { success: true, kind: 'cursor', paragraphText: '段' } } },
      ...extra,
    })
    assert.equal((await readActivePointer({ 'left:7': mk() }, { side: 'left', fileId: 7 })).kind, 'cursor')
    assert.deepEqual(calls, ['get_ai_pointer'])
    assert.equal(await readActivePointer({ 'left:7': mk({ docKind: 'sheet' }) }, { side: 'left', fileId: 7 }), null)
    const bad = mk({ executor: { executeCommand: async () => { throw new Error('x') } } })
    assert.equal(await readActivePointer({ 'left:7': bad }, { side: 'left', fileId: 7 }), null)
  })

  it('打开定位选上的引文不是用户选区：不做胶囊、不随消息发出（dev-board#2513）', async () => {
    const QUOTE = 'Neither Party may assign or transfer any of its rights'
    const mk = (res, isLocatorSelection) => ({
      ready: true, file: { id: 9 }, docKind: 'writer', isLocatorSelection,
      executor: { executeCommand: async () => res },
    })
    const asked = []
    const fromLocator = (t) => { asked.push(t); return t === QUOTE }
    // 胶囊
    assert.deepEqual(await readActiveSelection({ 'left:9': mk({ success: true, text: QUOTE }, fromLocator) }, {}, { side: 'left', fileId: 9 }), { fileId: 9, text: '' })
    assert.deepEqual(await readActiveSelection({ 'left:9': mk({ success: true, text: 'prior written consent' }, fromLocator) }, {}, { side: 'left', fileId: 9 }), { fileId: 9, text: 'prior written consent' })
    // 发送时的实时指针
    assert.equal(await readActivePointer({ 'left:9': mk({ success: true, kind: 'selection', selectionText: QUOTE }, fromLocator) }, { side: 'left', fileId: 9 }), null)
    assert.equal((await readActivePointer({ 'left:9': mk({ success: true, kind: 'selection', selectionText: 'other' }, fromLocator) }, { side: 'left', fileId: 9 })).kind, 'selection')
    assert.equal((await readActivePointer({ 'left:9': mk({ success: true, kind: 'cursor', paragraphText: '段' }, fromLocator) }, { side: 'left', fileId: 9 })).kind, 'cursor')
    assert.deepEqual(asked, [QUOTE, 'prior written consent', QUOTE, 'other'])
    // 空选区（用户点了别处）也要交给实例判断，让它作废定位记录
    asked.length = 0
    await readActiveSelection({ 'left:9': mk({ success: true, text: '' }, fromLocator) }, {}, { side: 'left', fileId: 9 })
    assert.deepEqual(asked, [''])
    // 旧实例没有这个方法、或方法抛错：照旧
    assert.deepEqual(await readActiveSelection({ 'left:9': mk({ success: true, text: QUOTE }) }, {}, { side: 'left', fileId: 9 }), { fileId: 9, text: QUOTE })
    assert.deepEqual(await readActiveSelection({ 'left:9': mk({ success: true, text: QUOTE }, () => { throw new Error('x') }) }, {}, { side: 'left', fileId: 9 }), { fileId: 9, text: QUOTE })
  })
})
