// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { getFileBytesUrl, getLocalIdentityStatus } from '@/services/api.js'
import { getAuthHeaders, getCurrentUser } from '@/utils/auth.js'
import { localContentUrl, requestContent } from '@/utils/localContentProtocol.js'
import { browserInputStore, withInputPresence } from '@/utils/officeInputRecovery.js'
import { pageUrl } from '../../../shared/page-url.mjs'

const signedInId = () => String(getCurrentUser()?.id ?? '')

// The desktop app without a sign-in never caches a user; the local backend's own identity is the one.
async function localActor() {
  const status = await getLocalIdentityStatus()
  if (!status?.localMode || status.needsSelection || !status.userId) throw Error('INPUT_RECOVERY_IDENTITY_REQUIRED')
  return status.userId
}

export function officeInputStore(projectId, file, metadata = null) {
  const signedIn = signedInId(), known = metadata?.actorId || signedIn, uid = metadata?.uid || file?.uid
  if (!uid || !projectId || !file?.id) throw Error('INPUT_RECOVERY_IDENTITY_REQUIRED')
  const download = getFileBytesUrl(file.id), origin = pageUrl(download).origin
  const local = localContentUrl(download, projectId, file.id)
  if (!known && !local) throw Error('INPUT_RECOVERY_IDENTITY_REQUIRED')
  const build = actor => {
    const requireIdentity = () => {
      const now = signedInId()
      // Signed-out desktop: settings pages may later cache this same local user; anyone else is refused.
      const same = signedIn ? now === signedIn && String(actor) === signedIn : !now || (!!local && now === String(actor))
      if (!same || pageUrl(getFileBytesUrl(file.id)).origin !== origin) throw Error('INPUT_RECOVERY_IDENTITY_CHANGED')
    }
    const scope = JSON.stringify([origin, String(actor), String(projectId), uid])
    if (!local) {
      const store = browserInputStore(scope)
      return withInputPresence({
        list: async () => { requireIdentity(); const records = await store.list(); requireIdentity(); return records },
        write: async operation => { requireIdentity(); return store.write(operation) },
      }, scope)
    }
    // This path exists only on the desktop loopback adapter. Never send raw text
    // through the remote API, cloud request wrappers, telemetry or AI tools.
    const call = async operation => {
      requireIdentity()
      const response = await requestContent({ url: local + '/input-recovery', method: operation ? 'POST' : 'GET',
        headers: { ...getAuthHeaders(), 'X-AWD-Content-Protocol': '1', 'X-AWD-Actor-Id': String(actor), 'X-AWD-File-Uid': uid },
        bytes: operation ? new TextEncoder().encode(JSON.stringify(operation)) : undefined })
      if (response.status !== 200) throw Error('INPUT_RECOVERY_UNAVAILABLE')
      requireIdentity()
      return JSON.parse(new TextDecoder().decode(response.bytes)).data
    }
    return withInputPresence({ list: () => call(), write: operation => call(operation) }, scope)
  }
  let store = known ? Promise.resolve(build(known)) : null
  const open = () => store ||= localActor().then(build).catch(error => { store = null; throw error })
  return { list: async () => (await open()).list(), write: async operation => (await open()).write(operation) }
}
