// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

export const CONVERTIBLE_TO_PDF_EXTENSIONS = new Set([
  'doc', 'docx',
  'ppt', 'pptx',
  'xls', 'xlsx',
  'png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp', 'svg',
])

export const MERGEABLE_TO_PDF_EXTENSIONS = new Set([
  ...CONVERTIBLE_TO_PDF_EXTENSIONS,
  'pdf',
])

export function resolveFileExtension(item) {
  if (!item || typeof item !== 'object') return ''
  const rawType = typeof item.fileType === 'string' ? item.fileType.trim().toLowerCase() : ''
  if (rawType) return rawType
  const name = typeof item.name === 'string' ? item.name.trim() : ''
  const dot = name.lastIndexOf('.')
  if (dot > 0 && dot < name.length - 1) {
    return name.slice(dot + 1).trim().toLowerCase()
  }
  return ''
}

export function canConvertItemToPdf(item, viewMode = 'files') {
  if (viewMode === 'recycle' || !item || item.isFolder || item.readOnly) return false
  return CONVERTIBLE_TO_PDF_EXTENSIONS.has(resolveFileExtension(item))
}

export function canMergeItemsToPdf(items, viewMode = 'files') {
  if (viewMode === 'recycle' || !Array.isArray(items) || items.length < 2) return false
  return items.every((item) => item && !item.isFolder && !item.readOnly && MERGEABLE_TO_PDF_EXTENSIONS.has(resolveFileExtension(item)))
}

// dev-board#2608：后端在本机没有可用 LibreOffice 时给转 PDF 的失败信封带 reason（GlobalExceptionHandler）。
// 这种情况下「使用内置引擎」是唯一的路，直接走，不先弹「转 PDF 失败」。
export const LIBREOFFICE_UNAVAILABLE_REASON = 'libreoffice_unavailable'

const OFFICE_EXTENSIONS = ['doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx']

/** 单个 Office 文件转 PDF 失败、且原因是没有 LibreOffice：返回该文件，否则返回 null。合并（多文件）不自动走。 */
export function builtInPdfFallbackTarget(error, items) {
  if (!error || error.reason !== LIBREOFFICE_UNAVAILABLE_REASON) return null
  if (!Array.isArray(items) || items.length !== 1) return null
  return OFFICE_EXTENSIONS.includes(resolveFileExtension(items[0])) ? items[0] : null
}

// A persistent recovery action reuses the normal file-open route; it never replaces an open editor's bytes.
// canRecover=false：宿主没接 file-export-pdf / file-open（文件选择器），只说明失败，不给按钮（dev-board#2784）。
export function pdfConversionRecoveryOptions({ error, items, t, openFile, exportFile, canRecover = true }) {
  const office = canRecover && (items || []).find(item => ['doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx'].includes(resolveFileExtension(item)))
  const guidance = office ? t(items.length > 1 ? 'fileTree.pdfRecoveryMerge' : 'fileTree.pdfRecoveryExport') : ''
  return {
    title: t('fileTree.convertToPdfFailed'),
    content: [(error && error.message) || t('fileTree.convertToPdfFailed'), guidance].filter(Boolean).join('\n\n'),
    showCancel: !!office,
    confirmText: t(office ? (items.length === 1 ? 'fileTree.pdfExportBuiltIn' : 'fileTree.pdfOpenEditor') : 'common.confirm'),
    cancelText: t('common.cancel'),
    success: result => {
      if (result.confirm && office) {
        if (items.length === 1) exportFile(office)
        else openFile(office)
      }
    },
  }
}

// dev-board#1967：转 PDF / 合并 PDF 的成功提示。后端按最终稿视图排版 Word 时回报隐去的
// 未处理修订数（revisionsHidden），提示里写明，免得用户以为修订已被接受或丢了。
export function pdfDoneTitle(res, t, successKey) {
  const created = res && (res.data || res)
  const base = t(successKey, { name: (created && created.name) || 'PDF' })
  const n = Number(res && res.revisionsHidden) || 0
  return n > 0 ? base + ' ' + t('fileTree.pdfFinalViewNote', { n }) : base
}

/**
 * 合并 PDF 的进度「第 n / N 份」（dev-board#2485）。N 是全部份数，已是 PDF 的也算，与结果文件名一致；
 * n 由后端在每开始一份时记下，这里定时读。读不到就停在上一个数。返回停止函数，停止后不再改提示。
 */
export function trackMergeProgress({ total, show, read, interval = 600 }) {
  let current = 1
  let stopped = false
  let timer = null
  const poll = async () => {
    const n = await Promise.resolve().then(read).catch(() => 0)
    if (stopped) return
    if (n > current && n <= total) {
      current = n
      show(current, total)
    }
    timer = setTimeout(poll, interval)
  }
  show(current, total)
  timer = setTimeout(poll, interval)
  return () => { stopped = true; clearTimeout(timer) }
}
