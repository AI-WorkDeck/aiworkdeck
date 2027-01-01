// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { JSDOM } from 'jsdom'
import { attachImeOverlay } from '../../src/composables/zetaOfficeImeOverlay.js'

// Exercise the real input listeners. These event sequences cover composition
// ordering differences; they do not claim to emulate a particular system IME.
function fixture(t, options = {}) {
  const dom = new JSDOM('<div><canvas></canvas></div>', { pretendToBeVisual: true })
  const saved = Object.fromEntries(['document', 'navigator', 'getComputedStyle'].map(key =>
    [key, Object.getOwnPropertyDescriptor(globalThis, key)]))
  for (const [key, value] of Object.entries({ document: dom.window.document,
    navigator: dom.window.navigator, getComputedStyle: dom.window.getComputedStyle })) {
    Object.defineProperty(globalThis, key, { configurable: true, value })
  }
  const commits = [], commands = []
  const overlay = attachImeOverlay({ canvas: document.querySelector('canvas'),
    commit: text => { commits.push(text); return { success: true } },
    sendCommand: async (action, params) => { commands.push({ action, params }); return { success: true } },
    onEnter: async () => ({ success: true }),
    ...options,
  })
  t.after(() => {
    overlay.destroy(); dom.window.close()
    for (const [key, descriptor] of Object.entries(saved)) {
      if (descriptor) Object.defineProperty(globalThis, key, descriptor)
      else delete globalThis[key]
    }
  })
  const input = overlay.element
  const composition = (type, data = '') => input.dispatchEvent(
    new dom.window.CompositionEvent(type, { data, bubbles: true }))
  const change = (data, inputType, isComposing, value = data) => {
    input.value = value
    input.dispatchEvent(new dom.window.InputEvent('input', { data, inputType, isComposing, bubbles: true }))
  }
  const start = () => {
    composition('compositionstart')
    composition('compositionupdate', 'zhongwen')
    change('zhongwen', 'insertCompositionText', true)
  }
  const key = props => {
    const event = new dom.window.KeyboardEvent('keydown', { bubbles: true, cancelable: true, ...props })
    input.dispatchEvent(event)
    return event
  }
  return { commits, commands, input, composition, change, start, key }
}

for (const inputType of ['insertText', 'insertFromComposition']) {
  test(`confirmed ${inputType} commits before a delayed compositionend without requiring a click`, t => {
    const f = fixture(t); f.start()
    f.change('中文', inputType, false)
    assert.deepEqual(f.commits, ['中文'], 'a final non-composing input must not stay in the transparent input')
    f.composition('compositionend', '中文')
    assert.deepEqual(f.commits, ['中文'], 'the delayed end event must not repeat the committed phrase')
  })
}

for (const inputType of ['insertText', 'insertFromComposition', 'insertCompositionText']) {
  test(`empty compositionend does not discard a following final ${inputType}`, t => {
    const f = fixture(t); f.start()
    f.composition('compositionend', '')
    assert.deepEqual(f.commits, [], 'an empty end can be cancellation and must not commit raw preedit')
    f.change('中文', inputType, false)
    assert.deepEqual(f.commits, ['中文'])
  })
}

test('nonempty compositionend deduplicates its matching trailing insertText', t => {
  const f = fixture(t); f.start()
  f.composition('compositionend', '中文')
  assert.deepEqual(f.commits, ['中文'])
  f.change('中文', 'insertText', false)
  assert.deepEqual(f.commits, ['中文'])
})

test('mid-composition text and Space/number candidate keys never commit preedit or forward editor commands', t => {
  const f = fixture(t); f.start()
  for (const isComposing of [true, false]) {
    assert.equal(f.key({ key: ' ', code: 'Space', keyCode: 32, isComposing }).defaultPrevented, false)
    assert.equal(f.key({ key: '2', code: 'Digit2', keyCode: 50, isComposing }).defaultPrevented, false)
  }
  f.composition('compositionupdate', '中文')
  f.change('中文', 'insertCompositionText', true)
  assert.deepEqual(f.commits, [])
  assert.deepEqual(f.commands, [])
  f.composition('compositionend', '中文')
  assert.deepEqual(f.commits, ['中文'])
})

test('punctuation immediately after a composition commit is not swallowed', t => {
  const f = fixture(t); f.start()
  f.composition('compositionend', '中文')
  f.change('，', 'insertText', false)
  f.change('。', 'insertText', false)
  assert.deepEqual(f.commits, ['中文', '，', '。'])
})

test('cancelled composition does not insert preedit and does not swallow the next punctuation', t => {
  const f = fixture(t); f.start()
  f.composition('compositionend', '')
  assert.deepEqual(f.commits, [])
  f.change('，', 'insertText', false)
  assert.deepEqual(f.commits, ['，'])
})

