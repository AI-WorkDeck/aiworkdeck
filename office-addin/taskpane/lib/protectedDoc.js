// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 受保护的文字文档（dev-board#2918）。hostBridge.executeCommand 让本文档的写命令都从 guardProtected 过。
 *
 * 真 Word 16.0.20625 的表现：
 *   只许批注  改字报 GeneralException，批注写得进；加粗等格式**不报错也不生效**
 *   整份只读  改字同上，批注报 AccessDenied
 *   最终版    读到的是「没有保护」，什么都写不进，报 AccessDenied
 *   可编辑区  受保护的文档可以留几段给人改，那里照常留痕。只有整份文件里看得到标记，body.getOoxml() 不带
 * 所以没有可编辑区的在落笔前就拦；有的、或看不出有没有的，先让 Word 判断，被拒之后再说明白。
 */
import { captureDocumentBytes } from './docSnapshot.js'
import { trackingSupported } from './officeExecutor.js'
import { wpsApp } from './wpsDoc.js'
import { commentInstead, trackingChoice } from './trackingChoice.js'
import { t } from './i18n.js'

const COMMENT_COMMANDS = new Set(['add_comment', 'reply_comment', 'resolve_comment', 'delete_comment'])
/** 写批注替代不了的：不出卡，做不成就直说 */
const NO_CARD = new Set([...COMMENT_COMMANDS, 'accept_revision', 'reject_revision', 'set_document_properties'])
/** 受保护处会悄悄不生效的格式命令：做完要核对正文有没有变 */
const FORMAT_COMMANDS = new Set(['format_text', 'set_paragraph_format', 'apply_style', 'set_numbering', 'format_table', 'apply_standard_format'])

// 只给模型看（英文），窗格显示的是 shown
const HOW = ' Tell the lawyer in plain words; show no error code.'
const ASKING = 'NOT CHANGED: this document is protected and only allows comments here. '
  + 'The task pane is asking the lawyer now whether to write comments. Stop here: call no more tools, do not ask the same '
  + 'question yourself, do not say that this step was done, and end with one short sentence. The lawyer\'s answer arrives as the next message.'
const LEAVE = 'NOT CHANGED: this document is protected and only allows comments here, and the lawyer chose to leave it as it is. '
  + 'Do not write comments; put the proposed wording in your answer.'
const UNPROTECT = ' If the lawyer removes the protection in Word, edits work as usual.'
const COMMENT_NOTES = {
  failed: 'NOT CHANGED: this document is protected and only allows comments here. Put the proposed wording into a comment at the '
    + 'place (office_add_comment); if that fails, write it in your answer. Do not say that this edit was made in the text.' + UNPROTECT,
  done: 'This document is protected and only allows comments here. The proposed wording was put into a comment; this edit was not '
    + 'made in the text. Say so, and do not repeat this edit.' + UNPROTECT
}
const NO_EDIT = 'NOT CHANGED: this document is protected; it allows neither edits nor comments. Do not try again; put the proposed wording in your answer.' + UNPROTECT + HOW
const NOT_HERE = 'NOT CHANGED: this document is protected and this step had no effect. Do not try it again.' + UNPROTECT + HOW
const PARTLY = 'PARTLY CHANGED: this document is protected, and only some of the places could be edited. Read the document to see which '
  + 'ones changed, then do the rest one place at a time. Say that only part was done.' + HOW
const REFUSED = 'NOT DONE: Word refuses changes to this document. It may be protected, read-only, or marked as final. Do not try again; put the proposed wording in your answer.' + HOW

const failure = (error, shownKey) => ({ ok: false, error, shown: t(shownKey) })

async function fromWord(read) {
  try {
    return await Word.run(read)
  } catch (e) {
    return null
  }
}

const KINDS = { AllowOnlyComments: 'comments', AllowOnlyReading: 'reading', AllowOnlyFormFields: 'forms', NoProtection: '', AllowOnlyRevisions: '' }
const EDIT_KINDS = { comments: 'comments', readOnly: 'reading', forms: 'forms' }

/** Word 自己报的保护类型；这个版本没有这个接口、或认不出时回 null */
async function protectionType() {
  try {
    if (!Office.context.requirements.isSetSupported('WordApiDesktop', '1.4')) return null
  } catch (e) {
    return null
  }
  const type = await fromWord(async (context) => {
    context.document.load('protectionType')
    await context.sync()
    return context.document.protectionType
  })
  return KINDS[type] ?? null
}

/** 较旧的 Word 只有文件属性里的一个标记（8 = 强制保护），便宜但可能过时 */
async function flaggedProtected() {
  const security = await fromWord(async (context) => {
    const props = context.document.properties
    props.load('security')
    await context.sync()
    return props.security
  })
  return (security & 8) !== 0
}

