// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { personalName } from './editorAuthor.js'

// 版本作者标签（dev-board#2054）：打码手机号/邮箱不当名字显示；本人的版本标「（你）」、
// 无名时叫「用户」，绝不落到「同事」。与 CommitHistoryTab.authorText 同一条规则。
// e 是带 self 的版本行（/timeline、/drafts/{id}/timeline、/history 都给 self）。
export function versionAuthorLabel(e, t) {
  const self = !!(e && e.self)
  const name = personalName(e && e.authorName) || t(self ? 'account.defaultUserName' : 'version.unnamedColleague')
  return self ? t('version.authorYou', { name }) : name
}
