// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Framing calls (US office only; dev-board#2069 B3b, ported from feat/aifirm-us-framing): a founder books a lawyer before
// any drafting. A booked slot goes on the lawyer's calendar in the app as a MEETING by itself (once, in the project the
// lawyer chose for framing calls) with a message-centre notice. Here the lawyer reads an AI pre-call brief, confirms a
// time when the client only proposed some, lets AI turn the call notes into a framework memo and a document plan, sends
// the plan to the client, and has AI check each document drafted from it against the framework.
// Loaded by matters.js through window.AIF_FRAMING; a build without this file simply has no "Framing calls" tab.
(function () {
  'use strict'
  const $ = (id) => document.getElementById(id)
  const F = { list: [], selected: null, detail: null, catalog: null, brief: {}, briefRun: {}, review: {}, busy: '', draft: {}, cal: null, projects: null, calErr: {} }
  // Unsaved work per matter (notes, memo, ticked documents, consent): the desk's 30-second refresh redraws the
  // detail, so every field writes here as it changes and is restored from here on render. Cleared once sent.
  const draftOf = (id) => (F.draft[id] = F.draft[id] || {})
  let D // matters.js: { call, t, h, E, toast, fail, S, setFramingCount, openMatter }
  const t = (k, v) => D.t('fr.' + k, v)
  const h = (...a) => D.h(...a)

  const isFraming = (m) => m && m.consult && m.consult.kind === 'framing'
  const stage = (c) => (c.framework ? 'planned' : c.status === 'scheduled' ? 'scheduled' : 'requested')
  const when = (iso) => { try { return new Date(iso).toLocaleString((D && D.E.locale && D.E.locale()) || undefined, { weekday: 'short', month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit' }) } catch { return iso } }
  const esc = (s) => String(s || '').replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c])
  // AI text → safe HTML: escape first, then bold, list items and paragraphs.
  // A paragraph may mix text lines and list items ('Agenda (20 minutes):' then bullets):
  // consecutive list lines become one <ul>, the other lines stay a paragraph (#2157).
  const LIST_ITEM = /^\s*(?:[-*•]|\d+[.)])\s+/
  function md(s) {
    return esc(s).replace(/\*\*(.+?)\*\*/g, '<b>$1</b>').split(/\n{2,}/).map((p) => {
      const runs = []
      for (const line of p.split('\n')) {
        if (!line.trim()) continue
        const item = LIST_ITEM.test(line), last = runs[runs.length - 1]
        if (last && last.item === item) last.lines.push(line)
        else runs.push({ item, lines: [line] })
      }
      return runs.map((r) => (r.item
        ? '<ul>' + r.lines.map((l) => '<li>' + l.replace(LIST_ITEM, '') + '</li>').join('') + '</ul>'
        : '<p>' + r.lines.join('<br>') + '</p>')).join('')
    }).join('')
  }
  const aiText = (el, text) => { el.innerHTML = md(text) }
  const ai = (prompt, purpose) => awd.ai.request(prompt, { purpose, timeoutMs: 120000, system: (awd.brandText || String)('You assist a US-licensed startup lawyer inside [[brand]]. ')
    + 'Be concise, practical and accurate; never invent facts about the client. Answer in the language of the lawyer\'s interface: ' + (document.documentElement.lang || 'en') + '.' })

  async function catalog() {
    if (F.catalog) return F.catalog
    try { const c = await D.call('svConfig'); F.catalog = (c && c.templates) || [] } catch { F.catalog = [] }
    return F.catalog
  }
  const docTitle = (id) => { const x = (F.catalog || []).find((c) => c.id === id); return x ? D.E.pick(x.title) : id }

  async function refresh() {
    if (!D || D.S.office !== 'sv') return
    try {
      const r = await D.call('matters', { all: '1' })
      F.list = ((r && r.matters) || []).filter(isFraming)
      D.setFramingCount(F.list.filter((m) => stage(m.consult) !== 'planned').length)
      await syncCalendar()
      renderList()
      if (F.selected) await open(F.selected, true)
    } catch (e) { D.fail(e, 'panel.error.load') }
  }

  function renderList() {
    const el = $('fr-list')
    if (!F.list.length) {
      el.replaceChildren(h('div', { class: 'awd-empty' }, h('p', { class: 'awd-empty-title' }, t('emptyTitle')), h('p', { class: 'awd-empty-desc' }, t('emptyDesc'))))
      $('fr-detail').replaceChildren(h('div', { class: 'awd-empty' }, h('p', { class: 'awd-empty-desc' }, t('select'))))
      return
    }
    // Nothing chosen yet: open the first call, so the detail pane is never an empty box (#2069 screening).
    if (!F.selected || !F.list.some((m) => m.id === F.selected)) F.selected = F.list[0].id // refresh() then opens it
    const badge = { requested: 'awd-badge-danger', scheduled: 'awd-badge-accent', planned: 'awd-badge-success' }
    el.replaceChildren(...F.list.map((m) => {
      const c = m.consult, st = stage(c)
      return h('button', { type: 'button', role: 'option', 'aria-selected': String(F.selected === m.id), class: 'lead' + (F.selected === m.id ? ' is-active' : ''), on: { click: () => open(m.id) } },
        h('div', { class: 'top' }, h('span', { class: 'awd-badge ' + badge[st] }, t('stage.' + st)), h('span', { class: 'name' }, c.name || m.company || '—'), h('span', { class: 'when' }, c.scheduledAt ? when(c.scheduledAt) : '')),
        h('div', { class: 'desc muted' }, c.topic || c.note || ''))
    }))
  }

  async function open(id, quiet) {
    F.selected = id
    if (!quiet) renderList()
    try {
      F.detail = await D.call('matter', { id })
      await catalog()
      renderDetail()
    } catch (e) { D.fail(e) }
  }

  function section(title, ...body) { return h('div', { class: 'section' }, h('h3', {}, title), ...body) }

  function renderDetail() {
    const m = F.detail, c = m && m.consult
    if (!c) return
    const st = stage(c)
    $('fr-detail').replaceChildren(...[
      h('div', { class: 'section' },
        h('h2', {}, c.name || '—'),
        h('div', { class: 'muted' }, [c.email, c.phone].filter(Boolean).join(' · ')),
        h('p', {}, c.topic || c.note || ''),
        h('div', { class: 'tags' },
          h('span', { class: 'awd-badge' }, t('stage.' + st)))),
      briefSection(m),
      st === 'requested' ? scheduleSection(m) : scheduledSection(m),
      st !== 'requested' ? callSection(m) : null,
      c.framework ? reviewSection(m) : null].filter(Boolean))
    syncPrimary()
  }

  // One primary action at a time, as on the matter view: confirm the time -> prepare the brief -> AI plan from the notes ->
  // send the plan. Once the plan is sent nothing is primary. Re-run whenever a step's input changes.
  function syncPrimary() {
    const box = $('fr-detail'), c = F.detail && F.detail.consult
    if (!c) return
    const q = (step) => box.querySelector(`[data-step="${step}"]`)
    const notes = box.querySelector('textarea.notes'), memo = box.querySelector('textarea.memo')
    const next = q('confirm') ? 'confirm'
      : c.framework ? ''
        : memo && memo.value.trim() ? 'send'
          : (notes && notes.value.trim()) || F.brief[F.detail.id] ? 'generate' : 'brief'
    box.querySelectorAll('[data-step]').forEach((b) => b.classList.toggle('awd-btn-primary', b.dataset.step === next))
  }

  // ---- 1. AI pre-call brief ----
  // The request lives in F.briefRun (one per matter), not in the section: the desk's 30-second refresh redraws the
  // detail while a paid brief is being prepared, so the redrawn section shows the progress, the result lands in
  // whichever section is on screen when it arrives, and a second request is never sent while one is in flight.
  function briefSection(m) {
    const c = m.consult, out = h('div', { class: 'ai-out', 'data-brief': m.id })
    const btn = h('button', { type: 'button', class: 'awd-btn awd-btn-sm', 'data-step': 'brief', 'data-brief': m.id, on: { click: () => {
      if (F.briefRun[m.id]) return
      F.briefRun[m.id] = (async () => {
        const docs = (await catalog()).map((x) => `[[${x.id}]]: ${D.E.pick(x.title)}`).join('\n')
        return ai(`A founder booked a framing call before any drafting.\nTheir words: "${c.topic || c.note || ''}"\nFacts on file: ${JSON.stringify(m.facts || {})}\n\nWrite a pre-call brief: (1) the situation in two lines, (2) a 20-minute agenda, (3) the questions to ask, (4) the likely documents, chosen only from this catalogue and written exactly as their [[id]] marker:\n${docs}`, 'aifirm-framing-brief')
      })()
      paintBrief(m.id)
      F.briefRun[m.id].then((text) => { F.brief[m.id] = text }, (e) => D.fail(e))
        .finally(() => { delete F.briefRun[m.id]; paintBrief(m.id); syncPrimary() })
    } } })
    const sec = section(t('briefTitle'), btn, out)
    paintBrief(m.id, sec)
    return sec
  }
  // Paints the brief of matter `id` into the section on screen (or `root`, a section not yet attached).
  function paintBrief(id, root) {
    const box = root || $('fr-detail'), sel = (k) => box && [...box.querySelectorAll(k + '[data-brief]')].find((e) => e.dataset.brief === id)
    const out = sel('div'), btn = sel('button')
    if (!out || !btn) return
    btn.disabled = !!F.briefRun[id]
    btn.textContent = t(F.brief[id] ? 'briefAgain' : 'brief')
    if (F.briefRun[id]) out.textContent = t('thinking')
    else if (F.brief[id]) aiText(out, briefDocs(F.brief[id]))
    else out.textContent = ''
  }
  // Catalogue ids in the brief read as document names (EN/ZH); an id the catalogue does not know is dropped, never shown.
  function briefDocs(text) {
    const byId = new Map((F.catalog || []).map((x) => [x.id, D.E.pick(x.title)]))
    const ID = /`?\[\[\s*([^\]\n]+?)\s*\]\]`?|`([a-z0-9]+(?:[-_][a-z0-9]+)+)`|\b([a-z0-9]+(?:[-_][a-z0-9]+)+)\b/g
    const name = (s, a, b, c) => { const id = a || b || c; return byId.has(id) ? byId.get(id) : (a || b) ? '' : s }
    return text.split('\n').map((line) => {
      const item = line.match(/^(\s*(?:[-*•]|\d+[.)])\s+)(.*)$/)
      // A list item that is only an unknown id (optionally with a description) is dropped whole.
      if (item) {
        const head = item[2].match(/^(?:\*\*)?`?(?:\[\[\s*([^\]\n]+?)\s*\]\]|([a-z0-9]+(?:[-_][a-z0-9]+)+))`?(?:\*\*)?\s*(?:$|[:—–]|\s-\s|\()/)
        if (head && !byId.has(head[1] || head[2]) && (head[1] || /-/.test(head[2]) && /^[a-z0-9-]+$/.test(head[2]) && (F.catalog || []).length)) return null
      }
      let s = line.replace(ID, name)
      if (s !== line) s = s.replace(/[ \t]{2,}/g, ' ').replace(/\s+([,.;:])/g, '$1')
      return item && !s.replace(/^\s*(?:[-*•]|\d+[.)])\s*/, '').replace(/[\s,.;:*`—–-]/g, '') ? null : s
    }).filter((l) => l !== null).join('\n')
  }

  // ---- 2. Confirm a time when the client only proposed some (a booked slot arrives already scheduled) ----
  function scheduleSection(m) {
    const c = m.consult
    const radios = (c.slots || []).map((s, i) => h('label', { class: 'slot' }, h('input', { type: 'radio', name: 'fr-slot', value: s, checked: i === 0 }), h('span', {}, when(s))))
    const link = h('input', { class: 'awd-input', type: 'url', placeholder: 'https://' })
    const btn = h('button', { type: 'button', class: 'awd-btn', 'data-step': 'confirm', on: { click: async () => {
      const slot = (document.querySelector('input[name="fr-slot"]:checked') || {}).value
      if (!slot) return
      if (link.value && !/^https:\/\/\S+$/.test(link.value)) { D.toast(t('badLink')); return }
      btn.disabled = true
      try {
        await D.call('matterConsult', { id: m.id, status: 'scheduled', scheduledAt: slot, link: link.value || '' })
        D.toast(t('scheduledToast'))
        await refresh() // the calendar sync below adds the meeting
      } catch (e) { D.fail(e) } finally { btn.disabled = false }
    } } }, t('confirm'))
    return section(t('timesTitle'), h('div', { class: 'slots' }, ...radios), h('label', {}, t('link'), link), btn)
  }
  function scheduledSection(m) {
    const c = m.consult
    return section(t('scheduledTitle'), h('p', {}, when(c.scheduledAt)), calendarBlock(m),
      c.link ? h('a', { class: 'awd-btn awd-btn-sm', href: c.link, target: '_blank', rel: 'noopener' }, t('join')) : null)
  }

  // ---- Calendar: each scheduled call goes on the lawyer's calendar in the app once, as a MEETING, with a notice ----
  // The project is the lawyer's one-time choice (plugin storage). A call is keyed by matter and time: a moved call gets a
  // new meeting, and the desk's refresh never adds a second one. Nothing is written before the lawyer picks a project.
  const callKey = (m) => m.id + '@' + m.consult.scheduledAt
  async function projects() {
    if (F.projects) return F.projects
    try {
      const ps = await awd.services.request('calendar', 'projects', {})
      F.projects = (Array.isArray(ps) ? ps : (ps && ps.data) || []).filter((p) => p.myRole !== 'VIEWER')
    } catch { F.projects = [] }
    return F.projects
  }
  async function syncCalendar() {
    if (!F.cal) { try { F.cal = (await awd.storage.get('frCalendar')) || null } catch { /* */ } F.cal = { project: '', done: {}, ...(F.cal || {}) } }
    let changed = false
    for (const m of F.list.filter((x) => x.consult.status === 'scheduled' && x.consult.scheduledAt)) {
      const k = callKey(m), c = m.consult, rec = F.cal.done[k] || {}
      if (F.cal.project && !rec.task && !rec.unsure) {
        try {
          const d = new Date(c.scheduledAt), pad = (n) => String(n).padStart(2, '0')
          const task = await awd.services.request('calendar', 'create', { data: { projectId: F.cal.project, type: 'MEETING', title: t('taskTitle', { name: c.name || '' }),
            dueDate: `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`, dueTime: `${pad(d.getHours())}:${pad(d.getMinutes())}`, remindBefore: 30,
            notes: [c.topic, [c.email, c.phone].filter(Boolean).join(' · '), c.link].filter(Boolean).join('\n') } })
          rec.task = String((task && (task.id || (task.data && task.data.id))) || 'yes'); rec.project = F.cal.project; delete F.calErr[k]; changed = true
        } catch (e) {
          F.calErr[k] = (e && (e.message || e.code)) || 'error'
          if (e && e.code === 'maintenance') break // the next refresh tries again
          // May be on the calendar already: kept with the call, so no refresh adds a second one until the lawyer asks.
          if (e && e.code === 'maybe_processed') { rec.unsure = F.calErr[k]; changed = true }
        }
      }
      if (!rec.notified && awd.notifications) {
        try {
          await awd.notifications.publish({ eventKey: 'framing/' + k, title: t('notifyTitle', { name: c.name || '' }), body: t('notifyBody', { time: when(c.scheduledAt) }) + ' ' + t(rec.task ? 'notifyCal' : 'notifyNoCal') })
          rec.notified = 1; changed = true
        } catch { /* the host has no message centre: the tab count still shows it */ }
      }
      if (Object.keys(rec).length) F.cal.done[k] = rec
    }
    if (changed) await awd.storage.set('frCalendar', F.cal).catch(() => {})
  }
  function calendarBlock(m) {
    const k = callKey(m), rec = (F.cal && F.cal.done[k]) || {}, failed = F.calErr[k] || rec.unsure
    if (rec.task) {
      const name = h('span', {}, '')
      projects().then((ps) => { const p = ps.find((x) => String(x.id) === String(rec.project)); name.textContent = t('calOn', { project: p ? p.name : '' }) })
      return h('div', { class: 'cal-on' }, h('span', { class: 'awd-badge awd-badge-success' }, '✓ ', name),
        h('button', { type: 'button', class: 'awd-btn awd-btn-xs', on: { click: () => awd.services.request('calendar', 'openProject', { projectId: rec.project }).catch((e) => D.fail(e)) } }, t('calOpen')))
    }
    // A project is chosen (and nothing failed): one quiet line, the picker only behind Change (#2069 screening).
    if (F.cal && F.cal.project && !failed && !F.calChange) {
      const name = h('span', {}, '')
      projects().then((ps) => { const p = ps.find((x) => String(x.id) === String(F.cal.project)); name.textContent = t('calOn', { project: p ? p.name : '' }) })
      return h('div', { class: 'cal-on quiet muted' }, name, ' · ', h('button', { type: 'button', class: 'link-btn', on: { click: () => { F.calChange = true; renderDetail() } } }, t('calChange')))
    }
    const sel = h('select', { class: 'awd-select' })
    const use = h('button', { type: 'button', class: 'awd-btn awd-btn-sm', disabled: true, on: { click: async () => {
      use.disabled = true
      delete rec.unsure
      F.cal.project = sel.value; F.calChange = false; await awd.storage.set('frCalendar', F.cal).catch(() => {})
      await syncCalendar(); renderDetail()
    } } }, t('calUse'))
    const box = h('div', { class: 'cal-pick' }, failed ? h('div', { class: 'awd-notice awd-notice-warning' }, t('calFailed', { reason: failed })) : h('p', { class: 'muted' }, t('calNone')),
      h('label', {}, t('calPick'), sel), use)
    projects().then((ps) => {
      if (!ps.length) { box.replaceChildren(h('p', { class: 'muted' }, t('calNoProjects'))); return }
      sel.replaceChildren(...ps.map((p) => h('option', { value: p.id, selected: String(p.id) === String(F.cal.project) }, p.name)))
      use.disabled = false
    })
    return box
  }

  // ---- 3. After the call: AI turns the notes into a framework and a plan ----
  function callSection(m) {
    const c = m.consult
    const dr = draftOf(m.id)
    const notes = h('textarea', { class: 'awd-input notes', rows: 7, placeholder: t('notesHint'), on: { input: () => { dr.notes = notes.value; syncPrimary() } } })
    notes.value = dr.notes ?? ''
    // The memo is markdown (the client page renders it): the lawyer sees it rendered, and edits the text on demand.
    const preview = h('div', { class: 'memo-preview' })
    const memo = h('textarea', { class: 'awd-input memo', rows: 9, hidden: !dr.editing, on: { input: () => { dr.memo = memo.value; aiText(preview, memo.value); syncPrimary() } } })
    const editBtn = h('button', { type: 'button', class: 'awd-btn awd-btn-xs', hidden: Boolean(dr.editing), on: { click: () => { dr.editing = true; memo.hidden = false; editBtn.hidden = true; memo.focus() } } }, D.t('action.edit'))
    const docs = h('div', { class: 'docs', on: { change: () => { dr.docs = [...docs.querySelectorAll('input:checked')].map((x) => x.value) } } })
    const fill = (fw) => {
      memo.value = (fw && fw.memo) || ''
      aiText(preview, memo.value)
      plan.hidden = !memo.value.trim()
      const chosen = new Set((fw && fw.documents) || [])
      docs.replaceChildren(...(F.catalog || []).map((x) => h('label', { class: 'fr-doc' }, h('input', { type: 'checkbox', value: x.id, checked: chosen.has(x.id) }), h('span', {}, D.E.pick(x.title)))))
    }
    const plan = h('div', { class: 'section' })
    const saved = c.framework ? { memo: c.framework.memo, documents: c.framework.documents.map((d) => d.id || d) } : null
    fill({ memo: dr.memo ?? (saved && saved.memo), documents: dr.docs ?? (saved && saved.documents) })
    const gen = h('button', { type: 'button', class: 'awd-btn awd-btn-sm', 'data-step': 'generate', on: { click: async () => {
      if (notes.value.trim().length < 20) { D.toast(t('notesNeeded')); return }
      gen.disabled = true
      try {
        const list = F.catalog.map((x) => `${x.id}: ${D.E.pick(x.title)}`).join('\n')
        const raw = await ai(`From this framing call with a founder, write the agreed framework and choose the documents to prepare.\nClient's request: "${c.topic || ''}"\nCall notes / transcript:\n${notes.value.slice(0, 12000)}\n\nReturn only JSON: {"memo": "<the framework in 3-8 short bold-labelled lines, e.g. **Seed round:** ...>", "documents": ["<ids, 1 to 5, only from this catalogue>"]}\nCatalogue:\n${list}`, 'aifirm-framing-plan')
        const j = JSON.parse(String(raw).slice(String(raw).indexOf('{'), String(raw).lastIndexOf('}') + 1))
        dr.memo = j.memo; dr.docs = (j.documents || []).filter((id) => F.catalog.some((x) => x.id === id))
        fill({ memo: dr.memo, documents: dr.docs }); syncPrimary()
      } catch (e) { D.toast(t('aiFailed')) } finally { gen.disabled = false }
    } } }, t('generate'))
    const send = h('button', { type: 'button', class: 'awd-btn', 'data-step': 'send', on: { click: async () => {
      const documents = [...docs.querySelectorAll('input:checked')].map((x) => x.value)
      if (memo.value.trim().length < 20 || !documents.length) { D.toast(t('planNeeded')); return }
      send.disabled = true
      try { await D.call('matterConsult', { id: m.id, status: 'done', framework: { memo: memo.value.trim(), documents } }); delete F.draft[m.id]; D.toast(t('planSent')); await refresh() } catch (e) { D.fail(e) } finally { send.disabled = false }
    } } }, t(c.framework ? 'planUpdate' : 'planSend'))
    plan.replaceChildren(h('h3', {}, t('planTitle')), preview, h('div', { class: 'row' }, editBtn), memo, h('div', { class: 'muted' }, t('docsLabel')), docs, send)
    return h('div', { class: 'call' },
      section(t('notesTitle'), notes, gen),
      plan)
  }

  // ---- 4. Each document drafted from the plan, checked against the framework ----
  function reviewSection(m) {
    const fw = m.consult.framework
    const started = fw.started || {}
    return section(t('reviewTitle'), h('ol', { class: 'plan' }, ...fw.documents.map((d) => {
      const id = d.id || d, child = started[id], out = h('div', { class: 'ai-out' })
      if (F.review[child]) aiText(out, F.review[child])
      const btn = child && h('button', { type: 'button', class: 'awd-btn awd-btn-xs', on: { click: async () => {
        btn.disabled = true; out.textContent = t('thinking')
        try {
          const cm = await D.call('matter', { id: child })
          const v = (cm.versions || [])[cm.versions.length - 1]
          if (!v) { out.textContent = t('noDraft'); return }
          F.review[child] = await ai(`Check this draft against the framework the lawyer agreed with the client. Start with a one-line bold verdict counting what you found, e.g. **1 mismatch, 1 point to confirm**, or **Consistent with the framework** only if there is no mismatch. Then list each mismatch or omission (quote the clause and give the agreed term), then anything to confirm with the client.\n\nFramework:\n${fw.memo}\n\nDraft (${docTitle(id)}):\n${String(v.markdown).slice(0, 30000)}`, 'aifirm-framing-review')
          aiText(out, F.review[child])
        } catch (e) { out.textContent = ''; D.fail(e) } finally { btn.disabled = false }
      } } }, t('check'))
      return h('li', {}, h('div', { class: 'row' }, h('span', {}, docTitle(id)),
        child ? h('span', { class: 'row' }, btn, h('button', { type: 'button', class: 'awd-btn awd-btn-xs', on: { click: () => D.openMatter(child) } }, t('openDraft'))) : h('span', { class: 'muted' }, t('notStarted'))), out)
    })))
  }

  window.AIF_FRAMING = {
    init(desk) { D = desk },
    refresh,
  }
})()
