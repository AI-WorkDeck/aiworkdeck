// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { extractCompletionEntries } from '../utils/completionLexicon.js'
import { isCreditsRequired } from '../utils/requireAccountCore.js'
import { completionDetails } from '../utils/completionDetails.js'
import { referencesFromEntity } from '../utils/legalReferences.js'
import { retrievalSourceLabel } from '../utils/insightDetail.js'
import { readWritingPreferences, writeWritingPreferences, writingPreferencesStorageKey } from '../utils/planAutocompletePreference.js'
// 台账 B11：整篇读按页取，每页一条命令——律师打的字（每个字也是一条命令）能插在页与页之间上屏，
// 而不是排在一次读完上千段的大命令后面。页与页之间正文变了，版本围栏会丢弃这次快照、停笔后重读。
const READ_PAGE_PARAGRAPHS = 300


// 客体页（写作辅助卡片）的全部文案键。客体不 import 语言包：宿主用 translate 生成
// 标签表随 writing-config 下发，客体收到后整表替换自带的英文兜底（教程反馈 48）。
export const WRITING_ASSISTANCE_LABEL_KEYS = ['suggestions', 'manual', 'noMatch', 'acceptKey', 'chooseKey', 'dismissKey', 'title', 'close',
  'local', 'empty', 'enabled', 'localAuto', 'disable', 'preferenceFailed', 'semantic', 'policy', 'learning', 'hints', 'manage', 'project', 'user', 'remove',
  'clear', 'confirm', 'loading', 'stale', 'detail', 'insert', 'lookup', 'query', 'otherQueries', 'company', 'law', 'case', 'revise',
  'revisePlaceholder', 'reviseSubmit', 'noDetail', 'source', 'sourceLine', 'dateLine', 'error', 'login', 'recharge', 'saved', 'replaced',
  'current', 'refresh', 'contextHint', 'COMPANY', 'PERSON', 'LAW', 'ARTICLE', 'CASE', 'WORD', 'PHRASE']
export function writingAssistanceLabels(translate) {
  if (typeof translate !== 'function') return null
  const labels = {}
  for (const key of WRITING_ASSISTANCE_LABEL_KEYS) {
    const id = `editor.writingAssist.${key}`
    const value = translate(id)
    // vue-i18n 缺词时回传键名本身：不下发，客体保留兜底。
    if (typeof value === 'string' && value && value !== id) labels[key] = value
  }
  return labels
}

const preferenceListeners = new Map()

