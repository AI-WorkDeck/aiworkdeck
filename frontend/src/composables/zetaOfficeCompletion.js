// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { classifySelectionLookup, resolveSelectionLookupText } from '../utils/selectionLookup.js'
import { crossMatterEntries, extractCompletionEntries, matchCompletionItems } from '../utils/completionLexicon.js'
import { EDITOR_SHEET_EVENT, WRITING_ASSISTANCE_CSS, renderCompletionOption } from './writingAssistancePresentation.js'

// 英文兜底。实际文案由宿主用 t() 生成、随 writing-config 的 labels 下发（教程反馈 48），
// 客体页不 import 语言包；收到之前（或宿主缺词）才用这一份。
const FALLBACK_LABELS = { suggestions: 'Suggestions', manual: 'Show suggestions · Alt+/', noMatch: 'No matching local entries. Keep typing or review learned vocabulary.', acceptKey: 'Accept', chooseKey: 'Select', dismissKey: 'Dismiss', title: 'Autocomplete', close: 'Close', local: 'Local suggestions · Tab accept · Esc dismiss', empty: 'No local suggestions yet. Vocabulary grows as you write.', enabled: 'Automatic semantic suggestions', localAuto: 'Show local suggestions while typing', disable: 'Turn autocomplete off', preferenceFailed: 'Could not save the setting. The previous state is unchanged; please retry.', semantic: 'Suggested continuation', policy: 'After a pause, AI suggests a useful, grounded continuation. Uses your default model to generate, then shares relevant context with two review models. Each call uses AI credits. Re-enable in review settings; Alt+/ opens vocabulary manually.', learning: 'Learn from my typing', hints: 'Related information', manage: 'Learned vocabulary', project: 'This project', user: 'My vocabulary', remove: 'Delete', clear: 'Clear learned entries in this scope', confirm: 'Click again to confirm', loading: 'Loading…', stale: 'The cursor or document changed. Select the text again.', detail: 'View saved information', insert: 'Insert the content above', lookup: 'Online lookup (charges may apply)', query: 'Look up information…', otherQueries: 'Other lookups…', company: 'Look up company information', law: 'Look up a law or article', case: 'Look up a case', revise: 'Revise selection with AI…', revisePlaceholder: 'Enter revision instructions, press Enter…', reviseSubmit: 'Send', noDetail: 'No insertable information. Select text and right-click to look it up.', source: 'Source', sourceLine: 'Source: {source}', dateLine: 'Queried on: {date}', error: 'The operation failed. Please try again.', login: 'Sign in', recharge: 'Add credits', saved: 'Inserted. Use Undo to revert.', replaced: 'Replaced. Use Undo to revert.', current: 'Current document', refresh: 'Refresh local vocabulary', contextHint: 'Select text and right-click to look up a company, law or case. Nothing goes online — and nothing can be charged — until you click.', COMPANY: 'Company', PERSON: 'Person', LAW: 'Law', ARTICLE: 'Article', CASE: 'Case', WORD: 'Word', PHRASE: 'Phrase' }
let instanceSeq = 0
// Longest selection the right-click lookup menu accepts.
const CONTEXT_MENU_MAX = 160
const SUGGEST_DELAY = 1800
const AUTO_INTERVAL = 45000
const MIN_TYPED = 20
const DISMISS_PAUSE = 120000
// 本地词库随打随弹（问题 81，默认关）：停顿这么久就查本机词库，不发任何请求。
const LOCAL_SUGGEST_DELAY = 400
// 这些字符把「光标前的连续文字」断成新的一段：Esc 关掉的那一段之后恢复自动弹出。
const RUN_BREAK = /[\s，。！？；：、,.!?;:（）()《》“”"'\n]/

/** Guest-side UI. No network access: all requests travel through the document host. */
export function attachWritingAssistance({ canvas, input, execute, transport, focus, overlayContainer, bounds }) {
  const doc = canvas.ownerDocument
  const view = doc.defaultView
  const viewport = () => bounds?.() || { left: 0, top: 0, right: view.innerWidth, bottom: view.innerHeight, width: view.innerWidth, height: view.innerHeight }
  const queryRoot = overlayContainer || doc
  let t = { ...FALLBACK_LABELS }
  const fill = (template, params) => String(template).replace(/\{(\w+)\}/g, (_, name) => params[name] ?? '')
  let config = { enabled: false, learning: false, hints: true, writable: false, session: '', items: [] }
  let items = [], current = null, choices = [], active = 0, generation = 0, timer = 0, learningTimer = 0
  let preferredText = '', panelPoint
  let lastAutomaticAt = -Infinity, quietUntil = 0, typedSinceAttempt = 0, automaticActive = false, pollTimer = 0
  let localTimer = 0, localShown = false, localSuppressed = false
  const dismissed = new Set()
  let ownText = '', mode = '', disposed = false, composing = false, accepting = false, scope = 'project', clearArmed = false
  const pending = new Map()
  const learningWrites = new Set()
  let requestSeq = 0, lastRefreshAt = Date.now(), contextMenuWritable = false
  const root = doc.createElement('div')
  root.className = 'awd-writing-assistance'
  root.hidden = true
  const style = doc.createElement('style')
  style.textContent = WRITING_ASSISTANCE_CSS
  doc.head.appendChild(style)
  ;(overlayContainer || doc.body).appendChild(root)
  const button = (text, fn, parent = panel) => {
    const b = doc.createElement('button'); b.type = 'button'; b.textContent = text
    b.addEventListener('mousedown', (e) => e.preventDefault())
    b.addEventListener('click', (e) => {
      const gen = generation
      const failed = (error) => {
        if (!disposed && gen === generation) { show('notice', t.title, panelPoint); note(error.message || t.error) }
      }
      try { Promise.resolve(fn(e)).catch(failed) } catch (error) { failed(error) }
    }); parent.appendChild(b); return b
  }
  const panel = doc.createElement('div'); panel.className = 'awd-wa-panel'; panel.hidden = true; root.appendChild(panel)
  const listId = 'awd-completion-list-' + (++instanceSeq)
  const inputAttributes = Object.fromEntries(['role', 'aria-hidden', 'aria-label', 'aria-autocomplete', 'aria-expanded', 'aria-controls', 'aria-activedescendant'].map(name => [name, input.getAttribute(name)]))
  input.setAttribute('role', 'combobox'); input.removeAttribute('aria-hidden')
  input.setAttribute('aria-label', t.title); input.setAttribute('aria-autocomplete', 'list'); input.setAttribute('aria-expanded', 'false')
  const status = doc.createElement('div'); status.setAttribute('role', 'status'); status.setAttribute('aria-live', 'polite')
  Object.assign(status.style, { position: 'absolute', width: '1px', height: '1px', overflow: 'hidden' }); root.appendChild(status)
  // 设置面板的唯一入口在宿主的自建工具栏（dev-board#755）：画布右下角那颗常驻
  // 按钮撤掉，客体只按指令开合，并把「这份文档有没有这项能力」与「面板此刻开着
  // 没有」回报给宿主同步显隐与按下态。关着时根节点整个 display:none——画布上不留
  // 一个像素，也截不到点击。打字时的候选列表与右键查询卡片不归这条回报管：它们
  // 跟着光标自己弹，本来就不是这颗按钮开出来的。
  const SETTINGS_MODES = ['settings', 'manage']
  let available = false, panelOpen = false
  function report() {
    // data-available 是这份客体「写作会话已就绪」的唯一 DOM 标记（原先靠画布右下角
    // 那颗按钮的 hidden 判断，桌面走查用它认哪个 webview 是当前文档）。
    root.dataset.available = available ? 'true' : 'false'
    try { transport.send({ __lo: 'lo-relay', type: 'writing-assistance-state', available, open: panelOpen }) }
    catch (error) { /* 通道没起来：客体就绪后配置消息会再报一次 */ }
  }
  function setPanelOpen(next) { if (panelOpen === next) return; panelOpen = next; report() }
  function note(text, parent = panel) { const n = doc.createElement('div'); n.textContent = text; n.className = 'awd-wa-copy'; parent.appendChild(n); return n }
  function position(point) {
    const r = input.getBoundingClientRect(), b = viewport(), margin = 12, gap = 4
    const anchored = !point && r.height < 100 && r.width < b.width * 0.8
    const x = point ? point.x : anchored ? r.left : b.right - 400
    panel.style.maxWidth = Math.max(0, b.width - margin * 2) + 'px'
    panel.style.maxHeight = Math.max(0, b.height - margin * 2) + 'px'
    let y = point ? point.y : anchored ? r.bottom + gap : b.bottom - 300
    if (anchored) {
      const below = Math.max(0, b.bottom - margin - r.bottom - gap)
      const above = Math.max(0, r.top - b.top - margin - gap)
      const upwards = panel.offsetHeight > below && above > below
      panel.style.maxHeight = Math.min(b.height * 0.55, upwards ? above : below) + 'px'
      y = upwards ? r.top - panel.offsetHeight - gap : r.bottom + gap
    }
    panel.style.left = Math.max(b.left + 8, Math.min(x, b.right - panel.offsetWidth - margin)) + 'px'
    panel.style.top = Math.max(b.top + 8, Math.min(y, b.bottom - panel.offsetHeight - margin)) + 'px'
  }
  function show(kind, title = t.title, point) {
    if (disposed) return
    root.hidden = false
    input.setAttribute('aria-expanded', 'false'); input.removeAttribute('aria-activedescendant'); input.removeAttribute('aria-controls')
    mode = kind; panelPoint = point; panel.dataset.mode = kind; setPanelOpen(SETTINGS_MODES.includes(kind)); panel.replaceChildren(); panel.hidden = false
    // 编辑器里的设置类面板一次只开一个：开自动补全设置时让「有据续写」面板关掉，反之亦然（patrol 1202-2010a）
    if (SETTINGS_MODES.includes(kind)) doc.dispatchEvent(new doc.defaultView.CustomEvent(EDITOR_SHEET_EVENT, { detail: { owner: 'completion' } }))
    panel.setAttribute('role', kind === 'suggest' ? 'presentation' : 'dialog'); panel.setAttribute('aria-label', title)
    const head = doc.createElement('div'); head.className = 'awd-wa-heading'; panel.appendChild(head)
    const label = doc.createElement('strong'); label.textContent = title; head.appendChild(label)
    button('×', () => { dismiss(); focus() }, head).setAttribute('aria-label', t.close)
    position(point)
  }
  function hide() {
    mode = ''; choices = []; localShown = false; panel.hidden = true; root.hidden = true; panel.replaceChildren(); input.setAttribute('aria-expanded', 'false'); input.removeAttribute('aria-activedescendant'); input.removeAttribute('aria-controls'); status.textContent = ''
    setPanelOpen(false)
  }
  function invalidate({ flush = true } = {}) {
    generation++; clearTimeout(timer); clearTimeout(pollTimer); clearTimeout(localTimer); timer = 0; pollTimer = 0; localTimer = 0; current = null; accepting = false; preferredText = ''
    if (automaticActive) { automaticActive = false; rpc('semantic-auto-cancel').catch(() => {}) }
    hide()
    if (flush) flushLearning()
  }
  function dismiss() {
    // Esc 关掉自动弹出的本地候选：这一段不再弹，直到断句或移动光标
    if (mode === 'suggest' && localShown) localSuppressed = true
    if (mode === 'suggest' && choices.some(item => item.semantic)) {
      quietUntil = Date.now() + DISMISS_PAUSE
      for (const item of choices) dismissed.add(item.text)
      if (dismissed.size > 100) dismissed.delete(dismissed.values().next().value)
    }
    invalidate()
  }
  async function disableAutocomplete() {
    invalidate({ flush: false })
    const gen = generation
    try { await rpc('preferences', { enabled: false }) }
    catch (error) { if (!disposed && gen === generation) { show('notice'); note(error.message === 'PREFERENCES_SAVE_FAILED' ? t.preferenceFailed : error.message || t.error) } }
  }
  function rpc(action, data = {}) {
    if (disposed || !config.session) return Promise.reject(new Error(t.stale))
    const id = ++requestSeq, session = config.session
    return new Promise((resolve, reject) => {
      const timeout = setTimeout(() => { pending.delete(id); reject(new Error(t.error)) }, action === 'lookup' ? 90000 : 15000)
      pending.set(id, { resolve, reject, timeout, session })
      try { transport.send({ __lo: 'lo-relay', type: 'writing-request', id, session, action, data }) }
      catch (error) { clearTimeout(timeout); pending.delete(id); reject(error) }
    })
  }
  const unsub = transport.subscribe((msg) => {
    if (disposed || !msg || msg.__lo !== 'lo-relay') return
    if (msg.type === 'writing-invalidate') { invalidate({ flush: false }); return }
    if (msg.type === 'writing-config') {
      if (!msg.config || typeof msg.config !== 'object') return
      const changed = typeof msg.config.session === 'string' && msg.config.session !== config.session
      if (changed) { invalidate(); for (const p of pending.values()) { clearTimeout(p.timeout); p.reject(new Error(t.stale)) }; pending.clear(); items = []; ownText = ''; dismissed.clear(); typedSinceAttempt = 0; quietUntil = 0; lastAutomaticAt = -Infinity; localSuppressed = false }
      if (msg.config.labels && typeof msg.config.labels === 'object') {
        const next = { ...FALLBACK_LABELS }
        for (const key of Object.keys(FALLBACK_LABELS)) if (typeof msg.config.labels[key] === 'string' && msg.config.labels[key]) next[key] = msg.config.labels[key]
        t = next
        input.setAttribute('aria-label', t.title)
      }
      const disabled = (config.enabled && msg.config.enabled === false) || (config.writable && msg.config.writable === false)
      config = { ...config, ...msg.config }
      if (Array.isArray(msg.config.items)) items = msg.config.items.map(item => ({ ...item }))
      if (changed || Array.isArray(msg.config.items)) lastRefreshAt = Date.now()
      const nextAvailable = !!config.session && !!config.writable
      if (nextAvailable !== available) { available = nextAvailable; report() }
      if (!config.learning || !config.writable) { ownText = ''; clearTimeout(learningTimer); learningTimer = 0 }
      if (disabled || !config.writable || msg.config.automatic?.state === 'STALE') invalidate({ flush: false })
      if (contextMenuWritable !== !!config.writable) {
        contextMenuWritable = !!config.writable
        execute('set_host_context_menu', { enabled: contextMenuWritable, maxLength: CONTEXT_MENU_MAX }).catch(() => {})
      }
      return
    }
    if (msg.type === 'semantic-writing-panel' && msg.open) { invalidate(); return }
    // 宿主工具栏的开合指令（dev-board#755）。按下态由上面的 report 回报，宿主不本地乐观翻。
    if (msg.type === 'writing-assistance-panel') {
      if (msg.open) { if (available && !panelOpen) settings() }
      else if (panelOpen) invalidate()
      return
    }
    if (msg.type !== 'writing-response') return
    const p = pending.get(msg.id)
    if (!p || p.session !== msg.session || config.session !== msg.session) return
    pending.delete(msg.id); clearTimeout(p.timeout)
    if (msg.error) p.reject(Object.assign(new Error(msg.error), { hint: msg.hint })); else p.resolve(msg.result)
  })
  function eligibleItems() {
    return items.filter((x) => x.source !== 'learned' || !['WORD', 'PHRASE'].includes(x.kind) || x.uses >= 2)
  }
  async function suggest({ manual = true } = {}) {
    if (disposed || composing || (!config.enabled && !manual) || !config.writable || accepting) return
    const gen = generation
    let ctx
    try { ctx = await execute('get_completion_context', { radius: 160 }) } catch { return }
    if (gen !== generation || composing || disposed || (!config.enabled && !manual) || !config.writable || !ctx?.success || !ctx.available || !ctx.token) return
    current = ctx
    choices = matchCompletionItems(ctx.before, eligibleItems(), { manual })
    active = Math.max(0, choices.findIndex(item => (item.displayText || item.text) === preferredText))
    if (!choices.length) {
      const completed = eligibleItems().find((x) => ['COMPANY', 'LAW', 'ARTICLE', 'CASE'].includes(x.kind) && ctx.before?.endsWith(x.text))
      if (completed && config.hints && (completed.entityId || completed.hasDetail)) showRelated(completed, ctx.token)
      else if (manual) { show('notice', t.suggestions); note(t.noMatch); position() }
      else hide()
      return
    }
    renderChoices()
  }
  function syncActiveChoice({ scroll = true } = {}) {
    const rows = panel.querySelectorAll('[role="option"]')
    rows.forEach((row, index) => row.setAttribute('aria-selected', String(index === active)))
    if (scroll) rows[active]?.scrollIntoView?.({ block: 'nearest' })
    input.setAttribute('aria-activedescendant', listId + '-' + active)
    const count = panel.querySelector('.awd-wa-count')
    if (count) count.textContent = `${active + 1} / ${choices.length}`
    status.textContent = choices[active]?.text || ''
  }
  function renderChoices() {
    const saved = choices; show('suggest', saved[0]?.semantic ? t.semantic : t.suggestions); choices = saved
    const list = doc.createElement('div'); list.id = listId; list.className = 'awd-wa-list'; list.setAttribute('role', 'listbox'); list.setAttribute('aria-label', t.suggestions); panel.appendChild(list)
    choices.forEach((item, index) => {
      const b = button('', () => accept(index), list); b.className = 'awd-wa-option'; b.id = listId + '-' + index
      b.setAttribute('role', 'option')
      if (item.semantic) { b.dataset.kind = 'SEMANTIC'; b.textContent = item.text; b.style.whiteSpace = 'pre-wrap'; b.style.lineHeight = '1.7' }
      else renderCompletionOption(doc, b, item, { kindLabel: t[item.kind] || item.kind, sourceLabel: item.source === 'document' ? t.current : t[item.scope] || item.scope })
    })
    const footer = doc.createElement('div'); footer.className = 'awd-wa-footer'; panel.appendChild(footer)
    const keys = doc.createElement('span'); keys.className = 'awd-wa-keys'; footer.appendChild(keys)
    for (const [key, label] of [...(choices[0]?.semantic ? [] : [['↑↓', t.chooseKey]]), ['Tab', t.acceptKey], ['Esc', t.dismissKey]]) {
      const group = doc.createElement('span'), badge = doc.createElement('kbd'); badge.textContent = key
      group.append(badge, doc.createTextNode(' ' + label)); keys.appendChild(group)
    }
    if (!choices[0]?.semantic) { const count = doc.createElement('span'); count.className = 'awd-wa-count'; footer.appendChild(count) }
    if (choices[0]?.semantic) {
      if (choices[0].explanation) {
        const detail = doc.createElement('details'); detail.className = 'awd-wa-copy'
        const summary = doc.createElement('summary'); summary.textContent = t.source; detail.appendChild(summary)
        note(String(choices[0].explanation).slice(0, 240), detail); panel.appendChild(detail)
      }
    }
    if (config.enabled) button(t.disable, disableAutocomplete, footer)
    input.setAttribute('aria-controls', listId); input.setAttribute('aria-expanded', 'true')
    position(); syncActiveChoice()
  }
  function requestSuggestions() {
    if (disposed || composing || !config.writable) return
    invalidate({ flush: false }); focus(); suggest({ manual: true })
  }
  async function accept(index) {
    const item = choices[index], ctx = current
    if (!item || (!ctx && !item.semantic) || accepting) return
    if (item.semantic) {
      const gen = ++generation; accepting = gen; hide()
      try { await rpc('semantic-auto-accept', { index: 0, composing }); if (gen === generation) automaticActive = false }
      catch { /* A stale automatic suggestion disappears without interrupting writing. */ }
      finally { if (accepting === gen) accepting = false; if (!disposed && gen === generation) focus() }
      return
    }
    const gen = ++generation, session = config.session; accepting = gen; hide()
    try {
      const result = await execute('accept_completion', { token: ctx.token, prefix: item.prefix, text: item.text })
      if (disposed || gen !== generation || session !== config.session || !config.writable) return
      if (!result?.success) { show('notice'); note(t.stale); return }
      flushLearning(); learn(crossMatterEntries([{ text: item.text, kind: item.kind }], item.text), 'user'); learn([{ text: item.text, kind: item.kind }], 'project')
      if (config.hints && (item.entityId || item.hasDetail) && ['COMPANY', 'LAW', 'ARTICLE', 'CASE'].includes(item.kind)) showRelated(item, result.token)
    } catch { if (!disposed && gen === generation) { show('notice'); note(t.error) } }
    finally { if (accepting === gen) accepting = false; if (!disposed && gen === generation) focus() }
  }
  function showRelated(item, token) {
    show('related', item.text)
    if (item.entityId || item.hasDetail) button(t.detail, () => detailRequest('detail', { entityId: item.entityId, id: item.id }, { token }))
    else note(t.noDetail)
    position()
  }
  /**
   * Configuration-class lookup failures (dev-board#458, dev-board#688 D3). The next step is
   * decided by the structured reason code only — never by matching the bilingual note. A
   * server-side credential (NO_CREDENTIAL) has no route the user can take, so it gets no
   * button: pointing at a page that does not exist is worse than pointing at nothing.
   */
  function hintAction(hint) {
    if (hint === 'NOT_CONNECTED' || hint === 'UNAUTHORIZED') button(t.login, () => rpc('login').catch(() => {}))
    else if (hint === 'NO_CREDITS' && config.canTopUp !== false) button(t.recharge, () => rpc('recharge').catch(() => {}))
  }
  // point：右键菜单那一点。结果卡沿用同一坐标，不从选区旁跳到画布右侧（教程反馈 108）。
  // selection：令牌是否覆盖一段选区——只有这时才给「仅替换为正确全称」。
  async function detailRequest(action, data, { token, point, selection = false } = {}) {
    clearTimeout(timer); const gen = ++generation
    show('detail', t.title, point); note(t.loading)
    try {
      const result = await rpc(action, data)
      if (gen !== generation || disposed) return
      if (!result || typeof result !== 'object') throw new Error(t.error)
      if (action === 'lookup' && result.success !== false) rpc('refresh').catch(() => {})
      show('detail', result.title || data.text || t.title, point)
      if (result.note) note(result.note)
      hintAction(result.hint)
      const legal = result.legalReferences
      if (legal?.ticket && Array.isArray(legal.items)) {
        for (const [index, reference] of legal.items.entries()) {
          const card = doc.createElement('section'); card.className = 'awd-wa-legal-card'; panel.appendChild(card)
          const head = doc.createElement('div'); head.className = 'awd-wa-legal-head'; card.appendChild(head)
          const kind = doc.createElement('span'); kind.className = 'awd-wa-legal-kind'; kind.textContent = reference.kind; head.appendChild(kind)
          const open = button('↗', async () => {
            if (gen !== generation) return
            await rpc('openLegalReference', { ticket: legal.ticket, index })
            if (!disposed && gen === generation) invalidate({ flush: false })
          }, head)
          open.setAttribute('aria-label', legal.openLabel); open.title = legal.openLabel
          const title = doc.createElement('strong'); title.className = 'awd-wa-legal-title'; title.textContent = reference.title; card.appendChild(title)
          const state = doc.createElement('small'); state.textContent = reference.status; card.appendChild(state)
          if (reference.metadata?.length) {
            const metadata = doc.createElement('dl'); card.appendChild(metadata)
            for (const row of reference.metadata.slice(0, 4)) {
              const term = doc.createElement('dt'); term.textContent = row.label; metadata.appendChild(term)
              const value = doc.createElement('dd'); value.textContent = row.value; metadata.appendChild(value)
            }
          }
          if (reference.source) { const source = doc.createElement('small'); source.textContent = `${reference.sourceLabel}: ${reference.source}`; card.appendChild(source) }
          if (reference.retrievedAt) { const date = doc.createElement('small'); date.textContent = `${reference.retrievedAtLabel}: ${reference.retrievedAt}`; card.appendChild(date) }
        }
      }
      const variants = (result.variants || []).filter(v => selection || v.mode !== 'replace-selection')
      if (!variants.length) { if (!legal?.items?.length) note(t.noDetail); position(point); return }
      const body = doc.createElement('div'); panel.appendChild(body)
      // 操作按钮钉在卡片底部，不用滚到底才看得到（教程反馈 109）。
      const actions = doc.createElement('div'); actions.className = 'awd-wa-actions'; panel.appendChild(actions)
      let chosen = 0
      const render = () => {
        body.replaceChildren(); actions.replaceChildren(); const v = variants[chosen]
        // 表题（工商登记信息…）在表前，与插入正文的顺序一致。
        if (v.text) note(v.text, body)
        if (v.rows?.length) {
          const table = doc.createElement('table'); body.appendChild(table)
          for (const row of v.rows) { const tr = doc.createElement('tr'); table.appendChild(tr); for (const cell of row) { const td = doc.createElement('td'); td.textContent = cell; tr.appendChild(td) } }
        }
        note([result.source && fill(t.sourceLine, { source: result.source }), result.date && fill(t.dateLine, { date: result.date })].filter(Boolean).join('\n'), body)
        const replace = v.mode === 'replace-selection'
        if (v.text || v.rows?.length) button(t.insert, async () => {
          if (accepting || gen !== generation || !config.writable) return
          accepting = gen
          try {
            const r = await execute('insert_completion_content', { token, ...(v.rows?.length ? { rows: v.rows } : {}), ...(v.text ? { text: v.text } : {}), ...(replace ? { mode: 'replace-selection' } : {}) }).catch(() => null)
            if (disposed || gen !== generation) return
            show('notice', t.title, point); note(r?.success ? (replace ? t.replaced : t.saved) : t.stale); focus()
          } finally { if (accepting === gen) accepting = false }
        }, actions)
      }
      if (variants.length > 1) {
        const select = doc.createElement('select'); select.setAttribute('aria-label', result.title || t.title)
        variants.forEach((v, i) => { const opt = doc.createElement('option'); opt.value = i; opt.textContent = v.title || String(i + 1); select.appendChild(opt) })
        select.onchange = () => { chosen = Number(select.value); render() }; panel.insertBefore(select, body)
      }
      render(); position(point)
    } catch (e) { if (!disposed && gen === generation) { show('notice', t.title, point); note(e.message || t.error); hintAction(e.hint) } }
  }
  function learn(entries, targetScope) {
    if (!config.learning || !config.writable || !entries.length) return
    const write = rpc('learn', { scope: targetScope, entries: entries.slice(0, 50) }).catch(() => {})
    learningWrites.add(write)
    write.then(() => learningWrites.delete(write))
    for (const entry of entries) {
      const old = items.find((x) => x.text === entry.text && x.scope === targetScope)
      if (old) old.uses = (old.uses || 0) + 1
      else items.push({ ...entry, scope: targetScope, source: 'learned', uses: 1 })
    }
    if (items.length > 2500) items = items.slice(-2500)
  }
  function flushLearning() {
    clearTimeout(learningTimer); learningTimer = 0
    const text = ownText; ownText = ''
    if (!text || !config.learning) return
    const entries = extractCompletionEntries(text)
    // 个人词库跨事项共享，只收通用表述（dev-board#1970）。
    learn(entries, 'project'); learn(crossMatterEntries(entries, text), 'user')
  }
  const semanticPanelOpen = () => queryRoot.querySelector('.awd-semantic-sheet')?.hidden === false
  async function automaticSuggestion() {
    if (disposed || composing || !config.enabled || !config.writable || accepting || mode || semanticPanelOpen() || doc.hidden || doc.activeElement !== input) return
    if (Date.now() < quietUntil || Date.now() - lastAutomaticAt < AUTO_INTERVAL || typedSinceAttempt < MIN_TYPED) return
    const gen = generation
    lastAutomaticAt = Date.now(); typedSinceAttempt = 0; automaticActive = true
    const currentRequest = () => !disposed && gen === generation && config.enabled && config.writable && !composing && !semanticPanelOpen() && !doc.hidden && doc.activeElement === input
    const render = async result => {
      if (!currentRequest()) return
      const view = result?.view || {}
      if (view.status === 'RUNNING' && Date.now() - lastAutomaticAt < 35000) {
        pollTimer = setTimeout(async () => {
          try { await render(await rpc('semantic-auto-poll')) } catch { if (currentRequest()) { quietUntil = Date.now() + DISMISS_PAUSE; invalidate({ flush: false }) } }
        }, 800)
        return
      }
      if (view.status !== 'READY' || view.advice?.length !== 1 || !view.advice[0]?.text?.trim() || dismissed.has(view.advice[0].text)) {
        if (view.status === 'FAILED') quietUntil = Date.now() + DISMISS_PAUSE
        invalidate({ flush: false }); return
      }
      choices = [{ ...view.advice[0], semantic: true }]; active = 0
      renderChoices()
    }
    try { await render(await rpc('semantic-auto-generate', { composing })) }
    catch { if (currentRequest()) { quietUntil = Date.now() + DISMISS_PAUSE; invalidate({ flush: false }) } }
  }
  /** 「输入时自动显示本地候选」：只匹配本机词库，不调 AI、不经宿主联网。 */
  async function localAutoSuggestion() {
    localTimer = 0
    const live = () => !disposed && !composing && config.localAuto && config.writable && !accepting && !mode && !localSuppressed && doc.activeElement === input
    if (!live()) return
    const gen = generation
    let ctx
    try { ctx = await execute('get_completion_context', { radius: 160 }) } catch { return }
    if (gen !== generation || !live() || !ctx?.success || !ctx.available || !ctx.token) return
    const matches = matchCompletionItems(ctx.before, eligibleItems()).filter(item => [...item.prefix].length >= 2)
    if (!matches.length) return
    current = ctx; choices = matches; active = 0
    renderChoices(); localShown = true
  }
  function committed(text) {
    if (disposed) return
    invalidate({ flush: false })
    typedSinceAttempt = Math.min(4000, typedSinceAttempt + String(text || '').replace(/\s/g, '').length)
    if (config.learning && config.writable) { ownText = (ownText + text).slice(-4000); clearTimeout(learningTimer); learningTimer = setTimeout(flushLearning, 8000) }
    if (/[。！？；\n]/.test(text)) flushLearning()
    timer = config.enabled && config.writable ? setTimeout(automaticSuggestion, SUGGEST_DELAY) : 0
    if (RUN_BREAK.test(String(text || ''))) localSuppressed = false
    if (config.localAuto && config.writable && !composing && !localSuppressed) localTimer = setTimeout(localAutoSuggestion, LOCAL_SUGGEST_DELAY)
  }
  function keydown(e) {
    if (disposed) return false
    if (composing || e.isComposing || e.keyCode === 229) return false
    const manualKey = !e.metaKey && !e.shiftKey && ((e.ctrlKey && !e.altKey && (e.key === ' ' || e.code === 'Space')) || (e.altKey && !e.ctrlKey && (e.key === '/' || e.code === 'Slash')))
    if (manualKey && config.writable) { e.preventDefault(); if (!e.repeat) requestSuggestions(); return true }
    if (mode === 'suggest' && !e.metaKey && !e.ctrlKey && !e.altKey) {
      if (e.key === 'Tab' && !e.shiftKey) { e.preventDefault(); accept(active); return true }
      if (!e.shiftKey && (e.key === 'ArrowDown' || e.key === 'ArrowUp')) { e.preventDefault(); active = (active + (e.key === 'ArrowDown' ? 1 : -1) + choices.length) % choices.length; preferredText = choices[active].displayText || choices[active].text; syncActiveChoice(); return true }
      if (!e.shiftKey && (e.key === 'PageDown' || e.key === 'PageUp')) { e.preventDefault(); active = Math.max(0, Math.min(choices.length - 1, active + (e.key === 'PageDown' ? 5 : -5))); preferredText = choices[active].displayText || choices[active].text; syncActiveChoice(); return true }
    }
    if (e.key === 'Escape' && mode) { e.preventDefault(); dismiss(); return true }
    if (e.key.length > 1 || e.metaKey || e.ctrlKey || e.altKey) invalidate()
    else invalidate({ flush: false })
    return false
  }
  async function settings() {
    invalidate(); show('settings')
    for (const name of ['enabled', 'localAuto', 'learning', 'hints']) {
      const label = doc.createElement('label'); const check = doc.createElement('input'); check.type = 'checkbox'; check.checked = config[name]
      check.onchange = async () => {
        config[name] = check.checked
        if (name === 'enabled') {
          generation++; clearTimeout(timer); clearTimeout(pollTimer); timer = 0; pollTimer = 0
          if (automaticActive) { automaticActive = false; rpc('semantic-auto-cancel').catch(() => {}) }
        }
        if (name === 'learning' && !check.checked) { ownText = ''; clearTimeout(learningTimer); learningTimer = 0 }
        if (name === 'localAuto' && !check.checked) { clearTimeout(localTimer); localTimer = 0 }
        try { await rpc('preferences', { [name]: check.checked }) }
        catch (error) { if (!disposed && mode === 'settings') { check.checked = config[name]; note(error.message === 'PREFERENCES_SAVE_FAILED' ? t.preferenceFailed : error.message || t.error) } }
      }
      label.appendChild(check); label.appendChild(doc.createTextNode(' ' + t[name])); panel.appendChild(label)
    }
    note(t.policy)
    button(t.manual, requestSuggestions); button(t.manage, manage); button(t.refresh, async () => { const gen = generation; await rpc('refreshDocument'); if (!disposed && gen === generation) settings() })
    // 右键查询不受上面「自动语义补全」开关影响，也不在这里给开关——它默认开着，
    // 而且只有点下去才联网。面板里说一句，免得用户以为关了开关就没有外查这回事。
    const contextHint = doc.createElement('small'); contextHint.className = 'awd-wa-copy'; contextHint.textContent = t.contextHint; panel.appendChild(contextHint)
    position()
  }
  async function manage() {
    invalidate(); const gen = generation
    show('manage', t.manage); note(t.loading)
    // 先落完自己的学习批次再拉带持久化 ID 的词库，否则新词虽能补全却无法删除。
    await Promise.all([...learningWrites])
    if (disposed || gen !== generation) return
    try { await rpc('refresh') }
    catch (error) { if (!disposed && gen === generation) { show('notice'); note(error.message || t.error) }; return }
    if (!disposed && gen === generation) renderManagement()
  }
  function renderManagement() {
    show('manage', t.manage); clearArmed = false
    for (const name of ['project', 'user']) button(t[name], () => { scope = name; invalidate({ flush: false }); renderManagement() })
    note(t[scope])
    const learned = items.filter((x) => x.source === 'learned' && x.scope === scope && String(x.id || '').startsWith('learned:'))
    for (const item of learned.slice(0, 100)) {
      const row = doc.createElement('div'); row.textContent = item.text; panel.appendChild(row)
      button(t.remove, async () => { const gen = generation; await rpc('delete', { id: item.id }); if (!disposed && gen === generation) { items = items.filter((x) => x.id !== item.id); renderManagement() } }, row)
    }
    if (!learned.length) note(t.empty)
    button(t.clear, async (ev) => {
      if (!clearArmed) { clearArmed = true; ev.currentTarget.textContent = t.confirm; return }
      const gen = generation, targetScope = scope
      await rpc('clear', { scope: targetScope }); if (!disposed && gen === generation) { items = items.filter((x) => x.source !== 'learned' || x.scope !== targetScope); renderManagement() }
    })
    position()
  }
  const contextMenu = async (e) => {
    if (disposed || !config.writable || composing) return
    e.preventDefault(); invalidate(); const gen = generation, point = { x: e.clientX, y: e.clientY }
    // The worker suppressed Writer's own popup for exactly the selections it
    // reports here (#601), so this menu never has to close a native one.
    const ctx = await execute('get_context_menu_context', { radius: 160 }).catch(() => null)
    if (disposed || gen !== generation || !ctx?.success || !ctx.selectedText || !ctx.token) return
    // This HTML menu now owns keyboard dismissal; returning focus alone keeps
    // Escape usable without reporting a document-caret movement on mouseup.
    focus()
    show('context', ctx.selectedText, point)
    const recommended = classifySelectionLookup(ctx.selectedText)
    const resolvedLawText = resolveSelectionLookupText(ctx.selectedText, ctx.before, 'LAW')
    const known = items.find((x) => x.text === ctx.selectedText || (recommended === 'LAW' && x.text === resolvedLawText))
    const lookupContext = { token: ctx.token, point, selection: !!ctx.selectedText }
    if (known?.entityId || known?.hasDetail) button(t.detail, () => detailRequest('detail', { entityId: known.entityId, id: known.id }, lookupContext))
    // Only a complete selection is classified. Unknown or mixed text keeps a
    // compact manual route; opening it never issues a lookup request.
    const queries = [['COMPANY', 'company'], ['LAW', 'law'], ['CASE', 'case']]
    const addQuery = ([kind, label], parent = panel) => {
      const lookupText = kind === 'LAW' ? resolvedLawText : ctx.selectedText
      const action = button(t[label], () => detailRequest('lookup', { kind, text: lookupText }, lookupContext), parent)
      action.className = 'awd-wa-query'
      if (kind === recommended) action.classList.add('awd-wa-query-primary')
    }
    if (recommended) addQuery(queries.find(([kind]) => kind === recommended))
    const more = button(recommended ? t.otherQueries : t.query, () => {
      const expanded = more.getAttribute('aria-expanded') !== 'true'
      more.setAttribute('aria-expanded', String(expanded))
      alternatives.hidden = !expanded
      if (expanded && !alternatives.childElementCount) {
        queries.filter(([kind]) => kind !== recommended).forEach(query => addQuery(query, alternatives))
      }
      position(point)
    })
    more.className = 'awd-wa-query awd-wa-query-more'
    more.setAttribute('aria-expanded', 'false')
    const alternatives = doc.createElement('div')
    alternatives.id = listId + '-queries'; alternatives.hidden = true
    more.setAttribute('aria-controls', alternatives.id); panel.appendChild(alternatives)
    const notice = doc.createElement('small'); notice.className = 'awd-wa-query-notice'; notice.textContent = t.lookup; panel.appendChild(notice)
    const reviseForm = doc.createElement('div')
    reviseForm.className = 'awd-wa-revise-form'
    reviseForm.hidden = true
    const reviseInput = doc.createElement('input')
    reviseInput.type = 'text'
    reviseInput.className = 'awd-wa-revise-input'
    reviseInput.placeholder = t.revisePlaceholder
    reviseInput.setAttribute('aria-label', t.revisePlaceholder)
    const submitRevise = async () => {
      const instruction = reviseInput.value.trim()
      if (!instruction) { reviseInput.focus(); return }
      const selectedText = ctx.selectedText
      invalidate()
      focus()
      try { await rpc('revise', { text: selectedText, instruction }) } catch { /* host reports UI state */ }
    }
    reviseInput.addEventListener('keydown', (ev) => {
      if (ev.isComposing || ev.keyCode === 229) return
      if (ev.key === 'Enter') {
        ev.preventDefault()
        ev.stopPropagation()
        submitRevise()
      } else if (ev.key !== 'Escape') {
        ev.stopPropagation()
      }
    })
    const reviseSubmit = button(t.reviseSubmit, submitRevise, reviseForm)
    reviseSubmit.className = 'awd-wa-revise-submit'
    reviseForm.insertBefore(reviseInput, reviseSubmit)
    const reviseToggle = button(t.revise, () => {
      const expanded = reviseToggle.getAttribute('aria-expanded') !== 'true'
      reviseToggle.setAttribute('aria-expanded', String(expanded))
      reviseForm.hidden = !expanded
      position(point)
      if (expanded) reviseInput.focus()
      else focus()
    })
    reviseToggle.className = 'awd-wa-revise-toggle'
    reviseToggle.setAttribute('aria-expanded', 'false')
    panel.appendChild(reviseForm)
    position(point)
  }
  const startComposition = () => { composing = true; invalidate({ flush: false }) }
  const endComposition = () => { composing = false }
  const moved = () => { localSuppressed = false; invalidate() }
  const cursorMoved = (event) => {
    // committed() invalidates and schedules after the text has reached the engine.
    if (event?.reason === 'commit') return
    localSuppressed = false
    invalidate({ flush: false })
    // Reading and moving the caret never request automatic suggestions.
  }
  // 设置面板不吃失焦：它的入口在宿主工具栏上（dev-board#755），点那颗按钮的同时
  // 客体这边的输入框就失焦了，跨进程的失焦通知与开合指令谁先到没有保证——照旧
  // invalidate 的话，面板会「闪一下就没了」。候选列表与右键卡片仍然吃失焦：它们
  // 钉着光标，焦点走了就不该再留在画布上。
  const blur = (e) => { if (panelOpen) return; if (!root.contains(e.relatedTarget || doc.activeElement)) invalidate() }
  const refreshOnFocus = () => {
    if (disposed || !config.writable || !config.session || Date.now() - lastRefreshAt < 30000) return
    lastRefreshAt = Date.now()
    rpc('refresh').catch(() => {})
  }
  const pointer = (e) => { if (!root.contains(e.target)) invalidate() }
  const panelKeydown = (e) => { if (e.key === 'Escape') { e.preventDefault(); dismiss(); focus() } }
  const resized = () => {
    if (panel.hidden) return
    position(panelPoint)
    if (mode === 'suggest') syncActiveChoice()
  }
  view.addEventListener('resize', resized)
  input.addEventListener('compositionstart', startComposition)
  input.addEventListener('compositionend', endComposition)
  input.addEventListener('blur', blur)
  input.addEventListener('focus', refreshOnFocus)
  canvas.addEventListener('mousedown', moved)
  canvas.addEventListener('wheel', moved, { passive: true })
  canvas.addEventListener('contextmenu', contextMenu)
  input.addEventListener('contextmenu', contextMenu)
  doc.addEventListener('mousedown', pointer, true)
  root.addEventListener('keydown', panelKeydown)
  const otherSheetOpened = (e) => { if (e.detail?.owner !== 'completion' && SETTINGS_MODES.includes(mode)) invalidate() }
  doc.addEventListener(EDITOR_SHEET_EVENT, otherSheetOpened)
  report()
  return { committed, keydown, invalidate, cursorMoved, reposition: resized,
    destroy() {
      if (disposed) return
      invalidate(); disposed = true; clearTimeout(timer); clearTimeout(localTimer); clearTimeout(learningTimer); unsub()
      for (const p of pending.values()) { clearTimeout(p.timeout); p.reject(new Error(t.stale)) }; pending.clear()
      input.removeEventListener('compositionstart', startComposition); input.removeEventListener('compositionend', endComposition); input.removeEventListener('blur', blur)
      input.removeEventListener('focus', refreshOnFocus)
      doc.removeEventListener(EDITOR_SHEET_EVENT, otherSheetOpened)
      canvas.removeEventListener('mousedown', moved); canvas.removeEventListener('wheel', moved); canvas.removeEventListener('contextmenu', contextMenu); input.removeEventListener('contextmenu', contextMenu); doc.removeEventListener('mousedown', pointer, true)
      view.removeEventListener('resize', resized)
      root.remove(); style.remove()
      for (const [name, value] of Object.entries(inputAttributes)) { if (value == null) input.removeAttribute(name); else input.setAttribute(name, value) }
    },
  }
}
