// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 提交转写之前的告知闸（dev-board#2609）：播放器的「生成字幕」不在会议录音面板里，
// 平台档还欠一次告知时就地拉起同一个宿主告知框（asrNoticeDialog.confirmAsrNotice），
// 确认后调用方接着提交转写。
import { getMeetingRecordings, getMeetingAsrNotice } from '@/services/api.js'
import { confirmAsrNotice } from '@/utils/asrNoticeDialog.js'

/**
 * 告知只对平台档有意义（byok 走自己的账号、local 不出本机），与 explorerRecording 同口径。
 * 读不到档位或告知状态时放行：后端提交转写时仍会拦，错误文案原样给用户，不在这里猜。
 * @returns {Promise<boolean>} true = 可以继续提交；false = 用户没有确认告知（或调用方已失效），不得提交
 */
export async function ensureAsrNotice({ projectId, isCurrent = () => true } = {}) {
  let notice = null
  try {
    const data = projectId != null ? await getMeetingRecordings(projectId) : null
    if (!data || data.tier !== 'platform') return true
    notice = await getMeetingAsrNotice()
  } catch (e) {
    return true
  }
  if (!notice || notice.acknowledged) return true
  if (!isCurrent()) return false
  return !!(await confirmAsrNotice({ notice, isCurrent }))
}
