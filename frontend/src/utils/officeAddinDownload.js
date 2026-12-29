// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { ADDIN_FILE, cloudBackend } from '../config/brand.js'

/**
 * Office 插件安装包的下载地址（dev-board#1904）。
 *
 * 安装包放在两站各自的插件云后端，稳定名是指向带版本号文件的软链
 *（见 .claude/agents/office-addin.md「独立安装器」）。站点 id 取自 GET /api/site 的 current
 *（utils/siteLinks.js），未知时与 siteLinks 的兜底一致回落默认站点。Office 桌面版只有 mac 与 Windows，
 * 非 Windows 一律给 mac 安装包。
 */

export function officeAddinDownloadUrl(siteId, platform) {
  const ext = platform === 'win32' ? 'exe' : 'dmg'
  return `${cloudBackend(siteId)}/office-addin/dl/${ADDIN_FILE}.${ext}`
}
