// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// First tasks on the Welcome tab: three things a new user can do at once, with sample files.
// Shown until the person has a project of their own, has started work of their own, has tried all
// three, or closes the block. Kept on this machine only; nothing is reported anywhere.

export const FIRST_TASKS = ['contract', 'law', 'scan']
const STATE_KEY = 'awd_first_tasks'

function read(storage) {
  try {
    const state = storage.getStorageSync(STATE_KEY)
    return state && typeof state === 'object' ? state : {}
  } catch (e) {
    return {}
  }
}

function write(storage, state) {
  try { storage.setStorageSync(STATE_KEY, state) } catch (e) { /* shown again next time */ }
}

export function firstTasksOver(storage) {
  const { closed, tried } = read(storage)
  return closed === true || FIRST_TASKS.every(kind => Array.isArray(tried) && tried.includes(kind))
}

export function closeFirstTasks(storage) {
  write(storage, { ...read(storage), closed: true })
}

export function noteFirstTaskTried(storage, kind) {
  const state = read(storage)
  write(storage, { ...state, tried: [...new Set([...(state.tried || []), kind])] })
}
