// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3178: the engine stopped, words may be missing, and the notice was not on screen in front of the user yet
// (still opening again, behind another tab). Whoever takes such an editor away says it first, once.

const line = (editor, text, several) => (several ? editor.file.name + ' — ' : '') + text

/** One question for all of them. ask: false only tells, when nothing more is lost by going on. True = go on. */
export async function tellLoss(editors, t, { ask = true } = {}) {
  const list = editors.map(editor => ({ editor, text: editor.untoldLoss?.() })).filter(({ text }) => text)
  if (!list.length) return true
  const several = list.length > 1
  const goOn = await new Promise(resolve => uni.showModal({
    title: several ? t('projects.unsaved.docsTitle') : list[0].editor.file.name,
    content: list.map(({ editor, text }) => line(editor, text, several)).join('\n'),
    confirmText: t(ask ? 'common.close' : 'common.confirm'),
    ...(ask ? { cancelText: t('editor.keepEditing') } : { showCancel: false }),
    success: res => { for (const { editor } of list) editor.lossTold?.(); resolve(!!res?.confirm) },
    fail: () => resolve(false),
  }))
  return goOn || !ask
}

/** Quitting: what could not be saved, and what may be missing already. The second is not called "not saved yet". */
export function quitQuestion(editors, t) {
  const pending = editors.filter(editor => !editor.untoldLoss?.() || editor.dirty || editor.saving)
  const several = editors.length > 1 || !pending.length
  const details = editors.map(editor => {
    const text = editor.untoldLoss?.() || editor.unsavedCloseDetail?.()
    return text && line(editor, text, several)
  })
  const names = [...new Set(pending.map(editor => editor.file.name))].join(t('projects.unsaved.listSep'))
  return [names && t('projects.unsaved.leaveBody', { fields: names }), ...details].filter(Boolean).join('\n')
}