for (const inputType of ['insertCompositionText', 'insertFromComposition']) {
  test(`normal nonempty compositionend commits once with a trailing ${inputType}`, t => {
    const f = fixture(t); f.start()
    f.composition('compositionend', '中文')
    assert.deepEqual(f.commits, ['中文'])
    f.change('中文', inputType, false)
    assert.deepEqual(f.commits, ['中文'])
  })
}

test('normal compositionend commits once even when there is no trailing input', async t => {
  const f = fixture(t); f.start()
  f.composition('compositionend', '中文')
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.deepEqual(f.commits, ['中文'])
  f.change('，', 'insertText', false)
  assert.deepEqual(f.commits, ['中文', '，'])
})

test('composition cleanup deletion is not a successful commit and cannot suppress the later end text', t => {
  const f = fixture(t); f.start()
  f.change(null, 'deleteCompositionText', false, '')
  assert.deepEqual(f.commits, [])
  f.composition('compositionend', '中文')
  assert.deepEqual(f.commits, ['中文'])
})

test('deleting part of preedit cannot insert the remaining raw input value into the document', t => {
  const f = fixture(t); f.start()
  f.change(null, 'deleteContentBackward', false, 'zhong')
  assert.deepEqual(f.commits, [], 'a deletion event is not confirmation of the remaining preedit')
  f.composition('compositionend', '中')
  assert.deepEqual(f.commits, ['中'])
})

test('an empty final input does not count as a committed phrase before a nonempty end', t => {
  const f = fixture(t); f.start()
  f.change('', 'insertText', false)
  assert.deepEqual(f.commits, [])
  f.composition('compositionend', '中文')
  assert.deepEqual(f.commits, ['中文'])
})

test('a deletion outside composition never types the leftover box value into the document', t => {
  const f = fixture(t); f.start()
  f.composition('compositionend', '中文')
  f.change(null, 'deleteContentBackward', false, 'stale')
  f.change(null, 'historyUndo', false, 'zhongwen')
  assert.deepEqual(f.commits, ['中文'])
  assert.equal(f.input.value, '')
})

test('a genuine keystroke right after a one-letter commit is typed, not taken for the IME echo', t => {
  const f = fixture(t); f.start()
  f.composition('compositionend', 'a')
  f.key({ key: 'a', code: 'KeyA', keyCode: 65 })
  f.change('a', 'insertText', false)
  assert.deepEqual(f.commits, ['a', 'a'])
})

// dev-board#606. An early confirm (#600) inserts the phrase, but the BROWSER
// composition may still be open: macOS keeps its marked-text session alive, so
// the overlay must keep treating the rest of that composition as IME traffic.
// Pretending it ended typed raw pinyin into the document and forwarded control
// keys that belonged to the candidate window.
test('an early confirm leaves the still-open composition to the IME, not to the document', t => {
  const f = fixture(t); f.start()
  f.change('文件', 'insertText', false)
  assert.deepEqual(f.commits, ['文件'])
  f.composition('compositionupdate', 'ziliao')
  f.change('文件ziliao', 'insertCompositionText', true)
  f.change('ziliao', 'insertText', false)
  assert.deepEqual(f.commits, ['文件'],
    'the rest of the composition must not be typed into the document as raw letters')
})

test('an early confirm does not clear the box while the browser composition is open', t => {
  const f = fixture(t); f.start()
  f.change('文件', 'insertText', false)
  assert.equal(f.input.value, '文件',
    'clearing the box tears the DOM buffer away from the open marked-text session')
})

test('control keys during a still-open composition after an early confirm stay with the IME', t => {
  const f = fixture(t); f.start()
  f.change('文件', 'insertText', false)
  assert.equal(f.key({ key: 'Backspace', code: 'Backspace', keyCode: 8 }).defaultPrevented, false)
  assert.equal(f.key({ key: 'Enter', code: 'Enter', keyCode: 13 }).defaultPrevented, false)
  assert.equal(f.key({ key: 'ArrowLeft', code: 'ArrowLeft', keyCode: 37 }).defaultPrevented, false)
  assert.deepEqual(f.commands, [], 'these keys drive the candidate window, not the document')
})

test('compositionend repeating an early-confirmed phrase neither repeats nor drops it', t => {
  const f = fixture(t); f.start()
  f.change('文件', 'insertText', false)
  f.composition('compositionend', '文件')
  assert.deepEqual(f.commits, ['文件'])
  assert.equal(f.input.value, '', 'the end of the composition is where the box is cleared')
})

test('compositionend that extends an early-confirmed phrase types only the added text', t => {
  const f = fixture(t); f.start()
  f.change('文件', 'insertText', false)
  f.composition('compositionend', '文件资料')
  assert.deepEqual(f.commits, ['文件', '资料'])
})

