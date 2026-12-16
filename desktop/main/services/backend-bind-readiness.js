// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const { StringDecoder } = require('node:string_decoder')

// Private child stdout proves launch readiness, not per-connection server identity.
// The generation is a non-secret correlation ID; no access/control credential is sent.
function isLaunchBound(launch) {
  return !!(launch?.bindReady && !launch.process.killed &&
    launch.process.exitCode == null && launch.process.signalCode == null)
}

function watchBackendBind(launch, port, isCurrent) {
  const child = launch.process
  const decoder = new StringDecoder('utf8')
  let pending = '', oversized = false
  launch.bindReady = false
  const clear = () => { launch.bindReady = false; child.stdout?.removeListener('data', receive) }
  function receive(chunk) {
    for (const part of decoder.write(chunk).split(/(\n)/)) {
      if (part !== '\n') {
        if (!oversized) { pending += part; if (pending.length > 512) { pending = ''; oversized = true } }
        continue
      }
      if (!oversized) {
        const match = /^AWD_BACKEND_BOUND ([a-f0-9-]{36}) ([1-9][0-9]*) ([1-9][0-9]*)\r?$/.exec(pending)
        if (match && isCurrent() && match[1] === launch.generation &&
            Number(match[2]) === child.pid && Number(match[3]) === port &&
            child.exitCode == null && child.signalCode == null && !child.killed) launch.bindReady = true
      }
      pending = ''; oversized = false
    }
  }
  child.stdout?.on('data', receive)
  // Register before supervisor/manager exit handlers so they never observe stale readiness.
  child.once('exit', clear); child.once('error', clear); child.once('close', clear)
  return clear
}

module.exports = { isLaunchBound, watchBackendBind }
