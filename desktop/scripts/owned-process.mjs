// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Remembers processes that a test started, so that its clean-up never stops anything else (macOS, Linux).
import { execFileSync } from 'node:child_process'

/** Parent and start time; a process number that is used again has another start time. */
function describe(pid) {
  try {
    const [, ppid, started] = /^\s*(\d+)\s+(.+?)\s*$/.exec(execFileSync('ps', ['-o', 'ppid=,lstart=', '-p', String(pid)], { encoding: 'utf8', env: { ...process.env, LC_ALL: 'C' } }))
    return { ppid: Number(ppid), started }
  } catch { return null }
}

/** { pid, started } when pid is a descendant of ancestor, else null. */
export function ownedBy(pid, ancestor) {
  const own = describe(pid)
  for (let at = own, depth = 0; at && depth < 10; at = describe(at.ppid), depth++) if (at.ppid === ancestor) return { pid, started: own.started }
  return null
}

/** Stops exactly the remembered process; false when it is gone or its number belongs to another one now. */
export function stopOwned({ pid, started }) {
  if (describe(pid)?.started !== started) return false
  process.kill(pid, 'SIGKILL')
  return true
}