test('compositionend unrelated to the early-confirmed phrase is typed in full', t => {
  const f = fixture(t); f.start()
  f.change('文件', 'insertText', false)
  f.composition('compositionend', '你好')
  assert.deepEqual(f.commits, ['文件', '你好'])
})

test('a new composition after an early confirm commits its own phrase once', t => {
  const f = fixture(t); f.start()
  f.change('文件', 'insertText', false)
  f.composition('compositionend', '文件')
  f.start()
  f.composition('compositionend', '资料')
  assert.deepEqual(f.commits, ['文件', '资料'])
})

test('the overlay input is opacity 0, not merely transparent text (dev-board#606)', t => {
  const f = fixture(t)
  assert.equal(f.input.style.opacity, '0', 'color/caretColor transparent does not hide the IME composition marker the browser paints')
  assert.notEqual(f.input.style.visibility, 'hidden', 'hiding it that way would drop focus and the IME with it')
  assert.notEqual(f.input.style.display, 'none')
})

test('preedit exposes the focused native input and preserves a middle selection until commit', t => {
  const f = fixture(t); f.start()
  assert.equal(f.input.style.opacity, '1')
  assert.equal(f.input.style.caretColor, 'var(--awd-text)')
  assert.equal(f.input.style.pointerEvents, 'auto')
  assert.equal(document.activeElement, f.input)
  f.input.setSelectionRange(3, 3)
  f.composition('compositionupdate', 'zhongwen')
  assert.equal(f.input.selectionStart, 3, 'rendering must not reset the native preedit cursor')
  for (const key of ['ArrowLeft', 'ArrowRight', 'Backspace', 'Delete']) {
    assert.equal(f.key({ key, isComposing: true }).defaultPrevented, false)
  }
  assert.deepEqual(f.commands, [])
  assert.deepEqual(f.commits, [])
  f.composition('compositionend', '中文')
  assert.equal(f.input.style.opacity, '0')
  assert.equal(f.input.style.pointerEvents, 'none')
  assert.deepEqual(f.commits, ['中文'])
})

test('recovery observes confirmed text once, never preedit, and never logs content', async t => {
  const events = [], logs = []
  const f = fixture(t, { onRecovery: e => events.push(e), onLog: line => logs.push(line) })
  f.start()
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.deepEqual(events, [])
  f.composition('compositionend', '原文𠮷🙂')
  f.change('原文𠮷🙂', 'insertText', false)
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(events.filter(e => e.kind === 'text').length, 1)
  assert.equal(events[0].text, '原文𠮷🙂')
  assert.equal(logs.some(line => line.includes('原文') || line.includes('zhongwen')), false)
  f.key({ key: 'Enter' })
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(events.at(-1).kind, 'submit')
  f.key({ key: 'Escape' })
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.equal(events.at(-1).kind, 'discard')
})
test('recovery callback failure cannot fail confirmed input', async t => {
  const errors = []
  const f = fixture(t, { onRecovery: () => { throw Error('full') }, onError: e => errors.push(e) })
  f.change('继续输入', 'insertText', false)
  await new Promise(resolve => setTimeout(resolve, 0))
  assert.deepEqual(f.commits, ['继续输入'])
  assert.deepEqual(errors, [])
})

// dev-board#3203: a character key whose character never comes is named
const wait = ms => new Promise(r => setTimeout(r, ms))
const lostKeys = (t, options) => {
  const lost = [], f = fixture(t, { onError: (_message, code, _refused, text) => lost.push([code, text]), ...options })
  return Object.assign(f, { lost, press: (char, o = {}) => f.key({ key: char, ...o }), type: char => { f.key({ key: char }); f.change(char, 'insertText', false) } })
}
test('keys whose characters never arrive are named once, the ones that arrived are not', async t => {
  const f = lostKeys(t)
  f.type('a'); for (const c of 'bcd') f.press(c); f.type('e'); await wait(750)
  assert.deepEqual(f.commits, ['a', 'e']); assert.deepEqual(f.lost, [['INPUT_NOT_TAKEN', 'bcd']])
  f.type('g'); await wait(750); assert.equal(f.lost.length, 1)
})
test('nothing is called lost: another character came, a shortcut, a held key, an input method, a key this page took', async t => {
  const f = lostKeys(t)
  f.press(','); f.change('\uff0c', 'insertText', false)
  f.press('b', { metaKey: true }); f.press('b', { ctrlKey: true }); f.press('\u00e5', { altKey: true }); f.press('a', { repeat: true }); f.press('Shift'); f.press('ArrowLeft')
  f.press('n', { keyCode: 229 }); f.press('h'); f.start(); f.composition('compositionend', '\u4e2d')
  f.input.addEventListener('keydown', e => e.preventDefault(), { once: true }); f.press('q')
  await wait(750); assert.deepEqual(f.lost, [])
})
