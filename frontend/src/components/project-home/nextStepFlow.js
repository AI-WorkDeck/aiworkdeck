// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 手填的下一步「完成 / 撤销」的多步写入（dev-board#2641）。零依赖，写接口全部由调用方注入。
//
// 底线：任何一步失败都不丢原文，也不留下一条重复的任务。
import { nextStepDraft } from './overviewNext.js'

/** 尽力做一件善后的事：失败再试一次，还不行只记日志（用户该看到的结果不受影响）。 */
async function settle(what, run) {
  for (let i = 0; i < 2; i++) {
    try {
      await run()
      return true
    } catch (e) {
      console.warn('[nextStep] ' + what, e)
    }
  }
  return false
}

const textOf = (fields) => {
  const field = (fields || []).find((f) => f && f.fieldKey === 'nextStep')
  return String((field && field.fieldValue) || '').trim()
}

/**
 * 完成。返回新任务的 id；没有记成任务时返回 null。失败抛出，且已回到点之前的样子。
 *   recordTask=true：建任务 → 标完成 → 清空字段，顺序固定，左栏动态里留下一条「完成了」；
 *   recordTask=false（案卷里有客户，或还不知道有没有）：只清空字段——任务客户看得见，
 *   而下一步是律师写给自己的，不能借这一下漏出去。
 * deps: { createTask, updateTask, deleteTask, saveNextStep(text), rereadProfile() }
 */
export async function completeNextStep({ projectId, text, now, recordTask }, deps) {
  const task = recordTask ? await deps.createTask(nextStepDraft(projectId, text, now)) : null
  let clearing = false
  try {
    if (task) await deps.updateTask(task.id, { status: 'DONE' })
    clearing = true
    await deps.saveNextStep('')
  } catch (e) {
    if (task) await settle('remove the task after a failed completion', () => deps.deleteTask(task.id))
    // 清空那一步可能是「服务端做完了、回包丢了」：重读一次，真空了就把原文写回去
    if (clearing) {
      await settle('restore the text after a failed clear', async () => {
        if (!textOf(await deps.rereadProfile())) await deps.saveNextStep(text)
      })
    }
    throw e
  }
  return task ? task.id : null
}

/**
 * 撤销完成。先重读档案：字段现在是空的才写回原文，并删掉记下的那条任务（如果有）；
 * 已经被改成别的内容就什么都不动，返回 'changed'。
 */
export async function undoNextStep({ taskId, text }, deps) {
  const current = textOf(await deps.rereadProfile())
  if (current && current !== text.trim()) return 'changed'
  if (!current) await deps.saveNextStep(text)
  if (taskId != null) await settle('remove the task after undo', () => deps.deleteTask(taskId))
  return 'undone'
}
