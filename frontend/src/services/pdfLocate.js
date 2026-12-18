// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// PDF 引文定位（dev-board#2506）：GET /api/projects/{pid}/files/{fid}/pdf-locate。
// 后端 ProjectFilePdfLocateController 在文字层里找引文，回 {found, page, rects:[{page,x,y,w,h}], rotated}，
// 坐标 0..1、左上原点。没找到是 found:false（不是错误）；鉴权、格式不对等由 api.request reject。
import api from '@/services/api.js'

export async function locatePdfQuote(projectId, fileId, { quote, page, occurrence } = {}) {
  const params = { quote: String(quote || '').slice(0, 500) }
  if (Number(page) >= 1) params.page = Math.floor(Number(page))
  if (Number(occurrence) >= 1) params.occurrence = Math.floor(Number(occurrence))
  const res = await api.request({
    url: `/api/projects/${encodeURIComponent(projectId)}/files/${encodeURIComponent(fileId)}/pdf-locate`,
    method: 'GET',
    params,
  })
  return (res && res.data) || { found: false, page: null, rects: [], rotated: false }
}
