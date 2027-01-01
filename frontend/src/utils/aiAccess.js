// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「不给 AI 看」（dev-board#2801）：文件树右键与脱敏后的那一问共用。先问律师，再改；改完看一眼项目记忆与团队知识库副本。
import { ref } from 'vue'
import { t } from '@/i18n'
import { showDialog } from '@/utils/dialog.js'
import { errorText } from '@/utils/errorToast.js'
import { getAppLanguageRemote, getMemoryFacts, getMemoryFiles, getMemorySpaces, getVaultFileCopies, updateProjectFileAiAccess } from '@/services/api.js'

// 功能开关（后端 files.ai-blocked.enabled，经 GET /api/app/language 的 aiBlockedFiles 下发）：
// 关着时界面上看不到这项功能，也不提它；已有的标记照样挡住 AI，只换中性说法。不知道时按关处理。
const aiBlockedFeature = ref(false)
let aiBlockedFeatureLoad = null
export function aiBlockedFeatureOn() { return aiBlockedFeature.value === true }
export function setAiBlockedFeature(value) { aiBlockedFeature.value = value === true }
export function loadAiBlockedFeature() {
  if (!aiBlockedFeatureLoad) {
    aiBlockedFeatureLoad = Promise.resolve().then(() => getAppLanguageRemote()).then(res => {
      const flag = res?.aiBlockedFiles ?? res?.data?.aiBlockedFiles
      if (flag !== undefined) setAiBlockedFeature(flag)
    }).catch(() => {})
  }
  return aiBlockedFeatureLoad
}
/** 拒绝 AI 时说的那句：开关关着时不提这项功能；还原出来的文件（后端标 aiBlockRestored）说清楚请用脱敏后的那一份。 */
export function aiRefusalKey(file) {
  if (aiBlockedFeatureOn()) return 'fileTree.aiAccessRefusal'
  return file?.aiBlockRestored === true ? 'fileTree.aiAccessRefusalRestored' : 'fileTree.aiAccessRefusalOff'
}

/** 「编号/名字」→ { id, name }；没有脱敏后的那份时为 null。 */
export function redactedCopyOf(notice) {
  if (!aiBlockedFeatureOn()) return null
  const [, id, name] = /^(\d+)\/(.+)$/s.exec((notice && notice.kind === 'ai_blocked' && notice.detail) || '') || []
  return id ? { id, name } : null
}

/**
 * copy 是刚生成的脱敏副本：带着它就是「脱敏后问一次」。原件已经设过的不再问，只把指向换成最新这份。
 * exposedNames 是本次脱敏刚命中的案件名/文件夹名（仅在内存传递，不落盘、不写日志）。
 * 返回是否改动了；律师点了取消或页面已换项目时为 false。
 */
export async function changeAiAccess({ projectId, file, blocked, copy = null, exposedNames = [], isCurrent = () => true, openSettings, openVault }) {
  if (!aiBlockedFeatureOn()) return false
  try {
    const already = blocked && file.aiBlocked === true
    if (!already) {
      const name = file.name
      const matched = Array.isArray(exposedNames) ? exposedNames.filter(Boolean) : []
      const lines = blocked
        ? [copy ? t('fileTree.aiAccessAskCopy', { copy: copy.name }) : '', t('fileTree.aiAccessBlockNote', { name }),
            t('fileTree.aiAccessOfficeNote'), t('fileTree.aiAccessNamesNote'),
            matched.length ? t('fileTree.aiAccessExposedNames', { names: matched.join('、') }) : '',
            t('fileTree.aiAccessSentNote')]
        : [t('fileTree.aiAccessAllowNote', { name })]
      const label = t(blocked ? 'fileTree.aiAccessBlock' : 'fileTree.aiAccessAllow')
      const answer = await showDialog({ title: label, content: lines.filter(Boolean).join('\n'), showCancel: true,
        confirmText: label, cancelText: t(copy ? 'fileTree.aiAccessKeep' : 'fileTree.cancel') })
      if (!isCurrent() || !answer?.confirm) return false
    }
    await updateProjectFileAiAccess(projectId, file.id, blocked, copy ? copy.id : undefined)
    if (!isCurrent() || already) return isCurrent()
    uni.showToast({ title: t(blocked ? 'fileTree.aiAccessBlocked' : 'fileTree.aiAccessAllowed'), icon: 'none' })
    // 不等它：文件树先刷新；记忆与知识库副本顺序询问，避免弹窗重叠
    if (blocked) offerFollowUps(projectId, file.id, isCurrent, openSettings, openVault).catch(() => {})
    return true
  } catch (error) {
    if (isCurrent()) uni.showToast({ title: errorText(error, t('fileTree.aiAccessFailed')), icon: 'none' })
    return false
  }
}

