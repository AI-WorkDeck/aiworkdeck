// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Restarting for an update stops the local backend, and an archive that is still being extracted is lost
// with it. Every "restart to update" control goes through restartForUpdate(). The backend is asked, not the
// page: the extraction may belong to another project, or to a page that has since been left.
import { reactive } from 'vue'
import { host } from '@/services/host.js'
import { getArchiveExtraction } from '@/services/api.js'

export const updateHold = reactive({ extracting: false })
let timer

/** Only a definite "running" holds the update back: no answer must never lock updating. */
export async function checkUpdateHold() {
  let running = false
  try { running = (await getArchiveExtraction())?.running === true } catch (e) { /* not held */ }
  updateHold.extracting = running
  clearTimeout(timer)
  if (running) timer = setTimeout(checkUpdateHold, 2000)
  return running
}

export async function restartForUpdate() {
  if (await checkUpdateHold()) return { ok: false, held: true }
  return host.update.restart()
}