/** 从 docx 里取出名字匹配的几个 XML 部件 */
async function readParts(bytes, wanted) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  const text = (from, length) => new TextDecoder().decode(bytes.subarray(from, from + length))
  let end = bytes.length - 22
  while (view.getUint32(end, true) !== 0x06054b50) end--
  const parts = {}
  let at = view.getUint32(end + 16, true)
  for (let left = view.getUint16(end + 10, true); left > 0; left--) {
    const nameLength = view.getUint16(at + 28, true)
    const name = text(at + 46, nameLength)
    if (wanted.test(name)) {
      const size = view.getUint32(at + 20, true)
      const local = view.getUint32(at + 42, true)
      const from = local + 30 + view.getUint16(local + 26, true) + view.getUint16(local + 28, true)
      const data = bytes.subarray(from, from + size)
      parts[name] = view.getUint16(at + 10, true) === 0 ? text(from, size)
        : await new Response(new Blob([data]).stream().pipeThrough(new DecompressionStream('deflate-raw'))).text()
    }
    at += 46 + nameLength + view.getUint16(at + 30, true) + view.getUint16(at + 32, true)
  }
  return parts
}

/** 整份文件里写着的保护类型与有没有可编辑区；取不到文件回 null */
async function protectionInFile() {
  try {
    const { bytes } = await captureDocumentBytes()
    const parts = await readParts(bytes, /^word\/(?:document|header\d*|footer\d*|footnotes|endnotes|settings)\.xml$/)
    const tag = /<w:documentProtection\b[^>]*>/.exec(parts['word/settings.xml'] || '')
    const on = tag && /w:enforcement="(?:1|true|on)"/.test(tag[0])
    const edit = on && /w:edit="(\w+)"/.exec(tag[0])
    return {
      kind: (edit && EDIT_KINDS[edit[1]]) || '',
      regions: Object.values(parts).some((xml) => xml.includes('<w:permStart'))
    }
  } catch (e) {
    return null
  }
}

/**
 * {kind: 'comments'|'reading'|'forms'|'', regions: 有没有可编辑区，null = 看不出}。永不抛。
 * refused：宿主刚拒绝过，标记说没有保护也去文件里核对一次。
 */
async function readProtection(family, refused = false) {
  if (family === 'wps') {
    // 真 WPS 没有验证过：只在开不了修订时用得到，见 guardProtected
    let type = -1
    try { type = wpsApp().ActiveDocument.ProtectionType } catch (e) { /* 读不出就当没有保护 */ }
    return { kind: { 1: 'comments', 3: 'reading' }[type] || '', regions: null }
  }
  const type = await protectionType()
  if (type === '' || (type === null && !refused && !(await flaggedProtected()))) return { kind: '', regions: null }
  const file = await protectionInFile()
  let kind = type ?? (file ? file.kind : '')
  // 批注接口与修订同属 WordApi 1.4：没有它，批注也写不进
  if (kind === 'comments' && !trackingSupported()) kind = 'reading'
  return { kind, regions: file ? file.regions : null }
}

/** 正文此刻的样子，用来看一步做完有没有变化；每次导出都会变的编号去掉。读不出回 null */
function bodySignature() {
  return fromWord(async (context) => {
    const xml = context.document.body.getOoxml()
    await context.sync()
    const body = /<w:body>[\s\S]*<\/w:body>/.exec(xml.value)
    return body && body[0].replace(/ (?:w:rsid\w*|w14:(?:paraId|textId))="[^"]*"/g, '')
  })
}

/** 本文档只许批注：没问过就出卡，问过就照律师选的办 */
function commentsOnly(command, args, run, places) {
  if (NO_CARD.has(command) || args.__forceTracking) return failure(NOT_HERE, 'protectedNotChanged')
  const choice = trackingChoice('commentsOnly')
  if (choice === 'comments') return commentInstead(run, places(), COMMENT_NOTES)
  return choice ? { ok: false, untracked: 'comments', error: LEAVE } : { ok: false, untracked: 'commentsOnly', error: ASKING }
}

/** 执行一条文字文档的写命令；受保护的文档在这里拦下或说明白。places() 是能写成批注的那几处 */
export async function guardProtected({ family, command, args, run, places }) {
  let { kind, regions } = await readProtection(family)
  if (regions === false && command !== 'set_document_properties') {
    if (kind === 'reading') return failure(NO_EDIT, 'protectedNoEdit')
    if (kind === 'comments' && !COMMENT_COMMANDS.has(command)) return commentsOnly(command, args, run, places)
  }
  const watched = family === 'office' && kind !== ''
  const before = watched ? await bodySignature() : null
  const result = await run(command, args)
  const changed = async () => {
    const after = before && await bodySignature()
    return !after || after !== before
  }
  if (result.ok) {
    return before && FORMAT_COMMANDS.has(command) && !(await changed()) ? failure(NOT_HERE, 'protectedNotChanged') : result
  }
  // 受保护的文档开不了修订：问「直接改吗」没有意义，直接改也写不进
  const cannotTrack = result.untracked === 'document' && (kind === 'comments' || kind === 'reading')
  if (!result.refused && !cannotTrack) return result
  if (!kind) ({ kind, regions } = await readProtection(family, true))
  if (before && await changed()) return { ...result, ...failure(PARTLY, 'protectedPartly') }
  if (kind === 'comments') return commentsOnly(command, args, run, places)
  if (kind === 'reading' && !regions) return failure(NO_EDIT, 'protectedNoEdit')
  if (kind) return failure(NOT_HERE, 'protectedNotChanged')
  return result.refused === 'AccessDenied' ? failure(`${REFUSED} (${result.error})`, 'wordRefused') : result
}
