// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 手填的下一步「完成 / 撤销」的多步写入（dev-board#2641）。写接口全部由调用方注入。
//
// 底线：任何一步失败都不丢原文，不抹掉别人刚写的内容，也不留下一条重复的任务。
import { isRefusal } from '../../pages/project-overview/overviewAudience.js'
import { isDone } from '../calendar/taskUtils.js'
import { nextStepDraft } from './overviewNext.js'

/** 尽力做一件善后的事：没问到就再试一次（后端明确拒绝的不再试），还不行只记日志（用户该看到的结果不受影响）。 */
async function settle(what, run) {
  for (let i = 0; i < 2; i++) {
    try {
      await run()
      return true
    } catch (e) {
      console.warn('[nextStep] ' + what, e)
      if (isRefusal(e)) return false
    }
  }
  return false
}

/** '' = 这一项在、值为空；null = 回来的档案里根本没有这一项，按无权看处理，什么都不写 */
export function nextStepIn(fields) {
  const field = (fields || []).find((f) => f && f.fieldKey === 'nextStep')
  return field ? String(field.fieldValue || '') : null
}
const textOf = (fields) => {
  const text = nextStepIn(fields)
  return text === null ? null : text.trim()
}

/** 是不是这次点击建出来的那条：点之前没有它、还没完成、标题与日期相同，来源（接口里叫 source）有的话也要对得上。 */
export function isDraftTwin(task, draft, knownIds) {
  return !!task && !isDone(task) && !knownIds.has(String(task.id))
    && task.title === draft.title && task.dueDate === draft.dueDate
    && (task.source == null || task.source === draft.origin)
}

/** 建任务。失败可能只是回包丢了、服务端已经落库：重拉一次，把那条孤儿删掉再报失败。 */
async function createOrClean(draft, knownIds, deps) {
  try {
    return await deps.createTask(draft)
  } catch (e) {
    await settle('remove a task whose reply was lost', async () => {
      for (const task of (await deps.reloadTasks()).filter((t) => isDraftTwin(t, draft, knownIds))) await deps.deleteTask(task.id)
    })
    throw e
  }
}

/**
 * 完成。返回 { taskId, changed, denied }；失败抛出，且已回到点之前的样子。
 * 后端对客户把「下一步」当作没填返回，与别人真的清空了长得一样：调用方要先确认我还是律师再来。
 *   recordTask=true：建任务 → 标完成 → 清空字段，顺序固定，左栏动态里留下一条「完成了」；
 *   recordTask=false（案卷里有客户，或还不知道有没有）：只清空字段——任务客户看得见，
 *   而下一步是律师写给自己的，不能借这一下漏出去。
 * 清空之前先重读：已经不是点的那句话了就中止（changed=true），别人写的一个字不动，刚建的任务删掉。
 * knownIds：点之前已有的任务 id（字符串 Set）。
 * deps: { createTask, updateTask, deleteTask, reloadTasks(), saveNextStep(text), rereadProfile() }
 */
export async function completeNextStep({ projectId, text, now, recordTask, knownIds = new Set() }, deps) {
  const task = recordTask ? await createOrClean(nextStepDraft(projectId, text, now), knownIds, deps) : null
  const dropTask = async (why) => { if (task) await settle(why, () => deps.deleteTask(task.id)) }
  let clearing = false
  try {
    if (task) await deps.updateTask(task.id, { status: 'DONE' })
    const current = textOf(await deps.rereadProfile())
    if (current !== text.trim()) {
      await dropTask('remove the task: the text had changed')
      return { taskId: null, changed: true, denied: current === null }
    }
    clearing = true
    await deps.saveNextStep('')
  } catch (e) {
    await dropTask('remove the task after a failed completion')
    // 清空那一步可能是「服务端做完了、回包丢了」：重读一次，真空了就把原文写回去。后端明确拒绝的没有这回事
    if (clearing && !isRefusal(e)) {
      await settle('restore the text after a failed clear', async () => {
        if (textOf(await deps.rereadProfile()) === '') await deps.saveNextStep(text)
      })
    }
    throw e
  }
  return { taskId: task ? task.id : null, changed: false, denied: false }
}

/**
 * 撤销完成。先重读档案：字段现在是空的才写回原文，并删掉记下的那条任务（如果有）；
 * 已经被改成别的内容就什么都不动，返回 'changed'；档案里没有这一项返回 'denied'。同样要先确认身份再来。
 */
export async function undoNextStep(done, deps) {
  try {
    return await undoOnce(done, deps)
  } catch (e) {
    if (isRefusal(e)) throw e
    return undoOnce(done, deps) // 可能写回去了、只是回包丢了：再走一遍，已经是原文就不再写
  }
}

async function undoOnce({ taskId, text }, deps) {
  const current = textOf(await deps.rereadProfile())
  if (current === null) return 'denied'
  if (current && current !== text.trim()) return 'changed'
  if (!current) await deps.saveNextStep(text)
  if (taskId != null) await settle('remove the task after undo', () => deps.deleteTask(taskId))
  return 'undone'
}
