// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// EvidenceLink 拖放建链的纯函数层：不碰 api.js / uni / this，exec 与 api 都由调用方注入。
// 相对路径 import（不用 @/ 别名）是为了 node --test 能直接加载（tests/evidence/evidenceLinkActions.test.mjs）。
import { ulid } from '../../utils/ulid.js'
import { parseFileLinkUrl, buildFileLinkUrl } from '../../utils/evidenceLocator.js'

function isNotFound(e) {
  if (!e) return false
  if (e.status === 404 || e.statusCode === 404) return true
  return /not[ _-]?found|不存在/i.test(String(e.message || ''))
}

// 拖放建链：targets 为一条 {fileId, supports, method}（method 来自常用标签首项），createdByKind=human。
// 返回值在 createEvidenceLinkForSelection 之上多一个 targetId（该 fileId 下刚追加的那条）。
// insertText：没有选区时在光标处（客体已把光标挪到松手处）插入这段可见锚点文字并建链；不给则保持 no_selection。
export async function createEvidenceLinkForDrop({ exec, api, projectId, docFileId, file, internalBase, method = 'written_review', insertText = '' }) {
  const target = { fileId: Number(file.id), relation: 'supports', method }
  const res = await createEvidenceLinkForSelection({ exec, api, projectId, docFileId, internalBase, targets: [target], createdByKind: 'human', insertText })
  if (!res.ok) return res
  const targets = (res.view && Array.isArray(res.view.targets)) ? res.view.targets : []
  // 同一文件可能已挂过：取该 fileId 下 id 最大的那条（刚追加的）
  const mine = targets.filter((x) => Number(x.fileId) === Number(file.id))
  const tgt = mine.length ? mine.reduce((a, b) => (Number(b.id) > Number(a.id) ? b : a)) : null
  return { ...res, targetId: tgt ? tgt.id : null, method: tgt && 'method' in tgt ? tgt.method : method }
}

// 在当前选区上建链的唯一流程（拖放与 Web 插件 SDK evidence.link 共用，别再维护第二份）。
// 返回 { ok, reason?, message?, linkKey?, view?, created?, recovered?, selText? }。
// - 无选区 → no_selection；bookmark/hyperlink 失败不调 api
// - 无选区但给了 insertText（拖放，dev-board#1887）→ insert_link_with_bookmark 在光标处插入该文字，
//   书签名 = 新 linkKey、同时挂超链接，再照常 get_bookmark_context → createEvidenceLink
// - 选区已带 filelink?k= → 复用 linkKey 只 addEvidenceTargets；若后端说该 link 不存在（此前建链时
//   书签+超链接已写入、入库却失败留下的死锚点），回退 createEvidenceLink 带既有 linkKey（书签已在，不再
//   bookmark_selection），recovered:true
// - 否则 EVID_<ulid> → bookmark_selection → set_selection_hyperlink（书签是锚点、超链接只是跳转用，
//   两者必须成对，否则文档里点不到、再拖一次也走不进复用分支）→ get_bookmark_context → createEvidenceLink
export async function createEvidenceLinkForSelection({ exec, api, projectId, docFileId, internalBase, targets, createdByKind = 'human', insertText = '' }) {
  let cur = null
  try { cur = await exec('get_selection_hyperlink', {}) } catch (e) { cur = null }
  const expectedText = cur && cur.success ? String(cur.text || '') : ''
  let selText = expectedText.trim()
  const anchor = String(insertText || '').trim()
  if (!selText && !anchor) return { ok: false, reason: 'no_selection' }

  let linkKey = ''
  const parsed = selText ? parseFileLinkUrl(cur.url || '') : null
  if (parsed && parsed.linkKey) linkKey = parsed.linkKey

  let created = false
  if (!selText) {
    linkKey = 'EVID_' + ulid()
    const url = buildFileLinkUrl(internalBase, linkKey, projectId)
    const r = await exec('insert_link_with_bookmark', { text: anchor, bookmarkName: linkKey, url })
    if (!r || !r.success) return { ok: false, reason: 'hyperlink_failed', message: (r && (r.error || r.message)) || '' }
    // 原语遇重名会加 _n 后缀；书签名必须恰等于 linkKey（新 ULID 不会撞，防御一下）
    if (r.bookmarkName !== linkKey) return { ok: false, reason: 'bookmark_failed', message: 'bookmark renamed: ' + r.bookmarkName }
    selText = anchor
    created = true
  } else if (!linkKey) {
    linkKey = 'EVID_' + ulid()
    // 核验最初选区的完整原文；显示摘要的 trim 不能改变写入前提。
    // 两次 RPC 仍非原子：后一步拒绝时，前一步书签可能已经存在。
    const bm = await exec('bookmark_selection', { name: linkKey, expectedText })
    if (!bm || !bm.success) return { ok: false, reason: 'bookmark_failed', message: (bm && (bm.error || bm.message)) || '' }
    const url = buildFileLinkUrl(internalBase, linkKey, projectId)
    const r = await exec('set_selection_hyperlink', { url, expectedText })
    if (!r || !r.success) return { ok: false, reason: 'hyperlink_failed', message: (r && (r.error || r.message)) || '' }
    created = true
  }

  let ctx = null
  try { ctx = await exec('get_bookmark_context', { name: linkKey }) } catch (e) { ctx = null }
  const createBody = {
    docFileId, linkKey, anchorText: selText,
    sectionPath: (ctx && ctx.sectionPath) || '', sectionTitle: (ctx && ctx.sectionTitle) || '',
    createdByKind, targets,
  }
  let view
  let recovered = false
  if (created) {
    view = await api.createEvidenceLink(projectId, createBody)
  } else {
    try {
      view = await api.addEvidenceTargets(projectId, linkKey, targets)
    } catch (e) {
      if (!isNotFound(e)) throw e
      view = await api.createEvidenceLink(projectId, createBody)
      recovered = true
    }
  }
  return { ok: true, linkKey, view, created, recovered, selText }
}

// 点击链接后的 target 挑选：t 命中 → 那条；单 target → 它；多条 → null（交给弹窗）。
export function pickEvidenceTarget(view, targetId) {
  const targets = (view && Array.isArray(view.targets)) ? view.targets : []
  if (targetId != null) {
    const hit = targets.find((x) => Number(x.id) === Number(targetId))
    if (hit) return hit
  }
  if (targets.length === 1) return targets[0]
  return null
}

// 回执小条默认贴编辑器底部；刚建链的文字（建链后光标收在链接末尾）落在画布下部时，
// 小条会压住它的下一行（教程反馈 77）——这时改贴顶部。get_cursor_rect 的 nativeCaret
// 是引擎窗口物理像素，与 frameHeight 同一单位；读不到就维持底部。
export function evidenceBarPlacement(rect) {
  const caret = rect && rect.success !== false ? rect.nativeCaret : null
  if (!caret || !(caret.frameHeight > 0) || !Number.isFinite(caret.y)) return 'bottom'
  const bottom = caret.y + (Number(caret.height) || 0)
  return bottom / caret.frameHeight > 0.6 ? 'top' : 'bottom'
}
