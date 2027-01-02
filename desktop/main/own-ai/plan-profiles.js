// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Only slot IDs, login generations, state revisions and salted identity checks live in this index. The vendor CLI owns each login directory.
const fs = require('node:fs')
const { createHash, randomUUID } = require('node:crypto')

const SLOT = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/

function planProfiles(base) {
  const index = base + '.profiles.json'
  let selected = 'default'
  let ids = [selected]
  const emails = new Map()
  let salt = randomUUID()
  let identities = {}
  let generations = {}
  let revisions = {}
  const pendingPauses = new Map()
  let snapshot
  function unchanged() {
    try { return fs.readFileSync(index, 'utf8') === snapshot } catch (err) {
      return err.code === 'ENOENT' && snapshot === undefined
    }
  }
  if (base) {
    try {
      snapshot = fs.readFileSync(index, 'utf8')
      const data = JSON.parse(snapshot)
      if (data.revisions && typeof data.revisions === 'object' && !Array.isArray(data.revisions)) revisions = data.revisions
      if (!Array.isArray(data.ids) || data.ids[0] !== 'default' || !data.ids.includes(data.selected)
        || new Set(data.ids).size !== data.ids.length || data.ids.slice(1).some(id => typeof id !== 'string' || !SLOT.test(id))) throw new Error('Invalid plan profiles')
      if (data.identities !== undefined) {
        if (!SLOT.test(data.salt) || !data.identities || typeof data.identities !== 'object'
          || Object.entries(data.identities).some(([id, hash]) => !data.ids.includes(id)
            || typeof hash !== 'string' || !/^[a-f0-9]{64}$/.test(hash))) throw new Error('Invalid identity checks')
        salt = data.salt
        identities = data.identities
      }
      if (data.generations !== undefined) {
        if (!data.generations || typeof data.generations !== 'object' || Array.isArray(data.generations)
          || Object.keys(data.generations).some(id => !data.ids.includes(id))) throw new Error('Invalid generations')
        generations = data.generations
      }
      // A missing counter in an existing index is not a new slot.
      for (const id of data.ids) {
        if (!Object.hasOwn(generations, id)) generations[id] = null
      }
      ids = data.ids
      selected = data.selected
    } catch (err) {
      if (err.code !== 'ENOENT') return null // never fall back to the wrong account on a damaged index
    }
  }

  const home = id => id === 'default' ? base : base + '-' + id
  const digest = (id, email, counter) => createHash('sha256').update(JSON.stringify([salt, id, email, counter])).digest('hex')
  const generation = (id = selected) => Number.isSafeInteger(generations[id]) && generations[id] > 0
    ? generations[id] : undefined
  // A surviving intent means another process never completed the pause.
  // Require an explicit login for that slot, even if its CLI still reports the old account.
  const intent = id => index + '.' + id + '.' + generation(id) + '.pausing'
  const interrupted = new Set(ids.filter(id => {
    if (!generation(id)) return false
    try { fs.lstatSync(intent(id)); return true } catch (err) { return err.code !== 'ENOENT' }
  }))
  // An explicit suspension needs a slot-specific receipt, independent of local write retries.
  // Only the last successful index replacement can publish an attempt.
  const awaiting = id => revisions[id]?.awaitingPause
  const blocked = id => awaiting(id) !== undefined || interrupted.has(id)
  function revision(id = selected, state) {
    const entry = revisions[id]
    if (state === 'ok' && blocked(id)) return undefined
    const attempt = awaiting(id)
    if (attempt !== undefined && (typeof attempt !== 'string' || !SLOT.test(attempt))) return undefined
    if (!entry || !Number.isSafeInteger(entry.value) || entry.value < 1
      || !['ok', 'signed_out', 'broken', 'outdated', 'not_installed'].includes(entry.state)
      || (state && entry.state !== state)) return undefined
    return entry.value
  }
  function save(next, list, checks = identities, counters = generations, states = revisions) {
    // An older manager may finish an asynchronous check after its replacement has already published.
    if (!unchanged()) throw new Error('Stale plan profiles')
    const content = JSON.stringify({ selected: next, ids: list, salt, identities: checks, generations: counters, revisions: states })
    const tmp = index + '.' + randomUUID()
    try {
      fs.writeFileSync(tmp, content, { flag: 'wx', mode: 0o600 })
      fs.renameSync(tmp, index)
    } finally {
      fs.rmSync(tmp, { force: true })
    }
    snapshot = content
    revisions = states
    generations = counters
    identities = checks
    selected = next
    ids = list
  }
  function transition(id, state, attempt = awaiting(id)) {
    const prior = revision(id)
    if (!generation(id) || !prior || !unchanged()) return false
    const same = revisions[id].state === state
    if (same && awaiting(id) === attempt) return true
    const value = same ? prior : prior + 1
    if (!Number.isSafeInteger(value)) return false
    const entry = { value, state }
    if (attempt !== undefined) entry.awaitingPause = attempt
    try {
      save(selected, ids, identities, generations, { ...revisions, [id]: entry })
      return true
    } catch { return false }
  }
  function pause(id = selected, state = 'signed_out', attempt) {
    emails.delete(id)
    const guard = generation(id) && (attempt !== undefined || (!blocked(id) && revisions[id]?.state === 'ok'))
    if (guard && unchanged()) {
      // An empty file can survive a failed atomic index replacement. If neither
      // write is possible we can only revoke in memory and notify the receiver.
      try { fs.writeFileSync(intent(id), '', { flag: 'wx', mode: 0o600 }) } catch {}
    }
    if (!transition(id, state, attempt)) {
      if (attempt) interrupted.add(id)
      // Keep revoking without a stamp. Never reuse the last ok revision after a failed write.
      pendingPauses.set(id, state)
      return false
    }
    if (guard && !blocked(id)) {
      try { fs.unlinkSync(intent(id)) } catch {}
    }
    pendingPauses.delete(id)
    return true
  }
  return {
    unchanged,
    revision,
    pause,
    selectedId: () => selected,
    current: () => home(selected),
    hasIdentity: () => Boolean(identities[selected]),
    clearVerified: () => emails.clear(),
    candidate() {
      const id = randomUUID()
      return { id, home: home(id) }
    },
    generation,
    canLogin: () => !Object.hasOwn(generations, selected) || generation() < Number.MAX_SAFE_INTEGER,
    beginSuspension(provider, state) {
      const id = selected
      const attempt = randomUUID()
      if (!pause(id, state, attempt)) return undefined
      interrupted.delete(id)
      return Object.freeze({ provider, id, profileId: id, loginGeneration: generation(id),
        stateRevision: revision(id, state), state, attempt })
    },
    acknowledgeSuspension(ticket, receipt) {
      // A whole-table success cannot establish which pause was applied.
      if (!ticket || ticket.id !== selected || (ticket.profileId !== undefined && ticket.profileId !== selected)
        || !ticket.attempt || interrupted.has(selected) || awaiting(selected) !== ticket.attempt
        || !receipt || receipt.confirmed !== true
        || (receipt.ackStatus !== undefined && receipt.ackStatus !== 'confirmed')
        || !Object.keys(ticket).every(key => receipt[key] === ticket[key])
        || ticket.loginGeneration !== generation() || ticket.stateRevision !== revision(selected, ticket.state)
        || pendingPauses.has(selected) || !unchanged()) return false
      const checks = { ...identities }
      delete checks[selected]
      const entry = { value: ticket.stateRevision, state: ticket.state }
      try {
        save(selected, ids, checks, generations, { ...revisions, [selected]: entry })
      } catch { return false }
      try { fs.unlinkSync(intent(selected)) } catch {}
      interrupted.delete(selected)
      emails.delete(selected)
      return true
    },
    confirm(id = selected, email) {
      if (awaiting(id) !== undefined || !email || (Object.hasOwn(generations, id) && !generation(id))) return false
      const next = (generation(id) || 0) + 1
      if (!Number.isSafeInteger(next)) return false
      const previousIntent = generation(id) && intent(id)
      save(selected, ids.includes(id) ? ids : [...ids, id],
        { ...identities, [id]: digest(id, email, next) }, { ...generations, [id]: next }, { ...revisions, [id]: { value: 1, state: 'ok' } })
      interrupted.delete(id)
      if (previousIntent) {
        try { fs.unlinkSync(previousIntent) } catch {}
      }
      pendingPauses.delete(id)
      emails.set(id, email)
      return true
    },
    verify(id = selected, email) {
      const matches = Boolean(generation(id) && email && identities[id] === digest(id, email, generation(id)))
      if (blocked(id)) {
        if (pendingPauses.has(id) || revisions[id]?.state === 'ok') pause(id, pendingPauses.get(id))
        return false
      }
      if (!matches) {
        pause(id)
        return false
      }
      if (pendingPauses.has(id) && !pause(id, pendingPauses.get(id))) return false
      if (!transition(id, 'ok')) {
        emails.delete(id)
        return false
      }
      emails.set(id, email)
      return true
    },
    available(id = selected) {
      try { return fs.lstatSync(home(id)).isDirectory() } catch { return false }
    },
    verifiedOthers() {
      const rows = []
      for (const id of ids) {
        if (id === selected || !generation(id)) continue
        const state = pendingPauses.get(id) || revisions[id]?.state
        if (!state || (state === 'ok' && !emails.has(id))) continue
        rows.push({ profileId: id, home: home(id), loginGeneration: generation(id), state,
          stateRevision: pendingPauses.has(id) ? undefined : revision(id, state) })
      }
      return rows
    },
    other(id) {
      return id !== selected && ids.includes(id) ? home(id) : null
    },
    select(id) {
      save(id, ids)
    },
    list() {
      return ids.map((id, i) => ({ id, number: i + 1, selected: id === selected, email: emails.get(id) || '' }))
    },
  }
}

module.exports = { planProfiles }