async function offerFollowUps(projectId, fileId, isCurrent, openSettings, openVault) {
  await offerMemoryReview(projectId, isCurrent, openSettings)
  if (!isCurrent()) return
  await offerVaultCopiesReview(fileId, isCurrent, openVault)
}

/** 团队知识库里按来源认得出的副本已经跟着拦住，认不出的提醒律师自己去知识库里核对。 */
async function offerVaultCopiesReview(fileId, isCurrent, openVault) {
  const copies = await getVaultFileCopies(fileId).catch(() => null)
  if (!isCurrent() || !copies) return
  const same = Array.isArray(copies.same) ? copies.same : []
  const maybe = Array.isArray(copies.maybe) ? copies.maybe : []
  if (!same.length && !maybe.length) return
  const listNames = items => items.slice(0, 5).map(n => n?.title || n?.path).filter(Boolean).concat(items.length > 5 ? ['…'] : []).join('\n')
  const lines = [
    same.length ? t('fileTree.aiAccessVaultBlocked', { names: listNames(same) }) : '',
    maybe.length ? t('fileTree.aiAccessVaultMaybe', { names: listNames(maybe) }) : '',
    t('fileTree.aiAccessVaultManualNote'),
  ]
  const answer = await showDialog({ title: t('fileTree.aiAccessVaultTitle'), content: lines.filter(Boolean).join('\n'), showCancel: true,
    confirmText: t('fileTree.aiAccessVaultOpen'), cancelText: t('fileTree.aiAccessMemoryLater') })
  if (answer?.confirm && isCurrent() && typeof openVault === 'function') openVault((maybe[0] || same[0])?.path || '')
}

const guessesAsked = new Set()

/**
 * 在应用外改名又改了内容的文件认不准，后端先按「可能是刚才那份」设上；这里告诉律师一次，一个按钮就能改回。
 * 直接关掉对话框时标记留着。返回是否有改动，要不要刷新文件树由调用方定。
 */
export async function askGuessedFiles({ projectId, files, isCurrent = () => true }) {
  if (!aiBlockedFeatureOn()) return false
  const key = file => `${projectId}/${file.id}`
  const guessed = files.filter(file => file.aiBlocked && file.aiBlockGuessed && !guessesAsked.has(key(file)))
  if (!guessed.length) return false
  guessed.forEach(file => guessesAsked.add(key(file)))
  const names = guessed.slice(0, 5).map(file => file.name).concat(guessed.length > 5 ? ['…'] : []).join('\n')
  const answer = await showDialog({ title: t('fileTree.aiAccessBlock'), content: t('fileTree.aiAccessGuessNote', { names }), showCancel: false,
    confirmText: t('fileTree.aiAccessBlock'), secondaryText: t('fileTree.aiAccessAllow') })
  if (!isCurrent() || !(answer?.confirm || answer?.secondary)) return false
  try {
    for (const file of guessed) await updateProjectFileAiAccess(projectId, file.id, !!answer.confirm)
    if (answer.secondary && isCurrent()) uni.showToast({ title: t('fileTree.aiAccessAllowed'), icon: 'none' })
  } catch (error) {
    if (isCurrent()) uni.showToast({ title: errorText(error, t('fileTree.aiAccessFailed')), icon: 'none' })
  }
  return isCurrent()
}

/** 项目记忆不随这个设置清掉：里面有内容时提示一次，由律师自己看、自己清。读不到时也要说，标记照样有效。 */
async function offerMemoryReview(projectId, isCurrent, openSettings) {
  for (let retried = false; ; retried = true) {
    const written = await memoryWritten(projectId).catch(() => null)
    if (!isCurrent()) return
    if (written === false) {
      if (retried) uni.showToast({ title: t('fileTree.aiAccessMemoryEmpty'), icon: 'none' })
      return
    }
    const lines = [written === null ? t('fileTree.aiAccessMemoryUnread') : '', t('fileTree.aiAccessMemoryNote')]
    const answer = await showDialog({ title: t('fileTree.aiAccessMemoryTitle'), content: lines.filter(Boolean).join('\n'), showCancel: true,
      confirmText: t(written ? 'fileTree.aiAccessMemoryOpen' : 'common.retry'), cancelText: t('fileTree.aiAccessMemoryLater') })
    if (!answer?.confirm || !isCurrent()) return
    if (written) return openSettings({ nav: 'memory', service: 'project' })
  }
}

async function memoryWritten(projectId) {
  const space = (await getMemorySpaces(projectId) || []).find(item => item.scope === 'project' && item.available)
  if (!space) return false
  const [facts, files] = await Promise.all([getMemoryFacts(space.id), getMemoryFiles(space.id)])
  // remember.md 由系统自动建，第 1 版是空模板
  return !!facts?.content || (files || []).some(item => item.path !== 'remember.md' || item.revision > 1)
}
