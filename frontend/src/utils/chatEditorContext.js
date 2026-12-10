// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 对话上下文从 LOWA 编辑器读选区与正文（工作台 buildSingleFileContext）。
// 必须带 __agent：worker 据此按「最终文本」语义执行读命令（runAgentCommandInMarginView），
// 与 AI 工具的 doc_* 读同一条路。不带时读的是默认的内联「全部修订」视图，
// 修订删除的字混在正文里，模型会把已删条款当作现行条款引用（dev-board#2127）。
// 稿子里没有修订时 worker 直接读，不切视图，没有额外开销。
export const CHAT_CONTEXT_READ = Object.freeze({ __agent: true })

/** @param {(action: string, params: object) => Promise<any>} execute */
export async function readEditorChatContext(execute) {
  let selectionText = ''
  let documentText = ''
  try {
    const sel = await execute('get_selection', { ...CHAT_CONTEXT_READ })
    selectionText = (sel && sel.text) || ''
  } catch (e) {}
  try {
    const doc = await execute('get_document_text', { ...CHAT_CONTEXT_READ })
    documentText = doc && Array.isArray(doc.paragraphs)
      ? doc.paragraphs.map(p => (p && (p.text !== undefined ? p.text : p)) || '').join('\n')
      : (doc && doc.text) || ''
  } catch (e) {}
  return { selectionText, documentText }
}
