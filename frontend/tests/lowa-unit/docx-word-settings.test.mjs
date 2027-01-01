// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Layout settings the engine does not write are put back on save (dev-board#2775). The saved side of each case is
// written the way the engine writes it.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const TYPES = '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>'
const settingsOf = (children, prefix = 'w', ns = W) => `<?xml version="1.0" encoding="UTF-8"?><${prefix}:settings xmlns:${prefix}="${ns}" xmlns:m="urn:m">${children}</${prefix}:settings>`
async function docx(settings) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', TYPES)
  zip.file('word/document.xml', `<w:document xmlns:w="${W}"><w:body><w:p><w:r><w:t>text</w:t></w:r></w:p></w:body></w:document>`)
  if (settings != null) zip.file('word/settings.xml', settings)
  return zip.generateAsync({ type: 'uint8array' })
}
const mode = '<w:compatSetting w:name="compatibilityMode" w:uri="http://schemas.microsoft.com/office/word" w:val="15"/>'
const ENGINE = `<w:zoom w:percent="100"/><w:defaultTabStop w:val="420"/><w:compat><w:doNotExpandShiftReturn/>${mode}</w:compat><w:themeFontLang w:val="en-US"/>`
const WPS = `<w:zoom w:percent="100"/><w:defaultTabStop w:val="420"/><w:noPunctuationKerning w:val="1"/><w:characterSpacingControl w:val="compressPunctuation"/><w:noLineBreaksAfter w:lang="zh-CN" w:val="$([{"/><w:noLineBreaksBefore w:lang="zh-CN" w:val="!),.:;"/><w:compat><w:spaceForUL/><w:balanceSingleByteDoubleByteWidth/><w:ulTrailSpace w:val="0"/><w:doNotExpandShiftReturn/><w:adjustLineHeightInTable/><w:useFELayout/>${mode}</w:compat>`

/** The real relay on an engine that answers each command from `answers`. */
function editor(...answers) {
  let receive
  return createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId }) => { const result = answers.shift(); queueMicrotask(() => receive({ __lo, type: 'result', reqId, result })) },
  })
}
const OK = { success: true }
const exported = async settings => { const bytes = await docx(settings); return { success: true, bytes, size: bytes.length } }
const inside = async bytes => (await (await JSZip.loadAsync(bytes)).file('word/settings.xml')?.async('string'))?.replace(/^[\s\S]*?settings [^>]*>|<\/\w+:settings>$/g, '')
async function saved(opened, engine = settingsOf(ENGINE)) {
  const relay = editor(OK, await exported(engine))
  await relay.executeCommand('load_document', { name: 'a.docx', bytes: await docx(opened) })
  const result = await relay.executeCommand('export_document', { name: 'a.docx' })
  assert.equal(result.success, true)
  assert.equal(result.size, result.bytes.length)
  return inside(result.bytes)
}
const FULL = `<w:zoom w:percent="100"/><w:defaultTabStop w:val="420"/><w:noPunctuationKerning w:val="1"/><w:characterSpacingControl w:val="compressPunctuation"/><w:noLineBreaksAfter w:lang="zh-CN" w:val="$([{"/><w:noLineBreaksBefore w:lang="zh-CN" w:val="!),.:;"/><w:compat><w:spaceForUL/><w:balanceSingleByteDoubleByteWidth/><w:ulTrailSpace w:val="0"/><w:doNotExpandShiftReturn/><w:adjustLineHeightInTable/><w:useFELayout/>${mode}</w:compat><w:themeFontLang w:val="en-US"/>`

