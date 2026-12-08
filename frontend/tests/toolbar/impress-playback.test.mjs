// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { CN_FONT_SIZES, PT_FONT_SIZES } from '../../src/utils/paragraphFormat.js'
import * as viewPrefs from '../../src/utils/editorViewPrefs.js'
const source = readFileSync(new URL('../../src/components/EditorToolbar.vue', import.meta.url), 'utf8')
function vmFor(handler) {
  const component = new Function('bindHorizontalWheel', 'watchScrollEdges', 'isEnglish', 'host', 'CN_FONT_SIZES', 'PT_FONT_SIZES', 'ParagraphFormatPanel', 'SystemFontsPanel', ...Object.keys(viewPrefs), source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>')).replace(/^import .*$/gm, '').replace('export default', 'return'))(() => () => {}, () => () => {}, () => false, {}, CN_FONT_SIZES, PT_FONT_SIZES, {}, {}, ...Object.values(viewPrefs))
  const events = [], calls = [], phases = []
  const vm = { ...component.data(), isImpress: true, impressState: { slideNumber: 3, slideCount: 9 }, $t: k => k, $emit: (e, payload) => { events.push(e); if (e === 'slideshow') phases.push(payload) }, executor: { executeCommand: async (action, params) => { calls.push({ action, params }); return handler(params) } } }
  for (const [name, method] of Object.entries(component.methods)) vm[name] = method.bind(vm)
  vm.refresh = async () => { vm.refreshed = true }
  vm.closeMenus = () => {}
  return { vm, calls, events, phases }
}
test('starts current slide without document modification and synchronizes native exit', async () => {
  const { vm, calls, events } = vmFor(({ operation }) => ({ success: true, running: operation === 'start', slideNumber: 3, slideCount: 9 }))
  await vm.controlSlideshow('start')
  assert.deepEqual(calls[0], { action: 'slide_show_control', params: { operation: 'start', slideNumber: 3 } })
  assert.equal(vm.slideshowRunning, true)
  assert.ok(vm._slideshowTimer)
  assert.deepEqual(events.filter(e => e !== 'slideshow'), ['focus-editor'])
  await vm.controlSlideshow('state')
  assert.equal(vm.slideshowRunning, false)
  assert.equal(vm._slideshowOwner, null)
  assert.equal(vm.refreshed, true)
  vm.disposeSlideshow()
})
test('disposal ends only original executor and ignores its late start result', async () => {
  let resolve
  const { vm, calls } = vmFor(({ operation }) => operation === 'start' ? new Promise(r => { resolve = r }) : { success: true, running: false })
  const start = vm.controlSlideshow('start')
  await vm.controlSlideshow('start')
  assert.equal(calls.length, 1)
  vm.disposeSlideshow()
  vm.executor = { executeCommand: () => { throw Error('must not touch new document') } }
  resolve({ success: true, running: true })
  await start
  assert.equal(vm.slideshowRunning, false)
  assert.equal(calls[1].params.operation, 'end')
})
test('failed exit retains playback controls and polling', async () => {
  const { vm } = vmFor(({ operation }) => operation === 'start' ? { success: true, running: true } : { success: false })
  await vm.controlSlideshow('start')
  await vm.controlSlideshow('end')
  assert.equal(vm.slideshowRunning, true)
  assert.equal(vm.slideshowBusy, false)
  assert.equal(vm.slideshowError, 'editor.toolbar.opFailed')
  vm.disposeSlideshow()
})
test('host Escape ends show; non-PPT toolbar cannot invoke playback', async () => {
  const { vm, calls } = vmFor(({ operation }) => ({ success: true, running: operation !== 'end' }))
  vm.isImpress = false
  await vm.controlSlideshow('start')
  assert.equal(calls.length, 0)
  vm.isImpress = true
  await vm.controlSlideshow('start')
  let prevented = false
  vm.onDocKeydown({ key: 'Escape', preventDefault() { prevented = true } })
  await Promise.resolve()
  assert.equal(prevented, true)
  assert.equal(calls.at(-1).params.operation, 'end')
  vm.disposeSlideshow()
})
test('Escape during a native state read is queued until that read completes', async () => {
  let resolveState
  const { vm, calls } = vmFor(({ operation }) => operation === 'state' ? new Promise(resolve => { resolveState = resolve }) : { success: true, running: operation === 'start' })
  await vm.controlSlideshow('start')
  const poll = vm.controlSlideshow('state')
  vm.onDocKeydown({ key: 'Escape', preventDefault() {} })
  assert.equal(calls.at(-1).params.operation, 'state')
  resolveState({ success: true, running: true })
  await poll
  assert.equal(calls.at(-1).params.operation, 'end')
  assert.equal(vm.slideshowRunning, false)
  vm.disposeSlideshow()
})

test('visible navigation during background polling is applied after the read', async () => {
  let resolveState
  const { vm, calls } = vmFor(({ operation }) => operation === 'state' ? new Promise(resolve => { resolveState = resolve }) : { success: true, running: true, slideNumber: operation === 'previous' ? 2 : 3 })
  await vm.controlSlideshow('start')
  const poll = vm.controlSlideshow('state')
  assert.equal(vm.slideshowBusy, false)
  await vm.controlSlideshow('previous')
  assert.equal(calls.at(-1).params.operation, 'state')
  resolveState({ success: true, running: true, slideNumber: 3 })
  await poll
  assert.equal(calls.at(-1).params.operation, 'previous')
  assert.equal(vm.slideshowNumber, 2)
  vm.disposeSlideshow()
})

// patrol 1202-2210: the host plays the show full screen. 'starting' is emitted inside the click (the user
// gesture full screen needs), 'running' carries the show's slide for the thumbnails, 'ended' always follows.
test('slideshow phases: starting synchronously, running with the slide, ended on exit and on failure', async () => {
  const { vm, phases } = vmFor(({ operation }) => ({ success: true, running: operation !== 'end', slideNumber: operation === 'next' ? 4 : 3, slideCount: 9 }))
  const start = vm.controlSlideshow('start')
  assert.deepEqual(phases, [{ phase: 'starting' }], 'emitted before the engine answers')
  await start
  await vm.controlSlideshow('next')
  await vm.controlSlideshow('end')
  assert.deepEqual(phases.slice(1), [{ phase: 'running', slideNumber: 3, slideCount: 9 }, { phase: 'running', slideNumber: 4, slideCount: 9 }, { phase: 'ended', slideNumber: 3, slideCount: 9 }])
  const failed = vmFor(() => ({ success: false }))
  globalThis.uni = { showToast() {} }
  await failed.vm.controlSlideshow('start')
  assert.deepEqual(failed.phases.map(p => p.phase), ['starting', 'ended'], 'a failed start releases full screen once')
})

test('editor: full screen on starting, slide strip follows, leaving full screen ends the show', async () => {
  const editor = readFileSync(new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')
  const body = editor.slice(editor.indexOf('    onSlideshow({'), editor.indexOf('    onToolbarState(state) {'))
  const onSlideshow = Function('return ({' + body + '})')().onSlideshow
  const listeners = {}
  let fullscreenElement = null, ended = 0
  const el = { requestFullscreen: async () => { fullscreenElement = el; listeners.fullscreenchange() } }
  globalThis.document = { get fullscreenElement() { return fullscreenElement }, addEventListener: (t, f) => { listeners[t] = f },
    exitFullscreen: async () => { fullscreenElement = null; listeners.fullscreenchange() } }
  const vm = { $el: el, presenting: false, navigationCurrentItem: null, $refs: { toolbar: { controlSlideshow: op => { if (op === 'end') ended++ } } } }
  vm.onSlideshow = onSlideshow.bind(vm)
  vm.onSlideshow({ phase: 'starting' }); await Promise.resolve()
  assert.equal(fullscreenElement, el); assert.equal(vm.presenting, true)
  vm.onSlideshow({ phase: 'running', slideNumber: 2, slideCount: 5 })
  assert.deepEqual(vm.navigationCurrentItem, { activeId: 2, itemCount: 5 })
  vm.onSlideshow({ phase: 'ended' }); await Promise.resolve()
  assert.equal(fullscreenElement, null); assert.equal(vm.presenting, false); assert.equal(ended, 0, 'ending the show does not end it twice')
  vm.onSlideshow({ phase: 'starting' }); await Promise.resolve()
  await document.exitFullscreen() // Esc / system gesture
  assert.equal(ended, 1, 'leaving full screen ends the show'); assert.equal(vm.presenting, false)
  delete globalThis.document
})