/** Host-scoped vocabulary and explicit lookup. Dependencies stay injectable for isolation tests. */
export function createWritingAssistanceHost({ projectId, fileId, userId, execute, send, api, storage, writable, language, active = true,
  isPlanAccount = false, savePlanAutocomplete = null,
  openSettings = null, openAccount = null, openRecharge = null, canTopUp = () => true, openLegalReference = null, translate = null, onRevise = null, tellPrice = null, semantic = null, onState = null,
  timers = { set: (fn, ms) => setTimeout(fn, ms), clear: id => clearTimeout(id) } }) {
  const session = `${projectId}:${fileId}:${Date.now()}:${Math.random().toString(36).slice(2)}`
  semantic?.bindSession(session)
  const key = writingPreferencesStorageKey(userId)
  // null = not known yet: nothing automatic is sent, because it could use up the user's plan unasked.
  let accountKnown = isPlanAccount !== null
  let planMode = Boolean(isPlanAccount)
  let planSaves = Promise.resolve()
  let disposed = false, items = [], documentItems = [], loadSequence = 0, seedSequence = 0
  const seededTexts = new Set()
  let referenceSequence = 0, referenceTicket = '', references = []
  function clearReferences() { referenceSequence++; referenceTicket = ''; references = [] }
  async function detailWithReferences(load) {
    clearReferences()
    const sequence = referenceSequence
    const entity = await load()
    const detail = completionDetails(entity, { translate, locale: language })
    if (disposed || !active || sequence !== referenceSequence || !openLegalReference || !translate) return detail
    references = referencesFromEntity(entity)
    if (!references.length) return detail
    referenceTicket = `${session}:${sequence}`
    return { ...detail, legalReferences: { ticket: referenceTicket, openLabel: translate('legalReference.openTab'),
      items: references.map((reference) => ({
        title: reference.title, kind: translate(`legalReference.kind.${reference.kind}`),
        status: translate(`legalReference.status.${reference.status}`),
        source: retrievalSourceLabel(reference.source, translate), sourceLabel: translate('legalReference.source'),
        retrievedAt: reference.retrievedAt, retrievedAtLabel: translate('legalReference.retrievedAt'),
        metadata: reference.metadata.map((row) => ({ label: translate(row.labelKey), value: row.value })),
      })),
    } }
  }
  let seedComplete = false, seedTimer = null
  // localAuto：输入时自动显示本地候选（问题 81），默认关。套餐账户下自动补全默认关且单独记住（PLANS-DECISIONS #1）。
  const loadEffectivePreferences = () => {
    const p = readWritingPreferences(storage, userId, { isPlan: planMode })
    return { enabled: p.enabled, localAuto: p.localAuto, learning: p.learning, hints: p.hints }
  }
  let preferences = loadEffectivePreferences()
  const reportState = (error = '') => {
    try { onState?.({ session, available: !disposed && !!writable, ...preferences, error }) } catch { /* UI state is optional. */ }
  }
  semantic?.setActive?.(active)
  const applyAutomatic = () => semantic?.setAutomaticEnabled?.(accountKnown && preferences.enabled && !!writable)
  applyAutomatic()
  const applyEffectivePreferences = (next) => {
    if (disposed) return
    preferences = { ...next }
    applyAutomatic()
    // Only flags change: retain this guest's vocabulary, including recent typing.
    send({ __lo: 'lo-relay', type: 'writing-config', config: { ...preferences, session } })
    reportState()
  }
  const receivePreferences = () => {
    if (disposed) return
    applyEffectivePreferences(loadEffectivePreferences())
  }
  if (!preferenceListeners.has(key)) preferenceListeners.set(key, new Set())
  preferenceListeners.get(key).add(receivePreferences)
  function rejectPreferences() {
    // Roll back a guest setting's tentative value; never advertise an unsaved preference.
    if (disposed) return false
    send({ __lo: 'lo-relay', type: 'writing-config', config: { ...preferences, session } })
    reportState('PREFERENCES_SAVE_FAILED')
    return false
  }
  function storePreferences(data) {
    try {
      writeWritingPreferences(storage, userId, data, { isPlan: planMode })
    } catch {
      return rejectPreferences()
    }
    for (const listener of preferenceListeners.get(key) || []) listener()
    return true
  }
  /** On a plan account the backend holds the switch too and refuses until told, so it is told first. */
  function writePreferences(data) {
    if (disposed) return false
    if (!planMode || !savePlanAutocomplete || typeof data?.enabled !== 'boolean' || data.enabled === preferences.enabled) {
      return storePreferences(data)
    }
    const { enabled, ...rest } = data
    const saved = planSaves.then(() => savePlanAutocomplete(enabled))
      .then(() => storePreferences({ ...rest, planEnabled: enabled }), rejectPreferences)
    planSaves = saved.catch(() => {})
    return saved
  }
  function publish() {
    // Document locality must not hide an existing entity's details. Keep the
    // original learned records too, so vocabulary management can still delete them.
    const localByText = new Map()
    const usesByText = new Map()
    for (const item of items) {
      const previous = localByText.get(item.text)
      if (!previous || (!(previous.entityId || previous.hasDetail) && (item.entityId || item.hasDetail))) localByText.set(item.text, item)
      usesByText.set(item.text, Math.max(usesByText.get(item.text) || 0, Number(item.uses) || 0))
    }
    const enriched = documentItems.map((item) => {
      const known = localByText.get(item.text)
      if (!known) return item
      const kind = ['WORD', 'PHRASE'].includes(known.kind) ? item.kind : known.kind || item.kind
      return { ...known, ...item, kind, uses: Math.max(item.uses || 0, usesByText.get(item.text) || 0) }
    })
    if (!disposed) {
      // 每次下发现算：审读模型名（{reviewers}）随 /api/ai/config 晚到，首发之后要能更新
      const labels = writingAssistanceLabels(translate)
      send({ __lo: 'lo-relay', type: 'writing-config', config: { ...preferences, session, writable, language, ...(canTopUp() ? {} : { canTopUp: false }), ...(labels ? { labels } : {}), items: [...enriched, ...items] } })
      reportState()
    }
  }
  async function refresh() {
    const seq = ++loadSequence
    const result = await api.list(projectId)
    if (disposed || seq !== loadSequence) return
    items = Array.isArray(result?.items) ? result.items : []
    publish()
  }
  async function seedDocument() {
    const seq = ++seedSequence
    const current = () => !disposed && seq === seedSequence
    if (!current() || !writable) return
    // Initial load/manual refresh: page the live body within one worker revision.
    // The API's 50-entry learn batch is independent of the document vocabulary.
    //
    // `__agent: true` is what asks the worker for FINAL TEXT (it runs the read
    // through runAgentCommandInMarginView, which hides tracked deletions for the
    // duration of that one command and is a no-op on a document without any).
    // Without it the inline "all markup" view — the product default since
    // dev-board#368 — mixes deleted words back into the body and the extracted
    // vocabulary is nonsense. This used to bail out on `mode === 'all'` instead,
    // which silently disabled document vocabulary entirely in the default view
    // (dev-board#725: a leftover from the days when the default was the margin
    // view). It is a pure read; the redline author it implies creates nothing.
    const paragraphs = []
    let revision, start = 0, chars = 0, stop = false
    for (let page = 0; page < 1000 && !stop; page++) {
      const result = await execute('get_document_text', { startParagraph: start, maxParagraphs: READ_PAGE_PARAGRAPHS, bulk: true, __agent: true }).catch(() => null)
      if (!current() || !result?.success || result.revision == null || !Array.isArray(result.paragraphs)) return
      if (revision == null) revision = result.revision
      if (result.revision !== revision) return
      for (const p of result.paragraphs) {
        if (typeof p.text !== 'string') return
        const size = p.text.length + (paragraphs.length ? 1 : 0)
        if (paragraphs.length >= 10000 || chars + size > 200000) { stop = true; break }
        paragraphs.push(p.text); chars += size
      }
      if (stop || paragraphs.length >= 10000 || !result.truncated) break
      if (!Number.isInteger(result.nextStartParagraph) || result.nextStartParagraph <= start) return
      start = result.nextStartParagraph
    }
    const context = await execute('get_review_context', {}).catch(() => null)
    if (!current() || context?.revision !== revision || context.reason === 'inline-revisions') return
    const entries = extractCompletionEntries(paragraphs.join('\n'), { limit: 500 })
    documentItems = entries.map((x) => ({ ...x, source: 'document', scope: 'project', uses: 1 }))
    seedComplete = true
    if (seedTimer != null) { timers.clear(seedTimer); seedTimer = null }
    publish()
    const entities = entries.filter((x) => !['WORD', 'PHRASE'].includes(x.kind) && !seededTexts.has(x.text))
      .slice(0, Math.max(0, 200 - seededTexts.size))
    for (let offset = 0; offset < entities.length; offset += 50) {
      if (!current() || !preferences.learning) return
      const batch = entities.slice(offset, offset + 50)
      await api.learn(projectId, { scope: 'project', entries: batch })
      batch.forEach((entry) => seededTexts.add(entry.text))
    }
  }
  async function perform(action, data) {
    if (action.startsWith('semantic-') && semantic) return semantic.perform(action, data)
    switch (action) {
      case 'refresh': await refresh(); return {}
      case 'refreshDocument': await Promise.all([refresh(), seedDocument()]); return {}
      case 'learn':
        if (!writable || !preferences.learning) return { learned: 0 }
        if (!['project', 'user'].includes(data.scope)) throw new Error('Invalid learning scope')
        return api.learn(projectId, { scope: data.scope, entries: data.entries })
      case 'preferences': {
        if (!await writePreferences(data)) throw new Error('PREFERENCES_SAVE_FAILED')
        return preferences
      }
      case 'delete': {
        const result = await api.remove(projectId, data.id); await refresh(); return result
      }
      case 'clear': {
        const result = await api.clear(projectId, data.scope); await refresh(); return result
      }
      case 'detail': return detailWithReferences(() => data.entityId ? api.detail(projectId, data.entityId) : api.learnedDetail(projectId, data.id))
      case 'openLegalReference': {
        // Only host-retained retrieval data can open a reader; guest payloads are not evidence.
        if (!active || !referenceTicket || data.ticket !== referenceTicket || !Number.isInteger(data.index) || !references[data.index]) return {}
        openLegalReference?.(references[data.index])
        return {}
      }
      case 'settings':
        // Configuration-class lookup failures are a standing state; the card offers the
        // settings route instead of a retry. The guest cannot navigate, so the host does.
        if (openSettings) openSettings({ nav: 'account' })
        return {}
      case 'login':
        if (openAccount) await openAccount()
        return {}
      case 'recharge':
        if (openRecharge) await openRecharge()
        return {}
      case 'lookup': {
        if (!writable) throw new Error('Read-only document')
        // This branch is only reached by the selected-text context menu's explicit action.
        // 第一次花余额之前先给价格（dev-board#2827）；payer 让后端只花看过价格的那个账户
        const price = tellPrice ? await tellPrice([data.kind === 'COMPANY' ? 'company' : 'law']) : {}
        if (!price) throw new Error(translate ? translate('prices.notNow') : 'Cancelled')
        if (disposed || !active) throw new Error('Document changed')
        return detailWithReferences(() => api.lookup(projectId, { kind: data.kind, text: data.text, ...(price.payer ? { payer: price.payer } : {}) }))
      }
      case 'revise': {
        if (!writable) throw new Error('Read-only document')
        const text = String(data?.text || '').trim()
        const instruction = String(data?.instruction || '').trim()
        if (!text || !instruction) throw new Error('Invalid revision request')
        if (onRevise) await onRevise({ text, instruction, fileId, projectId })
        return { ok: true }
      }
      default: throw new Error('Unknown writing action')
    }
  }
  return {
    session,
    setActive(next) {
      active = !!next; semantic?.setActive?.(active)
      if (!active) clearReferences()
      if (!active && !disposed) send({ __lo: 'lo-relay', type: 'writing-invalidate' })
    },
    setEnabled(next) { return writePreferences({ enabled: !!next }) },
    /** true / false once the account is known; null while it is not. */
    setPlanAccount(next) {
      accountKnown = next !== null
      const nextPlan = accountKnown ? Boolean(next) : planMode
      if (planMode === nextPlan) { if (!disposed) applyAutomatic(); return }
      planMode = nextPlan
      applyEffectivePreferences(loadEffectivePreferences())
    },
    reloadPreferences() {
      applyEffectivePreferences(loadEffectivePreferences())
    },
    async start() {
      publish()
      await Promise.allSettled([refresh(), seedDocument()])
    },
    modified() {
      semantic?.modified()
      if (disposed || seedComplete || !writable) return
      // A first scan interrupted by typing must recover when the user pauses.
      // Once seeded, ongoing input learning handles edits without rescanning.
      seedSequence++
      if (seedTimer != null) timers.clear(seedTimer)
      seedTimer = timers.set(async () => {
        seedTimer = null
        try { await seedDocument() } catch { /* Local candidates remain optional. */ }
      }, 1200)
    },
    async handle(msg) {
      if (disposed || msg?.type !== 'writing-request' || msg.session !== session) return false
      try {
        const result = await perform(msg.action, msg.data || {})
        if (!disposed) send({ __lo: 'lo-relay', type: 'writing-response', session, id: msg.id, result })
      } catch (e) {
        const hint = e?.accountRequired || e?.code === 4011 ? 'NOT_CONNECTED' : isCreditsRequired(e) ? 'NO_CREDITS' : ''
        if (!disposed) send({ __lo: 'lo-relay', type: 'writing-response', session, id: msg.id, error: String(e?.message || e), hint })
      }
      return true
    },
    destroy() {
      if (disposed) return
      disposed = true; loadSequence++; seedSequence++; clearReferences()
      reportState()
      semantic?.destroy()
      if (seedTimer != null) timers.clear(seedTimer)
      const listeners = preferenceListeners.get(key)
      listeners?.delete(receivePreferences)
      if (!listeners?.size) preferenceListeners.delete(key)
      send({ __lo: 'lo-relay', type: 'writing-config', config: { session: '', items: [], writable: false, enabled: false, learning: false } })
    },
  }
}