test('what the engine leaves out comes back as written, in the order Word wants', async () => {
  assert.equal(await saved(settingsOf(WPS)), FULL)
})
test('a second save keeps them, and so does a save after opening the saved file', async () => {
  const relay = editor(OK, await exported(settingsOf(ENGINE)), await exported(settingsOf(ENGINE)), OK, await exported(settingsOf(ENGINE)))
  await relay.executeCommand('load_document', { bytes: await docx(settingsOf(WPS)) })
  const first = await relay.executeCommand('export_document'), second = await relay.executeCommand('export_document')
  assert.equal(await inside(second.bytes), FULL)
  await relay.executeCommand('load_document', { bytes: first.bytes })
  assert.equal(await inside((await relay.executeCommand('export_document')).bytes), FULL)
})
test('nothing is added that the opened file did not have, and a value the engine wrote stays', async () => {
  assert.equal(await saved(settingsOf(`<w:compat>${mode}</w:compat>`)), ENGINE)
  const engine = ENGINE.replace('<w:compat>', '<w:characterSpacingControl w:val="doNotCompress"/><w:compat>')
  assert.equal(await saved(settingsOf('<w:characterSpacingControl w:val="compressPunctuation"/><w:compat><w:doNotExpandShiftReturn w:val="0"/></w:compat>'), settingsOf(engine)), engine)
})
test('tracked changes, mail merge and other settings are not touched', async () => {
  assert.equal(await saved(settingsOf('<w:mailMerge><w:query w:val="x"/></w:mailMerge><w:trackRevisions/><w:drawingGridVerticalSpacing w:val="156"/><w:rsids/>')), ENGINE)
})
test('the switch that splits a paragraph at its page break does not come back: the engine has split them', async () => {
  const opened = own => settingsOf(`<w:compat><w:useFELayout/>${own}</w:compat>`), engine = settingsOf('<w:zoom/>')
  for (const own of ['<w:splitPgBreakAndParaMark/>', '<w:splitPgBreakAndParaMark w:val="1"/>', '<w:splitPgBreakAndParaMark w:val="0"/>']) assert.equal(await saved(opened(own), engine), '<w:zoom/><w:compat><w:useFELayout/></w:compat>')
  assert.equal(await saved(settingsOf('<w:compat><w:splitPgBreakAndParaMark/></w:compat>'), engine), '<w:zoom/>')
})
test('a saved file without w:compat, or with an empty one, gets one', async () => {
  const opened = settingsOf('<w:compat><w:useFELayout/><w:spaceForUL/></w:compat>'), compat = '<w:compat><w:spaceForUL/><w:useFELayout/></w:compat>'
  assert.equal(await saved(opened, settingsOf('<w:zoom/><m:mathPr/>')), `<w:zoom/>${compat}<m:mathPr/>`)
  assert.equal(await saved(opened, settingsOf('<w:zoom/><w:compat/><w:rsids/>')), `<w:zoom/>${compat}<w:rsids/>`)
  assert.equal(await saved(opened, settingsOf('<w:zoom/>')), `<w:zoom/>${compat}`)
  const spacing = '<w:characterSpacingControl w:val="compressPunctuation"/>', layout = '<w:compat><w:useFELayout/></w:compat>'
  assert.equal(await saved(settingsOf(spacing + layout), settingsOf('<w:zoom/><w:compat/><w:rsids/>')), `<w:zoom/>${spacing}${layout}<w:rsids/>`)
})
test('another prefix, the strict namespace and a start tag with its end tag are read', async () => {
  const opened = settingsOf('<x:characterSpacingControl x:val="compressPunctuation"></x:characterSpacingControl><x:compat><x:useFELayout x:val="0"/></x:compat>', 'x', 'http://purl.oclc.org/ooxml/wordprocessingml/main')
  assert.equal(await saved(opened, settingsOf('<w:zoom/>')), '<w:zoom/><w:characterSpacingControl w:val="compressPunctuation"/><w:compat><w:useFELayout w:val="0"/></w:compat>')
})
test('settings that cannot be read, or hold more than their own attributes, leave the save as it was', async () => {
  for (const opened of [null, '', 'broken <', settingsOf(WPS + '<!-- -->'), settingsOf(WPS + '<w:x y>'), settingsOf('<w:compat><w:useFELayout/>'), settingsOf(WPS, 'w', 'urn:other'), settingsOf('<w:compat><w:useFELayout m:x="1"/><w:spaceForUL><m:y/></w:spaceForUL></w:compat>')]) {
    assert.equal(await saved(opened), ENGINE, String(opened))
  }
})
test('they belong to the document that is open', async () => {
  const wps = { bytes: await docx(settingsOf(WPS)) }, plain = { bytes: await docx(settingsOf(ENGINE)) }, engine = await exported(settingsOf(ENGINE))
  const after = async (steps, answers) => {
    const relay = editor(...answers, engine)
    for (const [action, params] of steps) await relay.executeCommand(action, params)
    return inside((await relay.executeCommand('export_document')).bytes)
  }
  const failed = { success: false, message: 'no' }
  assert.equal(await after([['load_document', wps], ['load_document', plain]], [OK, OK]), ENGINE)
  assert.equal(await after([['load_document', wps], ['load_document', { blank: true }]], [OK, OK]), ENGINE)
  assert.equal(await after([['load_document', wps], ['load_document', plain]], [OK, failed]), FULL)
  assert.equal(await after([['load_document', wps], ['compare_document', { baseBytes: plain.bytes }]], [OK, OK]), FULL)
})
test('a change of who signs the revisions, before, during or after the opening, keeps them', async () => {
  const author = { authorName: '李四' }, wps = { bytes: await docx(settingsOf(WPS)) }, engine = await exported(settingsOf(ENGINE))
  for (const steps of [[wps, author], [author, wps], [wps, author, author]]) {
    for (const together of [false, true]) {
      const relay = editor(...steps.map(() => OK), engine, engine), sent = []
      for (const params of steps) { sent.push(relay.executeCommand('load_document', params)); if (!together) await sent.at(-1) }
      await Promise.all(sent)
      for (let save = 0; save < 2; save++) assert.equal(await inside((await relay.executeCommand('export_document')).bytes), FULL)
    }
  }
  const relay = editor(OK, OK, engine)
  await relay.executeCommand('load_document', wps)
  await relay.executeCommand('load_document', { ...author, bytes: new Uint8Array(0) })
  assert.equal(await inside((await relay.executeCommand('export_document')).bytes), ENGINE, 'an empty file is another document')
})
test('the copy of a refused save has them too', async () => {
  const { withWordSettings } = await import('../../src/utils/docxWordSettings.js')
  const answers = [OK, { success: false, code: 'X', copy: await docx(settingsOf(ENGINE)) }]
  const relay = withWordSettings({ executeCommand: async () => answers.shift(), dispose() {} })
  await relay.executeCommand('load_document', { bytes: await docx(settingsOf(WPS)) })
  const result = await relay.executeCommand('export_document')
  assert.equal(result.success, false)
  assert.equal(await inside(result.copy), FULL)
})
