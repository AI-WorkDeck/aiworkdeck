// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Restarting for an update stops the local backend. In the middle of extracting an archive, importing a folder
// or registering the new files, that leaves the local database improperly closed. Every "restart to update"
// control goes through restartForUpdate(). The backend is asked, not the page: the work may belong to another
// project, to a page that has since been left, or go on after the page says it is done.
import { reactive } from 'vue'
import { host } from '@/services/host.js'
import { getFileWork } from '@/services/api.js'

export const updateHold = reactive({ busy: false })
let timer

/** Only a definite "running" holds the update back: no answer must never lock updating. */
export async function checkUpdateHold() {
  let running = false
  try { running = (await getFileWork())?.running === true } catch (e) { /* not held */ }
  updateHold.busy = running
  clearTimeout(timer)
  if (running) timer = setTimeout(checkUpdateHold, 2000)
  return running
}

export async function restartForUpdate() {
  if (await checkUpdateHold()) return { ok: false, held: true }
  return host.update.restart()
}
