// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 接手 / 指定负责人没成时，服务器给的原因（dev-board#2715）。
// 网页直连是 HTTP 状态 + data.errorKind；桌面经本机后端转来，原因在 kind。

/** 案件库上没有负责人，或归属还在核对：两种都不收稿。老案件库不给 ownerState，照旧。 */
export function withoutOwner(cloud) {
  return !!cloud.ownerState && cloud.ownerState !== 'ACTIVE'
}

/**
 * 没有负责人的案卷，协作状态怎么说：顶栏、版本面板、协作弹窗三处同源，次序也一样
 * （连不上、还有同事的稿没取时先说那个）。案件库这时不收稿，改动留在本机。
 */
export function ownerlessText(t, cloud, hasChanges) {
  if (cloud.ownerState === 'UNVERIFIED') return t(hasChanges ? 'projectHandover.checkingUnsynced' : 'projectHandover.checking')
  if (!hasChanges) return t('projectHandover.needsOwner')
  return cloud.canClaim ? t('projectHandover.unsynced') + ' · ' + t('projectHandover.unsyncedClaim') : t('projectHandover.unsynced')
}

/** 手上那一版已经作废，重试没有意义，只能重新读 */
const STALE = ['owner_changed', 'not_eligible', 'firm_assignment_required', 'ownership_unverified', 'invitation_ended']
const KNOWN = [...STALE, 'directory_unavailable', 'not_confirmed']

/** reason 为空 = 不是接手规则拒的（断网、超时……），由调用方按通用错误说 */
export function handoverFailure(error) {
  const kind = (error && (error.kind || (error.data && error.data.errorKind))) || ''
  return { reason: KNOWN.includes(kind) ? error.message : '', stale: STALE.includes(kind) }
}
