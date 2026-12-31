// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 案源与投标面板：标讯案源 → 1-Click 自动准备投标 → 招标对照 / 审阅与缺口 → 生成 Word/PPT 与脱敏副本。
// 库、对照表、公告归档、报价计算、模板填充在插件 JAR（pitch_materials_action）；标讯走宿主 bidLeads。
(function () {
  'use strict';

  const rc = window.AWD_TR_CORE;
  const core = window.AWD_PITCH_CORE;
  const leadsCore = window.AWD_LEADS_CORE;
  const autoBid = window.AWD_AUTO_BID;
  const xlsx = window.AWD_TR_XLSX;
  const L10N = window.AWD_PITCH_L10N || {};
  const $ = (id) => document.getElementById(id);
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const TOOL = 'pitch_materials_action';

  let locale = 'zh-CN';
  function t(key, params) {
    const hit = (L10N[locale] || {})[key] ?? (L10N['en-US'] || {})[key] ?? (L10N['zh-CN'] || {})[key] ?? key;
    return (window.awd?.brandText || String)(String(hit)).replace(/\{(\w+)\}/g, (m, k) => (params && params[k] != null ? String(params[k]) : m));
  }

  const FIELDS = {
    credentials: [['title'], ['client'], ['clientAlias'], ['area'], ['year'], ['period'], ['amount'], ['role'], ['lawyers', 'list'], ['tags', 'list'], ['summary', 'textarea'],
      ['scopeOfWork', 'textarea'], ['highlights', 'textarea'], ['outcome', 'textarea']],
    lawyers: [['name'], ['title'], ['areas', 'list'], ['since'], ['education'], ['bio', 'textarea']],
    qualifications: [['name'], ['kind'], ['issuer'], ['year'], ['expires']],
    services: [['title'], ['area'], ['content', 'textarea-lg']],
    quotes: [['name'], ['note', 'textarea']]
  };
  const COLUMNS = {
    credentials: ['title', 'clientAlias', 'area', 'year', 'role', 'share'],
    lawyers: ['name', 'title', 'areas', 'since', 'share'],
    qualifications: ['name', 'kind', 'issuer', 'year'],
    services: ['title', 'area'],
    quotes: ['name']
  };

  const sep = () => (/^(zh|ja)/.test(locale) ? '、' : ', ');
  const sep2 = () => (/^(zh|ja)/.test(locale) ? '；' : '; ');
  const mask = (text) => core.maskClients(state.library, text, t('panel.lib.someClient'));

  const leadCache = leadsCore.createLeadCache(24 * 60 * 60 * 1000); // 搜索要付费：一天内重开直接看上次结果

  const state = {
    projectId: '', accountKey: 'local', tab: 'leads', section: 'credentials', filter: '',
    library: core.emptyLibrary(), libraryLoaded: false, editing: null, draft: null,
    files: [], knownFilePaths: new Set(),
    matrix: emptyMatrix(), tenderPath: '', busy: false, progress: '', cancelled: false, cancellable: false,
    selection: null, quoteId: '', quotePreview: null,
    gen: { client: '', project: '', word: 'sample', ppt: 'sample', outward: true, hideAmounts: false, includeMatrix: true },
    results: [], sensitive: {},
    prefs: { wordTemplate: 'sample', pptTemplate: 'sample', quoteId: '' },
    // 案源状态（全局可用，短缓存按账号与连接代次隔离防串读/防重复扣费）
    leads: {
      status: null, loading: false, items: [], ranked: [], total: 0, searchedOnce: false,
      keywordsInput: '', keywordsSource: 'auto', regionsInput: '', budgetMinInput: '', infoTypes: [],
      includeForecast: false,
      profileCache: null,
      projectsByLead: {}, activeLeadSourceUrl: '', droppedRfpPath: '', pendingManualUpdate: false,
      failedPendingJob: null,
      failedDroppedRfp: null,
      autoOpenAdjust: false,
      // 自动更新：见过并点过的价格、是否关闭、上次付费搜索的日期
      auto: {}, updatedAt: 0
    },
    // 律所云端共享
    cloud: { available: null, teams: [], me: '', error: '', mine: {} },
    shared: { loaded: false, entries: [], query: '' },
    draftSource: null, lawfirmOverview: null
  };

  let leadsGen = 0;
  let searchSeq = 0;
  let accountEpoch = 0;
  let lastConnectionKey = '';
  let lastStatusProbeAt = 0;

  const sKey = (name) => autoBid.acctStorageKey(state.accountKey, name);
  const connectionContext = () => ({
    provider: (state.leads.status && state.leads.status.provider) || '',
    connectionRevision: (state.leads.status && state.leads.status.connectionRevision) || ''
  });
  const connectionKeyOf = (st) => [
    st && st.available ? '1' : '0',
    (st && st.mode) || '',
    (st && st.provider) || '',
    (st && st.connectionRevision) || ''
  ].join('|');

  function invalidateLeadsCache(clearPersisted) {
    leadsGen++;
    searchSeq++;
    leadCache.clear();
    state.leads.items = [];
    state.leads.ranked = [];
    state.leads.total = 0;
    state.leads.searchedOnce = false;
    state.leads.loading = false;
    if (clearPersisted) autoBid.saveStorageJson(awd, sKey('bidLeadSearchCache'), null);
  }

  const combined = () => core.withShared(state.library, state.shared.entries);
  function emptyMatrix() { return { version: 1, tenderPath: '', tenderer: '', project: '', items: [], updatedAt: '' }; }

  // ---------- 小工具 ----------

  function el(tag, attrs, children) {
    const node = document.createElement(tag);
    Object.entries(attrs || {}).forEach(([k, v]) => {
      if (v == null || v === false) return;
      if (k === 'text') node.textContent = v;
      else if (k === 'className') node.className = v;
      else if (k === 'value') node.value = v;
      else if (k === 'checked') node.checked = !!v;
      else if (k.startsWith('on')) node.addEventListener(k.slice(2), v);
      else node.setAttribute(k, v === true ? '' : v);
    });
    (children || []).forEach((c) => c && node.appendChild(typeof c === 'string' ? document.createTextNode(c) : c));
    return node;
  }

  const btn = (label, onclick, cls, extra) => el('button', Object.assign({ type: 'button', className: 'awd-btn awd-btn-sm ' + (cls || ''), text: label, onclick, disabled: state.busy }, extra || {}));

  function notice(message, kind) {
    const box = $('notice');
    box.textContent = message || '';
    box.dataset.kind = kind || '';
    box.hidden = !message;
  }

  function confirmBar(message, actions) {
    const box = $('confirm');
    box.textContent = '';
    if (!message) { box.hidden = true; return; }
    box.appendChild(el('span', { text: message }));
    actions.forEach(([label, fn, cls]) => box.appendChild(btn(label, () => { confirmBar(''); fn(); }, cls)));
    box.hidden = false;
  }

  function errText(e) {
    if (e && e.code === 'pending_persist_failed') return t('panel.auto.persistFailed');
    if (e && ['price_not_shown', 'price_unavailable'].includes(e.code)) return t('panel.err.' + e.code);
    if (e && e.noBody) return t('panel.err.notice_empty');
    if (e && e.causeCode) {
      const step = t('panel.err.' + e.pitchCode);
      const why = errText({ code: e.causeCode, message: ' ' }).trim();
      return why && e.pitchCode !== 'click_again' ? step + ' ' + why : step;
    }
    if (e && e.code === 'NO_CREDITS') return t('panel.leads.errNoCredits');
    if (e && e.code === 'SERVICE_DISABLED') return t('panel.leads.errServiceDisabled');
    if (e && (e.code === 'NOT_CONNECTED' || e.code === 'UNAUTHORIZED')) return t('panel.leads.errNotConnected');
    if (e && e.code === 'BUDGET_EXCEEDED') return t('panel.leads.errBudgetExceeded');
    if (e && e.code === 'UPSTREAM_FAILED') return t('panel.leads.errUpstream');
    if (e && e.code === 'unknown_method') return t('panel.err.upgrade');
    if (e && e.code === 'permission_denied') return t('panel.err.permission');
    if (e && e.code === 'cancelled') return t('panel.err.cancelled');
    if (e && e.pitchCode) {
      const key = 'panel.err.' + e.pitchCode;
      const msg = t(key, { detail: e.detail || '' });
      return msg === key ? t('panel.err.generic') : msg;
    }
    return (e && e.message) || t('panel.err.generic');
  }

  async function tool(action, params) {
    const output = await awd.tools.invoke(TOOL, { action, json: JSON.stringify(Object.assign({ lang: locale }, params || {})) });
    let res;
    try { res = JSON.parse(output); } catch (e) { throw Object.assign(new Error('bad'), { pitchCode: 'failed' }); }
    if (!res || res.success !== true) throw Object.assign(new Error(res && res.code), { pitchCode: (res && res.code) || 'failed', detail: res && res.detail });
    return res.data;
  }

  async function cloud(action, params) {
    return awd.lawfirm.request(action, params || {});
  }

  async function probeCloud() {
    try {
      const ctx = await cloud('pitch.context');
      const teams = ((ctx && ctx.teams) || []).map((tm, i) => {
        const id = String(tm && typeof tm === 'object' ? tm.id : tm);
        const name = tm && typeof tm === 'object' && tm.name ? String(tm.name) : '';
        return { id, name, label: name || t('panel.share.teamN', { n: i + 1 }) };
      });
      state.cloud = Object.assign(state.cloud, { available: true, teams, me: (ctx && ctx.name) || '', error: '' });
      const mine = await cloud('pitch.mine');
      state.cloud.mine = Object.fromEntries(((mine && mine.entries) || []).map((e) => [e.id, e]));
    } catch (e) {
      state.cloud = Object.assign(state.cloud, { available: false, error: errText(e) });
    }
  }

  async function syncShare(section, item, before) {
    const now = core.shareOf(item);
    const prev = core.shareOf(before);
    if (now.scope === 'private') {
      if (!prev.cloudId) return item;
      await cloud('pitch.withdraw', { id: prev.cloudId });
      return Object.assign({}, item, { share: { scope: 'private' } });
    }
    if (state.cloud.available !== true) throw new Error(t('panel.share.unavailable'));
    const params = { localId: item.id, kind: section === 'credentials' ? 'credential' : 'lawyer', scope: now.scope,
      teams: now.scope === 'team' ? now.teams : [], includeClient: section === 'credentials' && now.includeClient,
      payload: core.sharePayload(section, item, now.includeClient) };
    if (prev.cloudId && prev.version != null) params.expectedVersion = prev.version;
    const res = await cloud('pitch.share', params);
    return Object.assign({}, item, { share: Object.assign({}, now, { cloudId: res.id, version: res.version }) });
  }

  async function run(work) {
    if (state.busy) return;
    state.busy = true;
    state.cancelled = false;
    render();
    try { await work(); } catch (e) { notice(errText(e), 'error'); } finally {
      state.busy = false;
      state.progress = '';
      render();
    }
  }

  // ---------- 偏好与本地缓存（按账号分区） ----------

  async function loadPreferences() {
    leadCache.clear();
    const prefs = await autoBid.readStorageJson(awd, sKey('pitchPrefs'), {});
    if (prefs && typeof prefs === 'object') {
      state.prefs = Object.assign({ wordTemplate: 'sample', pptTemplate: 'sample', quoteId: '' }, prefs);
      state.gen.word = state.prefs.wordTemplate || 'sample';
      state.gen.ppt = state.prefs.pptTemplate || 'sample';
      if (state.prefs.quoteId) state.quoteId = state.prefs.quoteId;
    }
    const auto = await autoBid.readStorageJson(awd, sKey('bidLeadAuto'), {});
    state.leads.auto = auto && typeof auto === 'object' ? auto : {};
    const leadMap = await autoBid.readStorageJson(awd, sKey('bidLeadProjects'), {});
    state.leads.projectsByLead = leadMap && typeof leadMap === 'object' ? leadMap : {};
    syncActiveLeadSourceUrl();
    const cached = await autoBid.readStorageJson(awd, sKey('bidLeadSearchCache'), null);
    if (cached && typeof cached === 'object') {
      Object.entries(cached).forEach(([k, v]) => {
        if (v && v.value && typeof v.at === 'number') {
          try { leadCache.set(k, v.value, v.at); } catch (e) { /* ignore stale key */ }
        }
      });
    }
  }

  function hasActiveLeadProject() {
    if (!state.projectId) return false;
    return Object.values(state.leads.projectsByLead || {}).some((m) => m && String(m.projectId) === String(state.projectId));
  }

  function syncActiveLeadSourceUrl() {
    state.leads.activeLeadSourceUrl = '';
    if (!state.projectId) return;
    const hit = Object.values(state.leads.projectsByLead || {}).find((m) => m && String(m.projectId) === String(state.projectId));
    if (hit && hit.sourceUrl) state.leads.activeLeadSourceUrl = leadsCore.sanitizeHttpsUrl(hit.sourceUrl);
  }

  /** 这个项目的公告查过、没有正文，也还没写出别的：重开面板后照样说明，不再收费。 */
  function noBodyJob() {
    if (!state.projectId || state.matrix.items.length || state.results.length) return null;
    const hit = Object.entries(state.leads.projectsByLead || {}).find(([, m]) => m && m.noBody && String(m.projectId) === String(state.projectId));
    return hit ? { lead: { leadId: hit[0], title: hit[1].title, sourceUrl: hit[1].sourceUrl }, projectId: state.projectId, status: 'failed', pitchCode: 'detail_missing', noBody: true } : null;
  }

  function persistTemplatePrefs() {
    state.prefs = { wordTemplate: state.gen.word || 'sample', pptTemplate: state.gen.ppt || 'sample', quoteId: state.quoteId || '' };
    autoBid.saveStorageJson(awd, sKey('pitchPrefs'), state.prefs);
  }

  async function persistLeadPrefs() {
    const budgetMin = state.leads.budgetMinInput.trim() ? Number(state.leads.budgetMinInput.trim()) : null;
    const payload = {
      keywordsSource: state.leads.keywordsSource === 'manual' ? 'manual' : 'auto',
      regions: leadsCore.splitTerms(state.leads.regionsInput, 10),
      budgetMin: Number.isFinite(budgetMin) && budgetMin >= 0 ? budgetMin : null,
      infoTypes: state.leads.infoTypes,
      includeForecast: !!state.leads.includeForecast
    };
    if (payload.keywordsSource === 'manual') {
      payload.keywords = leadsCore.splitTerms(state.leads.keywordsInput, 10);
    }
    await autoBid.saveStorageJson(awd, sKey('bidLeadPrefs'), payload);
  }

  // ---------- 加载与保存 ----------

  async function loadLibrary() {
    if (!state.projectId) {
      // 全局无项目态无法调用需项目上下文的 JAR 工具：仅读受控领域词表摘要（零客户名/案名）
      state.libraryLoaded = false;
      state.library = core.emptyLibrary();
      const cachedProfile = await autoBid.readStorageJson(awd, sKey('pitchLibraryProfile'), null);
      state.leads.profileCache = cachedProfile && Array.isArray(cachedProfile.inferredAreas)
        ? leadsCore.buildSanitizedLibraryProfile(cachedProfile, null, locale)
        : null;
      return;
    }
    try {
      const data = await tool('library.get');
      state.library = core.normalizeLibrary(data.library);
      state.libraryLoaded = true;
      // MF7：仅缓存受控业务领域词表标签（剔除一切客户名、别名、案件标题与自由文本）
      const sanitizedProfile = leadsCore.buildSanitizedLibraryProfile(state.library, state.lawfirmOverview, locale);
      state.leads.profileCache = sanitizedProfile;
      autoBid.saveStorageJson(awd, sKey('pitchLibraryProfile'), sanitizedProfile);
    } catch (e) {
      state.libraryLoaded = false;
      notice(errText(e), 'error');
    }
  }

  async function loadAll() {
    await loadLibrary();
    if (state.projectId) {
      try {
        const data = await tool('matrix.get');
        state.matrix = data.matrix && Array.isArray(data.matrix.items) ? Object.assign(emptyMatrix(), data.matrix) : emptyMatrix();
      } catch (e) { state.matrix = emptyMatrix(); }
      state.tenderPath = state.matrix.tenderPath || '';
      if (state.matrix.tenderer) state.gen.client = state.matrix.tenderer;
      if (state.matrix.project) state.gen.project = state.matrix.project;
      await loadFiles(true);
      state.gen.word = autoBid.resolveRememberedTemplate(state.prefs, 'docx', state.files);
      state.gen.ppt = autoBid.resolveRememberedTemplate(state.prefs, 'pptx', state.files);
      state.quoteId = autoBid.resolveQuoteId(state.prefs, state.library);
    } else {
      state.files = [];
      state.knownFilePaths = new Set();
      state.matrix = emptyMatrix();
    }
    syncActiveLeadSourceUrl();
    state.selection = null;
  }

  async function loadFiles(resetKnown) {
    if (!state.projectId) { state.files = []; return; }
    try {
      const list = await awd.files.list();
      state.files = list.slice().sort((a, b) => a.path.localeCompare(b.path));
      if (resetKnown) state.knownFilePaths = new Set(state.files.map((f) => f.path));
    } catch (e) { state.files = []; }
  }

  const quoteCache = new Map();
  function computeQuote(quoteId) {
    if (!quoteCache.has(quoteId)) quoteCache.set(quoteId, tool('quote.compute', { quoteId }).catch((e) => { quoteCache.delete(quoteId); throw e; }));
    return quoteCache.get(quoteId);
  }

  async function saveLibrary(lib) {
    if (!state.libraryLoaded) {
      await loadLibrary();
      if (!state.libraryLoaded) throw new Error(t('panel.err.libraryNotLoaded'));
      throw new Error(t('panel.err.libraryReloaded'));
    }
    await tool('library.save', { library: lib });
    quoteCache.clear();
    state.library = core.normalizeLibrary(lib);
  }

  let projectGen = 0;
  let matrixTimer = null;
  function saveMatrixSoon(gen = projectGen) {
    if (gen !== projectGen) return;
    clearTimeout(matrixTimer);
    matrixTimer = setTimeout(() => {
      if (gen !== projectGen) return;
      state.matrix.updatedAt = new Date().toISOString();
      tool('matrix.save', { matrix: state.matrix }).catch((e) => notice(errText(e), 'error'));
    }, 600);
  }

  // ---------- 渲染 ----------

  function render() {
    document.querySelectorAll('.pm-tabs [role=tab]').forEach((b) => {
      const on = b.dataset.tab === state.tab;
      b.setAttribute('aria-selected', on ? 'true' : 'false');
      b.classList.toggle('is-active', on);
    });
    const view = $('view');
    const scroll = view.scrollTop;
    view.textContent = '';
    if (state.busy && state.progress) view.appendChild(el('div', { className: 'pm-progress', role: 'status' }, [
      el('span', { text: state.progress }),
      state.cancellable ? btn(t('panel.action.stop'), () => { state.cancelled = true; }, '', { disabled: false }) : null
    ]));

    if (state.leads.failedPendingJob && !state.busy) {
      const job = state.leads.failedPendingJob;
      const url = leadsCore.sanitizeHttpsUrl(job.lead && job.lead.sourceUrl);
      const rfp = job.noBody ? state.files.find((f) => leadsCore.isCandidateRfpFile(f.path)) : null;
      view.appendChild(el('div', { className: 'pm-retry-bar', role: 'alert' }, [
        el('span', { text: t('panel.auto.resumeFailed', { reason: job.status === 'pending' ? t('panel.auto.noticeNotRead') : errText(Object.assign({}, job, { message: job.lastError })) }) }),
        el('div', { className: 'pm-actions' }, [
          job.pitchCode === 'detail_missing' ? sourceLink(url) : null,
          job.noBody && !url ? el('span', { text: t('panel.rfp.noSourceLink') }) : null,
          rfp ? btn(t('panel.auto.useRfp', { name: rfp.path.split('/').pop() }), () => triggerDroppedRfpAutoComplete(rfp.path), 'awd-btn-primary') : null,
          job.noticePath || job.noBody ? null : detailPriceNode(),
          job.noticePath || job.noBody || !detailPrice() ? null : el('span', { className: 'pm-lead-price-note', text: t('panel.leads.detailNote') }),
          job.noBody ? null : btn(t('panel.auto.retryBtn'), () => {
            const target = state.leads.failedPendingJob;
            state.leads.failedPendingJob = null;
            if (target && target.lead) {
              const skipCreate = !!(target.projectId && state.projectId && String(target.projectId) === String(state.projectId));
              // 有归档正文就不付费，也就不带价格
              prepareBidFromLead(target.lead, skipCreate, target.noticePath ? '' : detailPrice());
            }
          }, 'awd-btn-primary', { disabled: !job.noticePath && !detailPrice() }),
          btn(t('panel.auto.dismissRetry'), () => {
            state.leads.failedPendingJob = null;
            autoBid.saveStorageJson(awd, sKey('pendingAutoBid'), null);
            render();
          })
        ])
      ]));
    }

    if (state.leads.failedDroppedRfp && !state.busy) {
      const rfpJob = state.leads.failedDroppedRfp;
      view.appendChild(el('div', { className: 'pm-retry-bar', role: 'alert' }, [
        el('span', { text: t('panel.auto.resumeFailed', { reason: rfpJob.lastError || t('panel.err.generic') }) }),
        el('div', { className: 'pm-actions' }, [
          btn(t('panel.auto.retryBtn'), () => {
            const target = state.leads.failedDroppedRfp;
            state.leads.failedDroppedRfp = null;
            if (target && target.newFilePath) triggerDroppedRfpAutoComplete(target.newFilePath, target);
          }, 'awd-btn-primary'),
          btn(t('panel.auto.dismissRetry'), () => {
            state.leads.failedDroppedRfp = null;
            render();
          })
        ])
      ]));
    }

    if (state.tab === 'leads') {
      renderLeads(view);
      view.scrollTop = scroll;
      return;
    }
    if (!state.projectId && state.tab !== 'library') {
      view.appendChild(el('p', { className: 'hint', text: t('panel.err.no_project') }));
      return;
    }
    if (state.tab === 'library') renderLibrary(view);
    else if (state.tab === 'tender') renderTender(view);
    else renderGenerate(view);
    view.scrollTop = scroll;
  }

  // ---------- 0. 案源（Bid Leads）----------

  async function initLeadsProfile() {
    const saved = await autoBid.readStorageJson(awd, sKey('bidLeadPrefs'), {});
    const libSource = state.libraryLoaded ? state.library : (state.leads.profileCache || state.library);
    if (!state.library.credentials.length && !(state.leads.profileCache && state.leads.profileCache.inferredAreas && state.leads.profileCache.inferredAreas.length) && !state.lawfirmOverview) {
      try { state.lawfirmOverview = await awd.lawfirm.request('overview', {}); } catch (e) { /* desktop-only */ }
    }
    const profile = leadsCore.inferSearchProfile(libSource, state.lawfirmOverview, saved, locale);
    state.leads.keywordsInput = profile.keywords.join(sep());
    state.leads.keywordsSource = profile.keywordsSource || 'auto';
    state.leads.regionsInput = profile.regions.join(sep());
    state.leads.budgetMinInput = profile.budgetMin != null ? String(profile.budgetMin) : '';
    state.leads.infoTypes = profile.infoTypes;
    state.leads.includeForecast = !!profile.includeForecast;
  }

  async function probeBidLeadsStatus() {
    const reqAccount = state.accountKey;
    const reqEpoch = accountEpoch;
    let nextStatus;
    try {
      nextStatus = await awd.services.request('bidLeads', 'status', {});
    } catch (e) {
      nextStatus = { available: false, mode: 'unavailable', provider: '', connectionRevision: '', message: errText(e) };
    }
    if (reqAccount !== state.accountKey || reqEpoch !== accountEpoch) return;
    lastStatusProbeAt = Date.now();
    const nextKey = connectionKeyOf(nextStatus);
    const changed = lastConnectionKey !== '' && nextKey !== lastConnectionKey;
    state.leads.status = nextStatus;
    lastConnectionKey = nextKey;
    if (changed || !nextStatus.available) {
      invalidateLeadsCache(changed || !nextStatus.available);
    }
    await dropAutoOnPriceChange();
  }

  function currentLeadQuery() {
    const keywords = leadsCore.splitTerms(state.leads.keywordsInput, 10);
    const regions = leadsCore.splitTerms(state.leads.regionsInput, 20);
    const budgetRaw = state.leads.budgetMinInput.trim();
    const budgetMin = budgetRaw && Number.isFinite(Number(budgetRaw)) && Number(budgetRaw) >= 0 ? Number(budgetRaw) : null;
    const q = { keywords, smartSort: true };
    if (regions.length) q.regions = regions;
    if (state.leads.includeForecast) {
      q.infoTypes = state.leads.infoTypes && state.leads.infoTypes.length ? state.leads.infoTypes : ['招标公告'];
    } else {
      q.bidStatuses = leadsCore.DEFAULT_ACTIVE_BID_STATUSES.slice();
    }
    if (budgetMin != null) q.budgetMin = budgetMin;
    return q;
  }

  // ---------- 价格：付费调用前屏幕上必须已经有价格 ----------

  const searchPrice = () => String((state.leads.status && state.leads.status.available && state.leads.status.priceHint) || '');
  const detailPrice = () => String((state.leads.status && state.leads.status.available && state.leads.status.detailPriceHint) || '');
  /** 「¥0.36/次」只取金额；没有斜杠的写法整段照用。 */
  const amountOf = (hint) => hint.split('/')[0].trim();
  /** 价格在从右往左的语言里也按从左到右显示。 */
  function priced(key, hint) {
    const parts = t(key, { price: '\u0000' }).split('\u0000');
    return [parts[0] || null, el('bdi', { dir: 'ltr', className: 'pm-ltr', text: amountOf(hint) }), parts[1] || null];
  }
  function detailPriceNode() {
    return detailPrice() ? el('span', { className: 'pm-lead-price' }, priced('panel.leads.detailPrice', detailPrice())) : null;
  }
  function sourceLink(raw) {
    const url = leadsCore.sanitizeHttpsUrl(raw);
    return url ? el('button', {
      type: 'button', className: 'pm-link', text: t('panel.rfp.openSourceBtn'),
      onclick: () => awd.call('ui.openUrl', { url }).catch((e) => notice(errText(e), 'error'))
    }) : null;
  }
  function today() {
    const d = new Date();
    return [d.getFullYear(), d.getMonth() + 1, d.getDate()].join('-');
  }

  function showLeads(list, total, at) {
    state.leads.items = list;
    state.leads.total = total;
    state.leads.ranked = leadsCore.rankLeads(list, scoreSource());
    state.leads.updatedAt = at;
    state.leads.searchedOnce = true;
  }
  const scoreSource = () => (state.libraryLoaded ? state.library : (state.leads.profileCache || state.library));

  /**
   * 每天自动更新的设置：onPrice 是律师亲手勾上时看到的价格，空的就是没勾；lastDate 是今天不再自动搜的日期。
   * 0.3.1 发布前的记录只有 seenPrice / off，是搜索成功后自动写的，不算律师勾过，一律当没勾。
   */
  const readAuto = async (key) => {
    const saved = await autoBid.readStorageJson(awd, key || sKey('bidLeadAuto'), {});
    return saved && typeof saved === 'object' ? saved : {};
  };
  const autoOn = () => !!searchPrice() && state.leads.auto.onPrice === searchPrice();

  /** 价格和勾选时不一样了：取消勾选并存下来，以后变回原价也要律师重新勾。 */
  async function dropAutoOnPriceChange() {
    const price = searchPrice();
    if (!price || !state.leads.auto.onPrice || state.leads.auto.onPrice === price) return;
    const key = sKey('bidLeadAuto');
    state.leads.auto = Object.assign({}, state.leads.auto, { onPrice: '' });
    const saved = await readAuto(key);
    if (saved.onPrice && saved.onPrice !== price) await autoBid.saveStorageJson(awd, key, Object.assign({}, saved, { onPrice: '' }));
  }

  /** 律师勾选或取消。勾的当天不搜，从隔天起每天最多一次。 */
  async function setAutoRefresh(price) {
    const key = sKey('bidLeadAuto');
    try {
      const saved = await readAuto(key);
      const next = Object.assign({}, saved, price ? { onPrice: price, lastDate: today() } : { onPrice: '' });
      await autoBid.saveStorageJsonStrict(awd, key, next);
      if (key === sKey('bidLeadAuto')) state.leads.auto = next;
    } catch (e) {
      notice(t('panel.leads.autoSaveFailed'), 'error');
    }
    render();
  }

  /**
   * 付费前先占住「今天已更新」，两个窗口同时打开也只有一个去搜。存储没有锁：写下自己的记号，
   * 稍等再读回来，还是自己的才算占到。存不下就不自动付费，免得每次打开都扣一次。
   */
  async function claimAutoRefresh(price) {
    const key = sKey('bidLeadAuto');
    const saved = await readAuto(key);
    if (key !== sKey('bidLeadAuto')) return false;
    state.leads.auto = saved;
    if (saved.onPrice !== price || saved.lastDate === today()) return false;
    const claim = Math.random().toString(36).slice(2);
    try {
      await autoBid.saveStorageJsonStrict(awd, key, Object.assign({}, saved, { lastDate: today(), claim }));
    } catch (e) { return false; }
    await new Promise((r) => setTimeout(r, 30));
    const latest = await readAuto(key);
    if (key !== sKey('bidLeadAuto')) return false;
    state.leads.auto = latest;
    return latest.claim === claim && latest.onPrice === price;
  }

  /**
   * mode：'cache' 只看上次结果，绝不付费；'auto' 先看上次结果，律师按这个价格勾了每天自动更新、
   * 今天还没付费搜过时才更新一次；'user' 律师点了标着价格的按钮。
   */
  async function searchLeads(mode) {
    const shown = searchPrice();
    const shownRevision = connectionContext().connectionRevision;
    // B3: Monotonic request sequence guarantees an older filter's late response can NEVER replace a newer filter's results.
    const mySeq = ++searchSeq;
    const reqAccount = state.accountKey;
    const reqEpoch = accountEpoch;
    // 低成本刷新连接状态（纯本地元数据，零外发/零扣费），避免断连或切换连接后命中旧缓存
    await probeBidLeadsStatus();
    if (reqAccount !== state.accountKey || reqEpoch !== accountEpoch) return;
    if (mode === 'user' && state.leads.status && state.leads.status.available && connectionContext().connectionRevision !== shownRevision) {
      // 看价时和现在不是同一个账户：重新给价，再点才搜
      notice(t('panel.err.price_not_shown'), 'warn');
      render();
      return;
    }
    if (mySeq !== searchSeq) return;
    if (!state.leads.status || !state.leads.status.available) { render(); return; }
    const price = searchPrice();
    if (mode === 'user' && (!price || price !== shown)) {
      notice(t(price ? 'panel.err.price_not_shown' : 'panel.err.price_unavailable'), 'warn');
      render();
      return;
    }
    const q = currentLeadQuery();
    if (!q.keywords.length) {
      notice(t('panel.leads.keywordsRequired'), 'warn');
      return;
    }
    await persistLeadPrefs();
    if (mySeq !== searchSeq || reqAccount !== state.accountKey || reqEpoch !== accountEpoch) return;
    const conn = connectionContext();
    if (mode !== 'user') {
      const hit = leadCache.get(q, Date.now(), conn);
      if (hit) {
        const list = hit.leads || [];
        showLeads(list, hit.total != null ? Number(hit.total) : list.length, hit.at || 0);
      } else {
        state.leads.items = [];
        state.leads.ranked = [];
        state.leads.total = 0;
        state.leads.searchedOnce = false;
      }
      state.leads.loading = false;
      const auto = state.leads.auto;
      if (mode !== 'auto' || !price || auto.onPrice !== price || auto.lastDate === today()
        || !(await claimAutoRefresh(price))) { render(); return; }
    }
    if (mySeq !== searchSeq || reqAccount !== state.accountKey || reqEpoch !== accountEpoch) return;
    const myGen = leadsGen;
    const reqConnKey = lastConnectionKey;
    state.leads.loading = true;
    render();
    try {
      const outboundQuery = leadsCore.normalizeQueryForMainlandSearch ? leadsCore.normalizeQueryForMainlandSearch(q) : q;
      const res = await awd.services.request('bidLeads', 'search', Object.assign({}, outboundQuery, { priceShown: price, connectionRevision: conn.connectionRevision }));
      // B3 + MF4: 丢弃过时代次/旧请求序号/旧连接/旧账号的迟到响应，防止旧筛选覆盖新筛选
      if (myGen !== leadsGen || mySeq !== searchSeq || reqAccount !== state.accountKey || reqEpoch !== accountEpoch || reqConnKey !== lastConnectionKey) return;
      const list = (res && Array.isArray(res.leads)) ? res.leads : [];
      const total = res && res.total != null && Number.isFinite(Number(res.total)) ? Number(res.total) : list.length;
      const at = Date.now();
      leadCache.set(q, { leads: list, total, at }, at, conn);
      autoBid.saveStorageJson(awd, sKey('bidLeadSearchCache'), leadCache.snapshot());
      showLeads(list, total, at);
      if (mode === 'user') {
        notice('');
        // 今天已经搜过，勾了每天自动更新的今天也不再搜；绝不在这里替律师勾上
        const autoKey = sKey('bidLeadAuto');
        const next = Object.assign({}, await readAuto(autoKey), { lastDate: today() });
        await autoBid.saveStorageJson(awd, autoKey, next);
        if (autoKey === sKey('bidLeadAuto')) state.leads.auto = next;
      }
    } catch (e) {
      if (myGen !== leadsGen || mySeq !== searchSeq || reqAccount !== state.accountKey || reqEpoch !== accountEpoch) return;
      notice(errText(e), 'error');
      // 价格或账户可能刚变：重新取一次（不扣费），按钮上的价格跟着换
      state.leads.loading = false;
      await probeBidLeadsStatus();
      if (reqAccount === state.accountKey && reqEpoch === accountEpoch) render();
    } finally {
      if (myGen === leadsGen && mySeq === searchSeq && reqAccount === state.accountKey && reqEpoch === accountEpoch) {
        state.leads.loading = false;
        render();
      }
    }
  }

  function recheckBtn() {
    return btn(t('panel.leads.recheck'), () => run(async () => {
      await probeBidLeadsStatus();
      if (state.leads.status && state.leads.status.available) await searchLeads('auto');
    }));
  }

  function renderLeads(view) {
    const st = state.leads.status;
    if (st && !st.available) {
      const needsSignIn = st.mode === 'not_signed_in';
      view.appendChild(el('div', { className: 'pm-empty-connect' }, [
        el('p', { text: needsSignIn ? t('panel.leads.signInHint') : t('panel.leads.serviceUnavailable') }),
        el('div', { className: 'pm-actions' }, [
          needsSignIn ? btn(t('panel.leads.signInBtn'), () => run(async () => {
            const signed = await awd.call('ai.signIn', {});
            if (signed && signed.connected) {
              await probeBidLeadsStatus();
              if (state.leads.status && state.leads.status.available) await searchLeads('auto');
            }
          }), 'awd-btn-primary') : null,
          recheckBtn()
        ])
      ]));
      return;
    }

    const kw = el('input', {
      className: 'awd-input pm-kw', type: 'search',
      placeholder: t('panel.leads.keywordsPh'), value: state.leads.keywordsInput,
      oninput: (e) => { state.leads.keywordsInput = e.target.value; state.leads.keywordsSource = 'manual'; }
    });
    const rg = el('input', {
      className: 'awd-input pm-region',
      placeholder: t('panel.leads.regionPh'), value: state.leads.regionsInput,
      oninput: (e) => { state.leads.regionsInput = e.target.value; }
    });
    const bg = el('input', {
      className: 'awd-input pm-budget', inputmode: 'numeric',
      placeholder: t('panel.leads.budgetPh'), value: state.leads.budgetMinInput,
      oninput: (e) => { state.leads.budgetMinInput = e.target.value; }
    });
    const bar = el('form', {
      className: 'pm-leads-bar',
      onsubmit: (e) => { e.preventDefault(); if (searchPrice()) searchLeads('user'); }
    }, [
      kw, rg, bg,
      el('button', { type: 'submit', className: 'awd-btn awd-btn-sm awd-btn-primary', disabled: state.busy || state.leads.loading || !searchPrice() },
        searchPrice() ? priced('panel.leads.searchOnce', searchPrice()) : [t('panel.leads.search')])
    ]);
    view.appendChild(bar);

    const forecastToggle = el('label', { className: 'pm-check pm-forecast-toggle' }, [
      el('input', {
        type: 'checkbox',
        checked: !!state.leads.includeForecast,
        onchange: (e) => {
          state.leads.includeForecast = !!e.target.checked;
          searchLeads('cache');
        }
      }),
      el('span', { text: t('panel.leads.includeForecast') })
    ]);
    const autoPrice = searchPrice();
    const autoToggle = autoPrice ? el('label', { className: 'pm-check pm-auto-toggle' }, [
      el('input', {
        type: 'checkbox',
        checked: autoOn(),
        onchange: (e) => { setAutoRefresh(e.target.checked ? autoPrice : ''); }
      }),
      el('span', {}, priced('panel.leads.autoRefresh', autoPrice))
    ]) : null;
    const priceNode = searchPrice()
      ? el('span', { className: 'pm-leads-price' }, priced('panel.leads.priceHint', searchPrice()))
      : null;
    view.appendChild(el('div', { className: 'pm-leads-subbar' }, [forecastToggle, autoToggle, priceNode]));
    if (detailPrice()) view.appendChild(el('p', { className: 'pm-leads-cap', text: t('panel.leads.detailNote') }));
    if (st && (!searchPrice() || !detailPrice())) {
      view.appendChild(el('div', { className: 'pm-retry-bar', role: 'alert' }, [el('span', { text: t('panel.err.price_unavailable') }), recheckBtn()]));
    }

    const ranked = state.leads.ranked || [];
    if (state.leads.loading) {
      view.appendChild(el('div', { className: 'pm-progress', role: 'status', text: t('panel.leads.loading') }));
      if (!ranked.length) return;
    }
    if (!ranked.length) {
      view.appendChild(el('p', { className: 'hint', text: state.leads.searchedOnce ? t('panel.leads.empty') : t('panel.leads.ready') }));
      return;
    }

    if (state.leads.total > ranked.length) {
      view.appendChild(el('p', {
        className: 'pm-leads-cap',
        text: t('panel.leads.topShown', { shown: ranked.length, total: state.leads.total })
      }));
    }

    const src = scoreSource() || {};
    if (!['credentials', 'lawyers', 'services', 'inferredAreas'].some((k) => src[k] && src[k].length)) {
      view.appendChild(el('p', { className: 'pm-leads-cap', text: t('panel.leads.noLibrary') }));
    }
    if (state.leads.updatedAt) {
      const time = new Date(state.leads.updatedAt).toLocaleString(locale, { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' });
      view.appendChild(el('p', { className: 'pm-leads-cap', text: t('panel.leads.updatedAt', { time }) }));
    }

    const list = el('div', { className: 'pm-lead-list' });
    ranked.forEach((entry) => {
      const lead = entry.lead;
      const existing = state.leads.projectsByLead[String(lead.leadId)];
      // 「继续准备」只是打开已有项目；同一项目里什么都还没写成时才会再读正文
      const pays = !existing || !existing.projectId || (String(existing.projectId) === String(state.projectId)
        && !existing.noBody && !existing.noticePath && !state.matrix.items.length && !state.results.length);
      const why = ' · ' + entry.matchedTerms.slice(0, 2).join(sep());
      const matchBadge = entry.matchLevel === 'high'
        ? el('span', { className: 'pm-match pm-match-high', text: t('panel.leads.matchHigh') + why })
        : entry.matchLevel === 'medium'
          ? el('span', { className: 'pm-match pm-match-medium', text: t('panel.leads.matchMedium') + why })
          : null;
      const metaNodes = [];
      if (lead.buyer) metaNodes.push(el('span', { text: lead.buyer }));
      if (lead.region) metaNodes.push(el('span', { text: lead.region }));
      const budget = leadsCore.formatBudget(lead, locale, t);
      if (budget) metaNodes.push(el('span', { text: budget }));
      if (lead.deadline) {
        const tmpl = t('panel.leads.deadline', { date: '\u0000' });
        const parts = tmpl.split('\u0000');
        metaNodes.push(el('span', {}, [
          parts[0] || null,
          el('bdi', { dir: 'ltr', className: 'pm-ltr', text: leadsCore.formatDeadline(lead.deadline) }),
          parts[1] || null
        ]));
      }
      list.appendChild(el('div', { className: 'pm-lead-row' }, [
        el('div', { className: 'pm-lead-main' }, [
          el('div', { className: 'pm-lead-head' }, [
            el('span', { className: 'pm-lead-title', text: lead.title || lead.leadId }),
            matchBadge
          ]),
          metaNodes.length ? el('div', { className: 'pm-lead-meta' }, metaNodes) : null
        ]),
        el('div', { className: 'pm-lead-act' }, [
          existing && existing.noBody ? el('span', { className: 'pm-lead-price-note', text: t('panel.leads.noBody') }) : pays ? detailPriceNode() : null,
          btn(existing ? t('panel.leads.continueBid') : t('panel.leads.prepareBid'),
            () => (existing ? continueBidFromLead(lead, existing) : prepareBidFromLead(lead, false, detailPrice())),
            existing ? '' : 'awd-btn-primary', { disabled: state.busy || (pays && !detailPrice()) })
        ])
      ]));
    });
    view.appendChild(list);
  }

  function progressLabel(step, info) {
    if (step === 'createProject') return t('panel.auto.creatingProject');
    if (step === 'archiveNotice') return t('panel.auto.archivingNotice');
    if (step === 'loadLibrary') return t('panel.auto.checkingLibrary');
    if (step === 'extract') return t('panel.progress.extract', info || { i: 1, n: 1 });
    if (step === 'match') return t('panel.progress.match', info || { i: 1, n: 1 });
    if (step === 'readingRfp') return t('panel.auto.readingRfp');
    return t('panel.progress.generate');
  }

  /** MF2：「继续准备」打开已有筹备状态而不覆盖律师已编辑的矩阵与正式招标文件要求。 */
  function continueBidFromLead(lead, existing) {
    const targetId = existing && existing.projectId ? String(existing.projectId) : '';
    if (!targetId) { prepareBidFromLead(lead, false, detailPrice()); return; }
    if (state.projectId && String(state.projectId) === targetId) {
      if (state.matrix.items.length || state.results.length) {
        state.tab = state.results.length ? 'generate' : 'tender';
        render();
        return;
      }
      prepareBidFromLead(lead, true, detailPrice());
      return;
    }
    run(async () => {
      await awd.call('ui.openWorkspace', { projectId: targetId });
    });
  }

  /** revision 是看价时的账户；只有接续别处交来的任务才另给，其余就是屏幕上这个。 */
  function prepareBidFromLead(lead, skipProjectCreate, priceShown, revision) {
    const connectionRevision = revision == null ? connectionContext().connectionRevision : revision;
    run(async () => {
      state.cancellable = true;
      state.leads.failedPendingJob = null;
      try {
        const res = await autoBid.autoPrepareBid({
          lead,
          host: awd,
          core,
          rc,
          leadsCore,
          prefs: state.prefs,
          locale,
          t,
          accountKey: state.accountKey,
          currentProjectId: state.projectId,
          skipProjectCreate: !!skipProjectCreate,
          stopAfterHandoff: !skipProjectCreate,
          priceShown: priceShown || '',
          connectionRevision,
          isCancelled: () => state.cancelled,
          onProgress: (step, info) => { state.progress = progressLabel(step, info); render(); }
        });
        if (res && res.handedOff) {
          state.cancellable = false;
          return;
        }
        state.projectId = res.projectId || state.projectId;
        state.library = res.library;
        state.libraryLoaded = true;
        state.shared.entries = res.sharedEntries || [];
        state.shared.loaded = state.shared.entries.length > 0;
        state.matrix = res.matrix;
        state.tenderPath = res.matrix.tenderPath || res.noticePath;
        state.gen.client = res.matrix.tenderer || lead.buyer || '';
        state.gen.project = leadsCore.cleanBidTitle(res.matrix.project || lead.title);
        state.gen.word = res.templateUsed || 'sample';
        state.quoteId = res.quoteId || '';
        state.recommended = res.recommendation;
        state.selection = {
          credentials: new Set(res.recommendation.credentials),
          lawyers: new Set(res.recommendation.lawyers),
          qualifications: new Set(res.recommendation.qualifications),
          services: new Set(res.recommendation.services)
        };
        state.results.unshift(res.generated);
        state.results = state.results.slice(0, 4);
        state.leads.activeLeadSourceUrl = res.sourceUrl || '';
        state.leads.projectsByLead = await autoBid.readStorageJson(awd, sKey('bidLeadProjects'), state.leads.projectsByLead);
        await loadFiles(true);
        state.tab = 'generate';
        state.cancellable = false;
        notice(t('panel.gen.done', { path: res.generated.path }),
          (res.generated.leaks && res.generated.leaks.length) || (res.generated.missingAliases && res.generated.missingAliases.length)
            || (res.generated.missing && res.generated.missing.length) || !res.matrix.items.length ? 'warn' : 'info');
      } catch (e) {
        state.cancellable = false;
        // 这次可能已付过费（没有正文、公告已归档）：读回来，列表里才不再写价格
        state.leads.projectsByLead = await autoBid.readStorageJson(awd, sKey('bidLeadProjects'), state.leads.projectsByLead);
        const storedPending = await autoBid.readStorageJson(awd, sKey('pendingAutoBid'), null);
        if (e && (/^price_/.test(e.code || '') || e.pitchCode === 'detail_missing' || e.pitchCode === 'notice_gone')) await probeBidLeadsStatus();
        if (storedPending && storedPending.lead && String(storedPending.lead.leadId) === String(lead.leadId)) {
          state.leads.failedPendingJob = storedPending;
        } else {
          state.leads.failedPendingJob = {
            lead: leadsCore.buildPendingHandoffLead(lead),
            projectId: state.projectId || '',
            status: 'failed',
            lastError: errText(e)
          };
        }
        // 切进新项目后列表是空的：读回上次搜到的（不付费），方便换一条
        if (!state.leads.searchedOnce) await searchLeads('cache');
        // 下面的提示条已经说明并给出下一步，顶上不再重复同一句
        if (e && e.noBody) { notice(''); return; }
        if (state.leads.failedPendingJob.status === 'pending') state.leads.failedPendingJob = Object.assign({}, state.leads.failedPendingJob, { status: 'failed', lastError: errText(e) });
        throw e;
      }
    });
  }

  function triggerDroppedRfpAutoComplete(newFilePath, retryState) {
    run(async () => {
      state.cancellable = true;
      state.leads.droppedRfpPath = '';
      state.leads.failedDroppedRfp = null;
      // MF3：基于持久化到矩阵里的 autoDraft 文件签名（id/size/updatedAt/contentHash）精准识别是否被律师改过
      const savedDraft = (state.matrix && state.matrix.autoDraft) || null;
      const draftManuallyEdited = (retryState && retryState.generatedDraft)
        ? false
        : await autoBid.detectDraftManuallyEdited({
          host: awd,
          savedDraft,
          files: state.files,
          leadsCore
        });
      try {
        const res = await autoBid.handleDroppedRfp({
          newFilePath,
          host: awd,
          core,
          rc,
          leadsCore,
          library: state.library,
          sharedEntries: state.shared.entries,
          existingMatrix: state.matrix,
          prefs: state.prefs,
          locale,
          t,
          draftManuallyEdited,
          existingGeneratedDraft: (retryState && retryState.generatedDraft) || null,
          existingAutoDraft: (retryState && retryState.autoDraft) || null,
          client: state.gen.client,
          project: state.gen.project,
          isCancelled: () => state.cancelled,
          onProgress: (step, info) => { state.progress = progressLabel(step, info); render(); }
        });
        state.matrix = res.matrix;
        state.tenderPath = newFilePath;
        state.selection = null;
        state.leads.pendingManualUpdate = !!res.needsManualUpdateOffer;
        // 没有公告正文、靠这份招标文件写成了：待办到此结束
        if (state.leads.failedPendingJob && state.leads.failedPendingJob.noBody) {
          state.leads.failedPendingJob = null;
          const waiting = await autoBid.readStorageJson(awd, sKey('pendingAutoBid'), null);
          if (waiting && waiting.noBody && String(waiting.projectId) === String(state.projectId)) await autoBid.saveStorageJson(awd, sKey('pendingAutoBid'), null);
        }
        if (res.regenerated) {
          state.results.unshift(res.regenerated);
          state.results = state.results.slice(0, 4);
          await loadFiles(true);
          try { await awd.ui.openFile(res.regenerated.path); } catch (e) { /* non-blocking */ }
        } else {
          await loadFiles(true);
        }
        state.cancellable = false;
        notice(
          t(res.needsManualUpdateOffer ? 'panel.rfp.updatedManualKeep' : 'panel.rfp.updated', {
            added: res.addedCount,
            kept: res.preservedEditedCount
          }),
          res.needsManualUpdateOffer ? 'warn' : 'info'
        );
      } catch (e) {
        state.cancellable = false;
        state.leads.failedDroppedRfp = {
          newFilePath,
          generatedDraft: (e && e.generatedDraft) || (retryState && retryState.generatedDraft) || null,
          autoDraft: (e && e.autoDraft) || (retryState && retryState.autoDraft) || null,
          lastError: errText(e)
        };
        throw e;
      }
    });
  }

  // ---------- 审阅与缺口紧凑顶条 ----------

  function renderReviewBar(opts) {
    const forTender = !!(opts && opts.forTender);
    const latest = state.results[0];
    const items = (state.matrix && state.matrix.items) || [];
    const isLeadProject = hasActiveLeadProject();
    if (!latest && !items.length && !state.leads.activeLeadSourceUrl && !isLeadProject) return null;
    // 初稿的待补与报价提示随对照表存着，重开面板后还在
    const review = (state.matrix && state.matrix.draftReview) || (latest ? { missing: latest.missing || [] } : { missing: [] });
    const sum = core.summary(items);
    const gaps = items.filter((it) => it.status === 'missing' || it.status === 'partial');
    const bar = el('div', { className: 'pm-review-bar' });

    const counts = el('div', Object.assign({ className: 'pm-review-counts' }, forTender ? { id: 'matrix-summary' } : {}), [
      el('span', { className: 'awd-badge awd-badge-accent', text: t('panel.sum.met', { n: sum.met }) }),
      el('span', { className: 'awd-badge awd-badge-gold', text: t('panel.sum.partial', { n: sum.partial }) }),
      el('span', { className: 'awd-badge awd-badge-warning', text: t('panel.sum.missing', { n: sum.missing }) }),
      sum.pending ? el('span', { className: 'awd-badge pm-badge-pending', text: t('panel.sum.pending', { n: sum.pending }) }) : null,
      sum.points ? el('span', { className: 'awd-badge awd-badge-info', text: t('panel.sum.points', { risk: sum.pointsAtRisk, total: sum.points }) }) : null
    ]);
    const topRight = el('div', { className: 'pm-actions' }, [
      latest ? btn(t('panel.gen.open'), () => awd.ui.openFile(latest.path).catch((e) => notice(errText(e), 'error')), 'awd-btn-primary') : null
    ]);
    bar.appendChild(el('div', { className: 'pm-review-top' }, [counts, topRight]));

    if (latest && latest.outward) {
      const leaks = latest.leaks || [];
      const missingAliases = latest.missingAliases || [];
      if (leaks.length) {
        bar.appendChild(el('p', { className: 'pm-review-status pm-error', text: t('panel.gen.leaks', { list: leaks.join(sep2()) }) }));
      } else if (missingAliases.length) {
        bar.appendChild(el('p', { className: 'pm-review-status pm-warn', text: t('panel.review.aliasFallback', { n: missingAliases.length, list: missingAliases.slice(0, 3).join(sep()) }) }));
      } else {
        bar.appendChild(el('p', { className: 'pm-review-status pm-ok', text: t('panel.review.clean') }));
      }
    }

    if (review.missing && review.missing.length) {
      const labels = review.missing.map((k) => t(/^firm/.test(k) ? 'panel.field.' + k : 'panel.section.' + (k === 'quote' ? 'quotes' : k)));
      bar.appendChild(el('div', { className: 'pm-rfp-source-row' }, [
        el('span', { className: 'pm-warn', text: t('panel.review.missingHead', { list: labels.join(sep()) }) }),
        btn(t('panel.review.missingGo'), () => {
          const first = review.missing.map((k) => (k === 'quote' ? 'quotes' : k)).find((k) => core.SECTIONS.includes(k));
          if (first) state.section = first;
          state.tab = 'library';
          render();
        })
      ]));
    }
    if (review.auto && review.quoteTotal && !review.quotePending) {
      bar.appendChild(el('p', { className: 'pm-review-status pm-warn', text: t(review.quoteCount > 1 ? 'panel.review.quoteCheckMany' : 'panel.review.quoteCheck',
        { name: review.quoteName, total: review.quoteTotal, n: review.quoteCount, i: review.quoteIndex }) }));
    }
    if (review.shortNotice) bar.appendChild(el('p', { className: 'pm-review-status pm-warn', text: t('panel.review.shortNotice') }));
    core.quoteWarnings(review).forEach(([key, params, serious]) => {
      bar.appendChild(el('p', { className: 'pm-review-status ' + (serious ? 'pm-error' : 'pm-warn'), text: t(key, params) }));
    });
    if (review.auto && !items.length) {
      bar.appendChild(el('p', { className: 'pm-review-status pm-warn', text: t('panel.review.noRequirements') }));
    }

    if (gaps.length) {
      const details = el('details', { className: 'pm-review-gaps' }, [
        el('summary', { text: t('panel.review.gapsSummary', { n: gaps.length }) }),
        el('ul', {}, gaps.slice(0, 12).map((g) => el('li', { text: g.text + (g.gap ? ' — ' + g.gap : '') })))
      ]);
      bar.appendChild(details);
    }

    const hasFormalRfp = leadsCore.isCandidateRfpFile(state.tenderPath);
    // 准备失败时还没有稿子，不能说“已生成初稿”
    const failedJob = state.leads.failedPendingJob;
    const hasDraft = !!(latest || state.matrix.autoDraft || (failedJob && failedJob.generatedDraft && String(failedJob.projectId) === String(state.projectId)));
    if (state.leads.activeLeadSourceUrl) {
      bar.appendChild(el('div', { className: 'pm-rfp-source-row' }, [
        hasFormalRfp ? null : el('span', { className: 'pm-rfp-source-note', text: t(hasDraft ? 'panel.rfp.draftFromNotice' : 'panel.rfp.dropRfpNoDraft') }),
        el('button', {
          type: 'button', className: 'pm-link',
          text: t('panel.rfp.openSourceBtn'),
          onclick: () => awd.call('ui.openUrl', { url: state.leads.activeLeadSourceUrl }).catch((e) => notice(errText(e), 'error'))
        })
      ]));
    } else if (!hasFormalRfp && (isLeadProject || /^01-[^/\\]+\.md$/i.test((state.tenderPath || '').split('/').pop() || ''))) {
      bar.appendChild(el('div', { className: 'pm-rfp-source-row' }, [
        el('span', { className: 'pm-rfp-source-note', text: t(hasDraft ? 'panel.rfp.dropRfpHint' : 'panel.rfp.dropRfpNoDraft') }),
        el('span', { className: 'pm-rfp-source-note', text: t('panel.rfp.noSourceLink') })
      ]));
    }

    const actions = el('div', { className: 'pm-review-actions' }, [
      state.leads.pendingManualUpdate ? btn(t('panel.rfp.regenerateBtn'), () => { state.leads.pendingManualUpdate = false; generate('docx', true); }, 'awd-btn-primary') : null,
      btn(t('panel.review.generatePpt'), () => generate('pptx', true)),
      items.length ? btn(t('panel.tender.export'), exportMatrix) : null,
      btn(t('panel.review.adjustMaterials'), () => { state.tab = 'generate'; state.leads.autoOpenAdjust = true; render(); })
    ]);
    bar.appendChild(actions);
    return bar;
  }

  // ---------- 1. 业绩与团队库 ----------

  function renderLibrary(view) {
    const lib = state.library;
    const firm = el('div', { className: 'awd-card' }, [
      el('div', { className: 'awd-card-header' }, [
        el('h2', { className: 'awd-card-title', text: t('panel.lib.firm') }),
        el('div', { className: 'pm-actions' }, [
          btn(t('panel.lib.importLawfirm'), importLawfirm),
          btn(t('panel.lib.importFile'), importFilePicker, '', { disabled: state.busy || !state.projectId }),
          btn(t('panel.lib.export'), exportLibrary, '', { disabled: state.busy || !state.projectId })
        ])
      ]),
      el('label', { className: 'pm-field' }, [el('span', { text: t('panel.field.firmName') }),
        el('input', { className: 'awd-input', id: 'firm-name', value: lib.firm.name })]),
      el('label', { className: 'pm-field' }, [el('span', { text: t('panel.field.firmIntro') }),
        el('textarea', { className: 'awd-textarea', id: 'firm-intro', rows: '3', value: lib.firm.intro })]),
      el('div', { className: 'pm-actions' }, [btn(t('panel.action.save'), () => run(async () => {
        const next = Object.assign({}, state.library, { firm: { name: $('firm-name').value.trim(), intro: $('firm-intro').value.trim() } });
        await saveLibrary(next);
        notice(t('panel.lib.saved'), 'info');
      }), 'awd-btn-primary', { disabled: state.busy || !state.projectId })]),
      el('p', { className: 'hint', text: t('panel.lib.privacy') })
    ]);
    view.appendChild(firm);
    if (state.projectId) view.appendChild(renderExperienceCard());
    if (state.importChoices) view.appendChild(renderImportChoices());

    const tabs = el('div', { className: 'pm-sections', role: 'tablist' }, core.SECTIONS.map((s) => el('button', {
      type: 'button', role: 'tab', className: 'pm-section' + (s === state.section ? ' is-active' : ''), 'aria-selected': s === state.section ? 'true' : 'false',
      onclick: () => { state.section = s; state.editing = null; render(); }
    }, [t('panel.section.' + s) + ' ', el('span', { className: 'awd-badge', text: String(lib[s].length) })])));
    const card = el('div', { className: 'awd-card' }, [tabs]);
    if (state.editing) card.appendChild(renderEditor());
    else {
      card.appendChild(el('div', { className: 'pm-toolbar' }, [
        el('input', { className: 'awd-input', type: 'search', placeholder: t('panel.lib.search'), value: state.filter,
          oninput: (e) => { state.filter = e.target.value; renderList(); } }),
        btn(t('panel.lib.add'), () => startEdit(null), 'awd-btn-primary', { disabled: state.busy || !state.projectId })
      ]));
      card.appendChild(el('div', { id: 'lib-list' }));
    }
    view.appendChild(card);
    if (!state.editing) renderList();
  }

  async function projectIntake() {
    try {
      const ov = await awd.lawfirm.request('overview', {});
      const rows = (ov && (ov.allIntakes || ov.intakes)) || [];
      return rows.find((m) => String(m.projectId) === String(state.projectId)) || null;
    } catch (e) { return null; }
  }

  async function projectWorklog() {
    try { return await awd.services.request('worklog', 'summary', {}); } catch (e) { return null; }
  }

  function checkNudge() {
    if (!state.projectId || state.nudgeFor === state.projectId) return;
    state.nudgeFor = state.projectId;
    projectIntake().then((m) => {
      const done = state.library.credentials.some((c) => c.source === 'project:' + state.projectId);
      state.nudge = m && m.status === 'CLOSED' && !done ? m.title : '';
      if (state.nudge && state.tab === 'library') render();
    });
  }

  function renderExperienceCard() {
    checkNudge();
    const ds = state.draftSource;
    const card = el('div', { className: 'awd-card' }, [el('div', { className: 'awd-card-header' }, [
      el('h2', { className: 'awd-card-title', text: t('panel.exp.heading') }),
      el('div', { className: 'pm-actions' }, [btn(t('panel.exp.start'), startExperience, ds ? '' : 'awd-btn-primary')])])]);
    if (state.nudge) card.appendChild(el('p', { className: 'pm-warn', text: t('panel.exp.closedNudge', { title: state.nudge }) }));
    card.appendChild(el('p', { className: 'hint', text: t('panel.exp.hint') }));
    if (!ds) return card;
    const facts = ds.facts;
    const lines = [];
    if (facts.intake) lines.push(t('panel.exp.factIntake', { title: facts.intake.title || '', area: facts.intake.practiceAreaLabel || '' }));
    else lines.push(t('panel.exp.noIntake'));
    if (facts.worklog && facts.worklog.totalHours) lines.push(t('panel.exp.factWorklog', { hours: facts.worklog.totalHours, from: facts.worklog.from || '', to: facts.worklog.to || '' }));
    else lines.push(t('panel.exp.noWorklog'));
    lines.forEach((l) => card.appendChild(el('p', { text: l })));
    card.appendChild(el('span', { className: 'pm-label', text: t('panel.exp.pickDocs') }));
    const list = el('div', { className: 'pm-pick-list' });
    ds.files.forEach((f) => {
      const c = el('input', { type: 'checkbox', checked: ds.picked.has(f.path) });
      c.addEventListener('change', () => {
        if (c.checked && ds.picked.size >= 3) { c.checked = false; notice(t('panel.exp.maxDocs'), 'warn'); return; }
        if (c.checked) ds.picked.add(f.path); else ds.picked.delete(f.path);
      });
      list.appendChild(el('label', { className: 'pm-check pm-pick-item' }, [c, el('span', { className: 'pm-path', text: f.path })]));
    });
    card.appendChild(list);
    card.appendChild(el('p', { className: 'hint', text: t('panel.exp.aiNotice') }));
    card.appendChild(el('div', { className: 'pm-actions' }, [btn(t('panel.exp.draft'), draftExperience, 'awd-btn-primary'),
      btn(t('panel.action.cancel'), () => { state.draftSource = null; render(); })]));
    return card;
  }

  function startExperience() {
    run(async () => {
      state.progress = t('panel.exp.collecting');
      render();
      const [intake, worklog] = await Promise.all([projectIntake(), projectWorklog()]);
      await loadFiles();
      const docs = state.files.filter((f) => /\.(docx?|pdf|md|txt)$/i.test(f.path) && !/^(投标材料|投标模板|Pitch )/.test(f.path));
      const top = ((worklog && worklog.topFiles) || []).map((x) => x.name);
      docs.sort((a, b) => (top.indexOf(a.name) < 0 ? 99 : top.indexOf(a.name)) - (top.indexOf(b.name) < 0 ? 99 : top.indexOf(b.name)));
      const picked = new Set(docs.filter((d) => top.includes(d.name)).slice(0, 3).map((d) => d.path));
      state.draftSource = { facts: { projectId: state.projectId, intake, worklog, lawyer: state.cloud.me || '' }, files: docs.slice(0, 40), picked };
    });
  }

  function draftExperience() {
    const ds = state.draftSource;
    run(async () => {
      state.progress = t('panel.exp.drafting');
      render();
      const docs = [];
      for (const path of ds.picked) {
        try { const r = await awd.files.read(path); docs.push({ name: path.split('/').pop(), text: r.content || '' }); } catch (e) { /* skip unreadable */ }
      }
      const facts = Object.assign({}, ds.facts, { docs, project: (ds.facts.intake && ds.facts.intake.title) || '' });
      const req = core.draftRequest(facts, locale);
      const text = await makeAsk()(req);
      const draft = core.parseDraft(text, facts);
      if (!draft) throw new Error(t('panel.exp.draftFailed'));
      state.draftSource = null;
      state.section = 'credentials';
      state.editing = { section: 'credentials', id: null };
      state.draft = draft;
      notice(t('panel.exp.drafted'), 'info');
    });
  }

  function cellValue(item, key) {
    const v = item[key];
    return Array.isArray(v) ? v.join(sep()) : String(v == null ? '' : v);
  }

  function renderList() {
    const host = $('lib-list');
    if (!host) return;
    host.textContent = '';
    const s = state.section;
    const q = state.filter.trim().toLowerCase();
    const rows = state.library[s].filter((it) => !q || JSON.stringify(it).toLowerCase().includes(q));
    if (!rows.length) { host.appendChild(el('p', { className: 'hint', text: state.library[s].length ? t('panel.lib.noMatch') : t('panel.lib.empty.' + s) })); return; }
    const table = el('table', { className: 'pm-table' }, [el('thead', {}, [el('tr', {}, COLUMNS[s].map((c) => el('th', { text: t('panel.field.' + s + '.' + c) })).concat([el('th', { text: '' })]))])]);
    const body = el('tbody');
    rows.forEach((it) => {
      const tr = el('tr', {}, COLUMNS[s].map((c, i) => {
        if (c === 'share') return el('td', {}, [shareBadge(it)]);
        const td = el('td', { text: s === 'credentials' && c === 'clientAlias' && !it.clientAlias && it.client ? '' : cellValue(it, c) });
        if (s === 'credentials' && c === 'clientAlias' && !it.clientAlias && it.client) td.appendChild(el('span', { className: 'awd-badge awd-badge-warning', text: t('panel.lib.noAlias') }));
        if (i === 0 && it.source && it.source.startsWith('lawfirm')) td.appendChild(el('span', { className: 'awd-badge awd-badge-info', text: t('panel.lib.fromLawfirm') }));
        if (i === 0 && it.source && it.source.startsWith('project:')) td.appendChild(el('span', { className: 'awd-badge awd-badge-info', text: t('panel.exp.fromProject') }));
        return td;
      }));
      const cloudId = core.shareOf(it).cloudId;
      tr.appendChild(el('td', { className: 'pm-row-actions' }, [
        cloudId ? btn(t('panel.share.usage'), () => showUsage(it), 'awd-btn-xs') : null,
        btn(t('panel.action.edit'), () => startEdit(it.id), 'awd-btn-xs'),
        btn(t('panel.action.delete'), () => confirmBar(t('panel.lib.confirmDelete', { name: cellValue(it, COLUMNS[s][0]) }), [
          [t('panel.action.delete'), () => run(async () => {
            if (cloudId) await cloud('pitch.withdraw', { id: cloudId });
            const next = Object.assign({}, state.library, { [s]: state.library[s].filter((x) => x.id !== it.id) });
            await saveLibrary(next);
          }), 'awd-btn-danger'], [t('panel.action.cancel'), () => {}]]), 'awd-btn-xs')
      ]));
      body.appendChild(tr);
    });
    table.appendChild(body);
    host.appendChild(el('div', { className: 'pm-table-wrap' }, [table]));
  }

  function shareBadge(it) {
    const sh = core.shareOf(it);
    if (sh.scope === 'private') return el('span', { className: 'awd-badge', text: t('panel.share.scope.private') });
    const mine = state.cloud.mine[sh.cloudId];
    const uses = mine && mine.uses ? ' · ' + t('panel.share.uses', { n: mine.uses }) : '';
    return el('span', { className: 'awd-badge awd-badge-accent', text: t('panel.share.scope.' + sh.scope) + uses });
  }

  function showUsage(it) {
    run(async () => {
      const res = await cloud('pitch.usage', { id: core.shareOf(it).cloudId });
      const uses = (res && res.uses) || [];
      notice(uses.length ? t('panel.share.usedBy', { list: uses.slice(0, 10).map((u) => u.by + '（' + u.label + '，' + String(u.at).slice(0, 10) + '）').join(sep2()) })
        : t('panel.share.notUsed'), 'info');
    });
  }

  function startEdit(id) {
    const s = state.section;
    const found = id ? state.library[s].find((x) => x.id === id) : null;
    state.editing = { section: s, id };
    state.draft = found ? JSON.parse(JSON.stringify(found)) : blank(s);
    render();
  }

  function blank(s) {
    if (s === 'quotes') return { name: '', note: '', rates: {}, items: [{ label: '', kind: 'fixed', amount: '' }], discountPct: '', capAmount: '', taxRatePct: '6', taxIncluded: true };
    return { source: 'manual' };
  }

  function renderEditor() {
    const { section } = state.editing;
    const d = state.draft;
    const box = el('form', { className: 'pm-editor', onsubmit: (e) => { e.preventDefault(); commitEdit(); } });
    box.appendChild(el('h2', { text: state.editing.id ? t('panel.lib.editTitle') : t('panel.lib.addTitle') }));
    FIELDS[section].forEach(([key, type]) => {
      const label = t('panel.field.' + section + '.' + key);
      const value = Array.isArray(d[key]) ? d[key].join(sep()) : (d[key] == null ? '' : String(d[key]));
      const input = type && type.startsWith('textarea')
        ? el('textarea', { className: 'awd-textarea', rows: type === 'textarea-lg' ? '10' : '3', value })
        : el('input', { className: 'awd-input', value });
      input.addEventListener('input', () => { d[key] = type === 'list' ? core.list(input.value) : input.value; });
      const hint = t('panel.hint.' + section + '.' + key);
      box.appendChild(el('label', { className: 'pm-field' }, [el('span', { text: label }), input,
        hint === 'panel.hint.' + section + '.' + key ? null : el('small', { className: 'hint', text: hint })]));
    });
    if (section === 'quotes') box.appendChild(renderQuoteEditor(d));
    if (section === 'credentials' || section === 'lawyers') box.appendChild(renderShareControls(section, d));
    box.appendChild(el('div', { className: 'pm-actions' }, [
      el('button', { type: 'submit', className: 'awd-btn awd-btn-sm awd-btn-primary', text: t('panel.action.save'), disabled: state.busy }),
      btn(t('panel.action.cancel'), () => { state.editing = null; render(); })
    ]));
    return box;
  }

  function renderShareControls(section, d) {
    const sh = core.shareOf(d);
    d.share = Object.assign({}, d.share || {}, { scope: sh.scope, teams: sh.teams, includeClient: sh.includeClient });
    const wrap = el('fieldset', { className: 'pm-share' }, [el('legend', { text: t('panel.share.heading') })]);
    const off = state.cloud.available === false;
    const scope = el('select', { className: 'awd-select', disabled: off }, core.SHARE_SCOPES.map((v) =>
      el('option', { value: v, text: t('panel.share.scope.' + v), selected: sh.scope === v })));
    const teamsBox = el('div', { className: 'pm-inline' });
    const drawTeams = () => {
      teamsBox.textContent = '';
      if (d.share.scope !== 'team') return;
      const teams = state.cloud.teams || [];
      if (!teams.length) { teamsBox.appendChild(el('span', { className: 'pm-warn', text: t('panel.share.noTeam') })); return; }
      if (teams.length === 1) {
        d.share.teams = [teams[0].id];
        teamsBox.appendChild(el('span', { className: 'hint', text: teams[0].name ? t('panel.share.oneTeam', { team: teams[0].name }) : t('panel.share.oneTeamUnnamed') }));
        return;
      }
      teams.forEach((tm) => {
        const c = el('input', { type: 'checkbox', checked: d.share.teams.includes(tm.id) });
        c.addEventListener('change', () => { d.share.teams = c.checked ? d.share.teams.concat([tm.id]) : d.share.teams.filter((x) => x !== tm.id); });
        teamsBox.appendChild(el('label', { className: 'pm-check', title: tm.name ? null : tm.id }, [c, el('span', { text: tm.label })]));
      });
    };
    scope.addEventListener('change', () => { d.share.scope = scope.value; drawTeams(); client.disabled = off || scope.value === 'private'; });
    const client = el('input', { type: 'checkbox', checked: sh.includeClient, disabled: off || scope.value === 'private' });
    client.addEventListener('change', () => { d.share.includeClient = client.checked; });
    wrap.appendChild(el('label', { className: 'pm-field pm-field-sm' }, [el('span', { text: t('panel.share.scope') }), scope]));
    wrap.appendChild(teamsBox);
    if (section === 'credentials') wrap.appendChild(el('label', { className: 'pm-check' }, [client, el('span', { text: t('panel.share.includeClient') })]));
    wrap.appendChild(el('p', { className: 'hint', text: off ? t('panel.share.unavailable') + (state.cloud.error ? ' ' + state.cloud.error : '') : t('panel.share.hint') }));
    drawTeams();
    return wrap;
  }

  function renderQuoteEditor(d) {
    const wrap = el('div', { className: 'pm-quote-editor' });
    const rates = el('textarea', { className: 'awd-textarea', rows: '4', value: Object.entries(d.rates || {}).map(([k, v]) => k + '=' + v).join('\n') });
    rates.addEventListener('input', () => {
      const out = {};
      rates.value.split('\n').forEach((line) => { const m = line.split(/[=＝:：]/); if (m.length >= 2 && m[0].trim()) out[m[0].trim()] = m.slice(1).join('').trim(); });
      d.rates = out;
    });
    wrap.appendChild(el('label', { className: 'pm-field' }, [el('span', { text: t('panel.quote.rates') }), rates, el('small', { className: 'hint', text: t('panel.quote.ratesHint') })]));
    const items = el('div', { className: 'pm-quote-items' });
    const drawItems = () => {
      items.textContent = '';
      items.appendChild(el('span', { className: 'pm-label', text: t('panel.quote.items') }));
      d.items.forEach((it, i) => {
        const kind = el('select', { className: 'awd-select' }, ['fixed', 'hourly'].map((k) => el('option', { value: k, text: t('panel.quote.kind.' + k), selected: it.kind === k })));
        kind.addEventListener('change', () => { it.kind = kind.value; drawItems(); });
        const input = (key, ph) => {
          const n = el('input', { className: 'awd-input', placeholder: ph, value: it[key] || '' });
          n.addEventListener('input', () => { it[key] = n.value; });
          return n;
        };
        items.appendChild(el('div', { className: 'pm-quote-row' }, [kind, input('label', t('panel.quote.label')),
          it.kind === 'hourly' ? input('title', t('panel.quote.title')) : input('amount', t('panel.quote.amount')),
          it.kind === 'hourly' ? input('hours', t('panel.quote.hours')) : el('span'),
          btn(t('panel.action.delete'), () => { d.items.splice(i, 1); drawItems(); }, 'awd-btn-xs')]));
      });
      items.appendChild(btn(t('panel.quote.addItem'), () => { d.items.push({ label: '', kind: 'fixed', amount: '' }); drawItems(); }, 'awd-btn-xs'));
    };
    drawItems();
    wrap.appendChild(items);
    const num = (key, label) => {
      const n = el('input', { className: 'awd-input', value: d[key] || '', inputmode: 'decimal' });
      n.addEventListener('input', () => { d[key] = n.value; });
      return el('label', { className: 'pm-field pm-field-sm' }, [el('span', { text: label }), n]);
    };
    const taxIncl = el('input', { type: 'checkbox', checked: d.taxIncluded !== false });
    taxIncl.addEventListener('change', () => { d.taxIncluded = taxIncl.checked; });
    wrap.appendChild(el('div', { className: 'pm-inline' }, [num('discountPct', t('panel.quote.discount')), num('capAmount', t('panel.quote.cap')),
      num('taxRatePct', t('panel.quote.tax')), el('label', { className: 'pm-check' }, [taxIncl, el('span', { text: t('panel.quote.taxIncluded') })])]));
    const preview = el('div', { className: 'pm-quote-preview' });
    wrap.appendChild(el('div', { className: 'pm-actions' }, [btn(t('panel.quote.preview'), async () => {
      preview.textContent = '';
      try { preview.appendChild(quoteTable(await tool('quote.compute', { quote: d }))); } catch (e) { preview.appendChild(el('p', { className: 'pm-error', text: errText(e) })); }
    })]));
    wrap.appendChild(preview);
    return wrap;
  }

  function quoteTable(q) {
    const table = el('table', { className: 'pm-table pm-quote-table' }, [el('thead', {}, [el('tr', {}, ['item', 'basis', 'amount'].map((c) => el('th', { text: t('panel.quote.col.' + c) })))])]);
    const body = el('tbody');
    q.rows.forEach((r) => body.appendChild(el('tr', {}, [el('td', { text: r['项目'] }), el('td', { text: r['计算'] }), el('td', { className: 'pm-num', text: r['金额'] })])));
    table.appendChild(body);
    return el('div', {}, [table, el('p', { className: 'pm-total', text: t('panel.quote.total', { total: q.total, upper: q.upper }) }), q.note ? el('p', { className: 'hint', text: q.note }) : null]);
  }

  function commitEdit() {
    const { section, id } = state.editing;
    const d = Object.assign({}, state.draft);
    const first = FIELDS[section][0][0];
    if (!String(d[first] || '').trim()) { notice(t('panel.err.required', { field: t('panel.field.' + section + '.' + first) }), 'warn'); return; }
    Object.keys(d).forEach((k) => { if (typeof d[k] === 'string') d[k] = d[k].trim(); });
    run(async () => {
      if (section === 'quotes') await tool('quote.compute', { quote: d });
      const list = state.library[section].slice();
      const before = id ? list.find((x) => x.id === id) : null;
      if (!before) d.share = Object.assign({}, d.share || {}, { cloudId: '', version: null });
      else d.share = Object.assign({}, d.share || {}, { cloudId: core.shareOf(before).cloudId, version: core.shareOf(before).version });
      const item = Object.assign(d, { id: id || core.newId(section, list) });
      const at = id ? list.findIndex((x) => x.id === id) : list.length;
      list[at] = item;
      await saveLibrary(Object.assign({}, state.library, { [section]: list }));
      state.editing = null;
      if (section === 'credentials' || section === 'lawyers') {
        try {
          const synced = await syncShare(section, item, before);
          const again = state.library[section].slice();
          again[again.findIndex((x) => x.id === item.id)] = synced;
          await saveLibrary(Object.assign({}, state.library, { [section]: again }));
          await probeCloud();
        } catch (e) {
          const again = state.library[section].slice();
          again[again.findIndex((x) => x.id === item.id)] = Object.assign({}, item, { share: before ? before.share : { scope: 'private' } });
          await saveLibrary(Object.assign({}, state.library, { [section]: again }));
          notice(t('panel.share.failed', { reason: errText(e) }), 'warn');
          return;
        }
      }
      notice(t('panel.lib.saved'), 'info');
    });
  }

  function importLawfirm() {
    run(async () => {
      let overview;
      try { overview = await awd.lawfirm.request('overview', {}); } catch (e) {
        throw new Error(t('panel.err.lawfirm'));
      }
      state.lawfirmOverview = overview;
      const res = core.fromLawfirm(overview, state.library);
      await saveLibrary(res.library);
      state.section = 'credentials';
      notice(t('panel.lib.importedLawfirm', { credentials: res.credentials, lawyers: res.lawyers }), res.credentials ? 'info' : 'warn');
    });
  }

  function importFilePicker() {
    run(async () => {
      await loadFiles();
      state.importChoices = state.files.filter((f) => /\.json$/i.test(f.path));
      if (!state.importChoices.length) { state.importChoices = null; notice(t('panel.lib.noJson'), 'warn'); }
    });
  }

  function renderImportChoices() {
    return el('div', { className: 'awd-card' }, [el('h2', { text: t('panel.lib.pickJson') }),
      el('div', { className: 'pm-file-list' }, state.importChoices.map((f) => btn(f.path, () => run(async () => {
        state.importChoices = null;
        const res = await awd.files.read(f.path);
        let data;
        try { data = JSON.parse(res.content); } catch (e) { throw new Error(t('panel.err.bad_library')); }
        const merged = core.mergeLibrary(state.library, data);
        await saveLibrary(merged.library);
        notice(t('panel.lib.imported', { n: merged.added }), 'info');
      }), 'pm-file'))), btn(t('panel.action.cancel'), () => { state.importChoices = null; render(); })]);
  }

  function exportLibrary() {
    confirmBar(t('panel.lib.confirmExport'), [[t('panel.lib.export'), () => run(async () => {
      const res = await tool('library.export');
      notice(t('panel.lib.exported', { path: res.path }), 'info');
    }), 'awd-btn-primary'], [t('panel.action.cancel'), () => {}]]);
  }

  // ---------- 2. 招标对照 ----------

  const readable = () => state.files.filter((f) => rc.isReadable(f.path) && !/\.(xlsx?|csv|pptx?)$/i.test(f.path));

  function renderTender(view) {
    const rev = renderReviewBar({ forTender: true });
    if (rev) view.appendChild(rev);
    if (state.leads.droppedRfpPath) {
      view.appendChild(el('div', { className: 'pm-rfp-banner' }, [
        el('span', { text: t('panel.rfp.detected', { path: state.leads.droppedRfpPath }) }),
        btn(t('panel.rfp.mergeNow'), () => triggerDroppedRfpAutoComplete(state.leads.droppedRfpPath), 'awd-btn-primary')
      ]));
    }
    const m = state.matrix;
    const files = readable();
    const select = el('select', { className: 'awd-select', id: 'tender-file' }, [el('option', { value: '', text: t('panel.tender.pick') })]
      .concat(files.map((f) => el('option', { value: f.path, text: f.path, selected: f.path === state.tenderPath }))));
    select.addEventListener('change', () => { state.tenderPath = select.value; render(); });
    const sum = core.summary(m.items);
    view.appendChild(el('div', { className: 'awd-card' }, [
      el('div', { className: 'awd-card-header' }, [el('h2', { className: 'awd-card-title', text: t('panel.tender.heading') })]),
      el('div', { className: 'pm-toolbar' }, [select,
        btn(t('panel.tender.extract'), extractRequirements, 'awd-btn-primary', { disabled: state.busy || !state.tenderPath }),
        btn(t('panel.tender.match'), matchAll, '', { disabled: state.busy || !m.items.length }),
        rev ? null : btn(t('panel.tender.export'), exportMatrix, '', { disabled: state.busy || !m.items.length })]),
      !rev && m.items.length ? el('div', { className: 'pm-summary', id: 'matrix-summary' }, [
        el('span', { className: 'awd-badge awd-badge-accent', text: t('panel.sum.met', { n: sum.met }) }),
        el('span', { className: 'awd-badge awd-badge-gold', text: t('panel.sum.partial', { n: sum.partial }) }),
        el('span', { className: 'awd-badge awd-badge-warning', text: t('panel.sum.missing', { n: sum.missing }) }),
        sum.pending ? el('span', { className: 'awd-badge pm-badge-pending', text: t('panel.sum.pending', { n: sum.pending }) }) : null,
        sum.points ? el('span', { className: 'awd-badge awd-badge-info', text: t('panel.sum.points', { risk: sum.pointsAtRisk, total: sum.points }) }) : null
      ]) : null
    ]));
    if (!m.items.length) return;
    const names = evidenceNames();
    const table = el('table', { className: 'pm-table pm-matrix' }, [el('thead', {}, [el('tr', {}, ['no', 'kind', 'requirement', 'score', 'status', 'evidence', 'gap', ''].map((c) => el('th', { text: c ? t('panel.col.' + c) : '' })))])]);
    const body = el('tbody');
    m.items.forEach((it, i) => {
      const status = el('select', { className: 'awd-select pm-status status-' + it.status, 'aria-label': t('panel.col.status') },
        ['pending'].concat(core.STATUSES).map((s) => el('option', { value: s, text: t('panel.status.' + s), selected: it.status === s })));
      status.addEventListener('change', () => { it.status = status.value; it.edited = true; it.isNew = false; status.className = 'awd-select pm-status status-' + it.status; saveMatrixSoon(); refreshSummary(); });
      const gap = el('textarea', { className: 'awd-textarea pm-gap', rows: '2', value: it.gap || '', placeholder: t('panel.matrix.gapPh') });
      gap.addEventListener('input', () => { it.gap = gap.value; it.edited = true; saveMatrixSoon(); });
      const req = el('td', {}, [
        el('div', {}, [
          el('span', { text: it.text }),
          it.isNew ? el('span', { className: 'awd-badge awd-badge-info pm-new-tag', text: t('panel.rfp.newBadge') }) : null
        ]),
        it.source ? el('button', { type: 'button', className: 'pm-link', text: t('panel.matrix.jump'), onclick: () => jump(it) })
          : el('span', { className: 'awd-badge awd-badge-warning', text: t('panel.matrix.unverified') })
      ]);
      body.appendChild(el('tr', { className: 'row-' + it.status }, [
        el('td', { className: 'pm-num', text: String(i + 1) }), el('td', { text: t('panel.kind.' + it.kind) }), req,
        el('td', { className: 'pm-num', text: it.score || '' }), el('td', {}, [status]),
        el('td', {}, (it.evidence || []).map((id) => el('span', { className: 'pm-chip', text: names.get(id) || id })).concat(it.note ? [el('div', { className: 'hint', text: it.note })] : [])),
        el('td', {}, [gap]),
        el('td', {}, [btn(t('panel.action.delete'), () => { m.items.splice(i, 1); saveMatrixSoon(); render(); }, 'awd-btn-xs')])
      ]));
    });
    table.appendChild(body);
    view.appendChild(el('div', { className: 'awd-card' }, [el('div', { className: 'pm-table-wrap pm-matrix-wrap' }, [table]),
      el('div', { className: 'pm-actions' }, [btn(t('panel.matrix.add'), () => {
        m.items.push({ id: 'm' + Date.now(), kind: 'qualification', text: t('panel.matrix.newItem'), score: '', status: 'pending', evidence: [], note: '', gap: '', edited: true, source: null });
        saveMatrixSoon(); render();
      }, 'awd-btn-xs')])]));
  }

  function refreshSummary() {
    const box = $('matrix-summary');
    if (!box) return;
    const sum = core.summary(state.matrix.items);
    const badges = box.querySelectorAll('.awd-badge');
    if (badges[0]) badges[0].textContent = t('panel.sum.met', { n: sum.met });
    if (badges[1]) badges[1].textContent = t('panel.sum.partial', { n: sum.partial });
    if (badges[2]) badges[2].textContent = t('panel.sum.missing', { n: sum.missing });
    const pending = box.querySelector('.pm-badge-pending');
    if (pending) {
      if (sum.pending) { pending.textContent = t('panel.sum.pending', { n: sum.pending }); pending.hidden = false; }
      else pending.hidden = true;
    }
    const points = box.querySelector('.awd-badge-info');
    if (points) points.textContent = t('panel.sum.points', { risk: sum.pointsAtRisk, total: sum.points });
  }

  function evidenceNames() {
    const lib = combined();
    const map = new Map([['firm', lib.firm.name]]);
    lib.credentials.forEach((c) => map.set(c.id, mask(c.title)));
    lib.lawyers.forEach((l) => map.set(l.id, l.name + (l.title ? ' · ' + l.title : '')));
    lib.qualifications.forEach((q) => map.set(q.id, q.name));
    lib.services.forEach((s) => map.set(s.id, s.title));
    return map;
  }

  async function jump(it) {
    try { await awd.call('ui.openFile', { path: it.source.source_uri, locator: it.source.locator }); } catch (e) { notice(errText(e), 'error'); }
  }

  function makeAsk() {
    const limiter = rc.createLimiter({ sleep });
    return async (req) => {
      await limiter();
      return rc.withRetry(() => awd.ai.request(req.prompt, { system: req.system, purpose: 'pitch-materials', timeoutMs: 180000 }),
        { sleep, isCancelled: () => state.cancelled });
    };
  }

  function extractRequirements() {
    const path = state.tenderPath;
    const go = () => run(async () => {
      const gen = projectGen;
      state.cancellable = true;
      state.progress = t('panel.progress.reading');
      render();
      const res = await awd.files.read(path);
      const text = String(res.content || '');
      if (text.replace(/\s/g, '').length < 50) throw new Error(t('panel.err.emptyTender'));
      const { chunks, truncated } = rc.chunkText(text, core.extractBudget(locale), 300, rc.LIMITS.maxChunks);
      const ask = makeAsk();
      const parts = [];
      for (let i = 0; i < chunks.length; i++) {
        if (state.cancelled) break;
        state.progress = t('panel.progress.extract', { i: i + 1, n: chunks.length });
        render();
        const req = core.extractRequest(path.split('/').pop(), chunks[i], i, chunks.length, locale);
        parts.push({ chunk: chunks[i], data: core.parseJson(await ask(req)) });
      }
      const got = core.collectItems(path, parts);
      if (gen !== projectGen) return;
      if (!got.items.length) throw new Error(t('panel.err.noRequirements'));
      state.matrix = Object.assign(emptyMatrix(), { tenderPath: path, tenderer: got.tenderer, project: got.project, items: got.items });
      if (got.tenderer) state.gen.client = got.tenderer;
      if (got.project) state.gen.project = got.project;
      state.selection = null;
      saveMatrixSoon();
      notice(t('panel.tender.extracted', { n: got.items.length }) + (truncated ? ' ' + t('panel.tender.truncated') : ''), 'info');
      state.cancellable = false;
    });
    if (state.matrix.items.some((it) => it.edited)) {
      confirmBar(t('panel.tender.confirmReplace'), [[t('panel.tender.extract'), go, 'awd-btn-primary'], [t('panel.action.cancel'), () => {}]]);
    } else go();
  }

  function matchAll() {
    run(async () => {
      const gen = projectGen;
      state.cancellable = true;
      const items = state.matrix.items;
      const today = new Date().toISOString().slice(0, 10);
      const reqs = core.matchRequests(combined(), items.filter((it) => !it.edited), locale, today);
      const ask = makeAsk();
      let failed = 0;
      let omitted = 0;
      try {
        for (let i = 0; i < reqs.length; i++) {
          if (state.cancelled) break;
          state.progress = t('panel.progress.match', { i: i + 1, n: reqs.length });
          render();
          omitted = Math.max(omitted, reqs[i].omitted);
          if (!core.applyMatch(items, await ask(reqs[i]), combined(), reqs[i].ids)) failed++;
        }
      } finally {
        if (gen === projectGen) {
          state.selection = null;
          saveMatrixSoon(gen);
        }
      }
      const sum = core.summary(items);
      notice(t('panel.tender.matched', { met: sum.met, partial: sum.partial, missing: sum.missing })
        + (failed ? ' ' + t('panel.tender.matchFailed', { n: failed }) : '') + (omitted ? ' ' + t('panel.tender.digestTrimmed', { n: omitted }) : ''), failed ? 'warn' : 'info');
      state.cancellable = false;
    });
  }

  function exportMatrix() {
    run(async () => {
      const bytes = xlsx.buildXlsx(core.exportSheets(state.matrix, state.library, t, locale));
      const base = (state.matrix.tenderPath.split('/').pop() || 'tender').replace(/\.[^.]+$/, '');
      await awd.call('files.download', { name: t('panel.export.fileName', { name: base }) + '.xlsx', data: bytes });
    });
  }

  // ---------- 3. 生成材料 ----------

  function ensureSelection() {
    if (state.selection) return;
    const rec = core.recommend(combined(), state.matrix, state.gen.project);
    state.recommended = rec;
    state.selection = {
      credentials: new Set(rec.credentials), lawyers: new Set(rec.lawyers),
      qualifications: new Set(rec.qualifications), services: new Set(rec.services)
    };
    if (!state.quoteId && state.library.quotes.length) state.quoteId = autoBid.resolveQuoteId(state.prefs, state.library);
  }

  function renderGenerate(view) {
    ensureSelection();
    const rev = renderReviewBar();
    if (rev) view.appendChild(rev);

    const g = state.gen;
    const input = (key, label) => {
      const n = el('input', { className: 'awd-input', value: g[key] });
      n.addEventListener('input', () => { g[key] = n.value; });
      return el('label', { className: 'pm-field' }, [el('span', { text: label }), n]);
    };
    const tplSelect = (key, ext) => {
      const s = el('select', { className: 'awd-select' }, [el('option', { value: 'sample', text: t('panel.gen.sample'), selected: g[key] === 'sample' })]
        .concat(state.files.filter((f) => f.path.toLowerCase().endsWith('.' + ext)).map((f) => el('option', { value: f.path, text: f.path, selected: g[key] === f.path }))));
      s.addEventListener('change', () => { g[key] = s.value; persistTemplatePrefs(); });
      return s;
    };
    const toggle = (key, label) => {
      const n = el('input', { type: 'checkbox', checked: g[key] });
      n.addEventListener('change', () => { g[key] = n.checked; });
      return el('label', { className: 'pm-check' }, [n, el('span', { text: label })]);
    };

    const formCard = el('div', { className: 'awd-card' }, [
      el('div', { className: 'awd-card-header' }, [el('h2', { className: 'awd-card-title', text: t('panel.gen.heading') }),
        el('div', { className: 'pm-actions' }, [btn(t('panel.gen.recommend'), () => { state.selection = null; render(); }),
          btn(t('panel.gen.samples'), writeSamples)])]),
      el('div', { className: 'pm-grid2' }, [input('client', t('panel.gen.client')), input('project', t('panel.gen.project'))]),
      el('div', { className: 'pm-grid2' }, [
        el('label', { className: 'pm-field' }, [el('span', { text: t('panel.gen.wordTemplate') }), tplSelect('word', 'docx')]),
        el('label', { className: 'pm-field' }, [el('span', { text: t('panel.gen.pptTemplate') }), tplSelect('ppt', 'pptx')])]),
      el('div', { className: 'pm-inline' }, [toggle('outward', t('panel.gen.outward')), toggle('hideAmounts', t('panel.gen.hideAmounts')),
        toggle('includeMatrix', t('panel.gen.includeMatrix'))]),
      el('div', { className: 'pm-generate-bar' }, [
        btn(t('panel.gen.word'), () => generate('docx', true), 'awd-btn-primary'),
        btn(t('panel.gen.ppt'), () => generate('pptx', true), 'awd-btn-primary')
      ])
    ]);
    view.appendChild(formCard);

    // 二级选材与同事共享按需折叠，避免界面塞满复选框（产品质量线）
    const adjustOpen = state.leads.autoOpenAdjust || !state.results.length;
    state.leads.autoOpenAdjust = false;
    const drawer = el('details', { className: 'pm-drawer', open: adjustOpen }, [
      el('summary', { text: t('panel.review.adjustMaterials') })
    ]);
    drawer.appendChild(renderSharedSearch());
    const picks = el('div', { className: 'pm-picks' });
    ['credentials', 'lawyers', 'qualifications', 'services'].forEach((s) => picks.appendChild(renderPick(s)));
    picks.appendChild(renderQuotePick());
    drawer.appendChild(picks);
    view.appendChild(drawer);

    state.results.forEach((r) => view.appendChild(renderResult(r)));
  }

  function renderSharedSearch() {
    const box = el('div', { className: 'pm-toolbar' });
    if (state.cloud.available !== true) return el('div');
    const q = el('input', { className: 'awd-input', type: 'search', placeholder: t('panel.shared.query'), value: state.shared.query });
    q.addEventListener('input', () => { state.shared.query = q.value; });
    box.appendChild(q);
    box.appendChild(btn(t('panel.shared.search'), () => run(async () => {
      const res = await cloud('pitch.search', { query: state.shared.query.trim() });
      state.shared.entries = (res && res.entries) || [];
      state.shared.loaded = true;
      state.selection = null;
      notice(t('panel.shared.found', { n: state.shared.entries.length }), 'info');
    })));
    return box;
  }

  function renderPick(section) {
    const sel = state.selection[section];
    const rec = new Set((state.recommended && state.recommended[section]) || []);
    const lib = combined();
    const owner = (it) => it.shared ? t('panel.shared.from', { owner: it.owner }) : '';
    const label = (it) => section === 'credentials' ? [core.maskClients(lib, it.title, t('panel.lib.someClient')), it.year, owner(it)].filter(Boolean).join(' · ')
      : section === 'lawyers' ? [it.name, it.title, owner(it)].filter(Boolean).join(' · ') : (it.name || it.title || it.id);
    const items = lib[section].map((it) => {
      const box = el('input', { type: 'checkbox', checked: sel.has(it.id) });
      box.addEventListener('change', () => { if (box.checked) sel.add(it.id); else sel.delete(it.id); count.textContent = String(sel.size); });
      return el('label', { className: 'pm-check pm-pick-item' }, [box, el('span', { text: label(it) }),
        rec.has(it.id) ? el('span', { className: 'awd-badge awd-badge-accent', text: t('panel.gen.recommended') }) : null]);
    });
    const count = el('span', { className: 'awd-badge', text: String(sel.size) });
    return el('details', { className: 'awd-card pm-pick', open: false }, [
      el('summary', {}, [t('panel.section.' + section) + ' ', count]),
      items.length ? el('div', { className: 'pm-pick-list' }, items) : el('p', { className: 'hint', text: t('panel.lib.empty.' + section) })]);
  }

  function renderQuotePick() {
    const s = el('select', { className: 'awd-select' }, [el('option', { value: '', text: t('panel.gen.noQuote') })]
      .concat(state.library.quotes.map((q) => el('option', { value: q.id, text: q.name, selected: q.id === state.quoteId }))));
    const preview = el('div', { className: 'pm-quote-preview' });
    const draw = async () => {
      preview.textContent = '';
      if (!state.quoteId) return;
      try { preview.appendChild(quoteTable(await computeQuote(state.quoteId))); } catch (e) { preview.appendChild(el('p', { className: 'pm-error', text: errText(e) })); }
    };
    s.addEventListener('change', () => { state.quoteId = s.value; persistTemplatePrefs(); draw(); });
    draw();
    return el('div', { className: 'awd-card pm-pick' }, [el('h2', { text: t('panel.section.quotes') }), s, preview]);
  }

  function writeSamples() {
    run(async () => {
      const res = await tool('templates.sample');
      await loadFiles(true);
      state.gen.word = res.paths[0];
      state.gen.ppt = res.paths[1];
      persistTemplatePrefs();
      notice(t('panel.gen.samplesWritten', { paths: res.paths.join(sep()) }), 'info');
    });
  }

  function generate(kind, skipAliasPrompt) {
    ensureSelection();
    const g = state.gen;
    const sel = state.selection;
    if (!g.client.trim()) { notice(t('panel.err.required', { field: t('panel.gen.client') }), 'warn'); return; }
    const params = {
      kind, template: kind === 'docx' ? g.word : g.ppt, client: g.client.trim(), project: g.project.trim(),
      credentialIds: Array.from(sel.credentials), lawyerIds: orderLawyers(Array.from(sel.lawyers)),
      qualificationIds: Array.from(sel.qualifications), serviceIds: Array.from(sel.services),
      quoteId: state.quoteId, outward: g.outward, hideAmounts: g.hideAmounts, includeMatrix: g.includeMatrix
    };
    const lib = combined();
    params.externalCredentials = lib.credentials.filter((c) => c.shared && sel.credentials.has(c.id));
    params.externalLawyers = lib.lawyers.filter((l) => l.shared && sel.lawyers.has(l.id));
    const usedCloudIds = params.externalCredentials.concat(params.externalLawyers).map((x) => x.cloudId);
    const go = () => run(async () => {
      persistTemplatePrefs();
      state.progress = t('panel.progress.generate');
      render();
      const res = await tool('generate', params);
      if (usedCloudIds.length) {
        try { await cloud('pitch.recordUse', { ids: usedCloudIds, label: (g.project || g.client).slice(0, 200) }); } catch (e) { /* non-blocking */ }
      }
      state.results.unshift(Object.assign({ kind, outward: g.outward }, res));
      state.results = state.results.slice(0, 4);
      if (kind === 'docx' && state.matrix.draftReview) {
        const q = state.library.quotes.find((x) => x.id === params.quoteId);
        state.matrix.draftReview = Object.assign({}, state.matrix.draftReview, {
          auto: false, missing: res.missing || [], quoteName: q ? q.name : '', quoteTotal: String((res.quote && res.quote.total) || ''), quotePending: false,
          quoteLoose: !core.isFixedQuote(q)
        });
        saveMatrixSoon(projectGen);
      }
      await loadFiles(true);
      try { await awd.ui.openFile(res.path); } catch (e) { /* non-blocking */ }
      notice(t('panel.gen.done', { path: res.path }),
        (res.leaks && res.leaks.length) || (res.unknownPlaceholders && res.unknownPlaceholders.length) || (res.missingAliases && res.missingAliases.length) ? 'warn' : 'info');
    });
    const missing = !skipAliasPrompt && g.outward ? core.missingAliases(lib, params.credentialIds) : [];
    if (missing.length) {
      confirmBar(t('panel.gen.missingAlias', { list: missing.map((c) => c.title).join(sep2()) }), [
        [t('panel.gen.continue'), go, 'awd-btn-primary'], [t('panel.gen.fixAlias'), () => { state.tab = 'library'; state.section = 'credentials'; render(); }]]);
    } else go();
  }

  function orderLawyers(ids) {
    const rec = (state.recommended && state.recommended.lawyers) || [];
    return ids.slice().sort((a, b) => (rec.indexOf(a) < 0 ? 99 : rec.indexOf(a)) - (rec.indexOf(b) < 0 ? 99 : rec.indexOf(b)));
  }

  function renderResult(r) {
    const card = el('div', { className: 'awd-card pm-result' }, [
      el('div', { className: 'awd-card-header' }, [el('h2', { className: 'awd-card-title', text: t(r.kind === 'docx' ? 'panel.gen.resultWord' : 'panel.gen.resultPpt') }),
        el('div', { className: 'pm-actions' }, [btn(t('panel.gen.open'), () => awd.ui.openFile(r.path).catch((e) => notice(errText(e), 'error'))),
          r.kind === 'pptx' ? btn(t('panel.gen.polish'), () => awd.chat.send(t('panel.gen.polishPrompt', { path: r.path })).catch((e) => notice(errText(e), 'error'))) : null])]),
      el('p', { className: 'pm-path', text: r.path }),
      r.quote && r.quote.total && !r.quote.pending ? el('p', { text: t('panel.quote.total', { total: r.quote.total, upper: r.quote.upper }) }) : null
    ]);
    if (r.outward) card.appendChild(el('p', { className: r.leaks.length ? 'pm-error' : 'pm-ok', text: r.leaks.length ? t('panel.gen.leaks', { list: r.leaks.join(sep2()) }) : t('panel.gen.noLeaks') }));
    else card.appendChild(el('p', { className: 'pm-warn', text: t('panel.gen.internal') }));
    if (r.overflowSlides && r.overflowSlides.length) card.appendChild(el('p', { className: 'pm-warn', text: t('panel.gen.overflow', { list: r.overflowSlides.join(sep()) }) }));
    if (r.unknownPlaceholders && r.unknownPlaceholders.length) card.appendChild(el('p', { className: 'pm-warn', text: t('panel.gen.unknown', { list: r.unknownPlaceholders.join(' ') }) }));
    if (r.kind === 'docx') card.appendChild(renderSensitive(r));
    return card;
  }

  function renderSensitive(r) {
    const st = state.sensitive[r.path] || (state.sensitive[r.path] = {});
    const details = el('details', { className: 'pm-sensitive' }, [el('summary', { text: t('panel.sens.heading') })]);
    const labels = {};
    const strategies = async () => (await awd.services.request('sensitive', 'options', {}) || [])
      .map((o) => { labels[o.value] = o.label || o.value; return o.value; }).filter((v) => !['CHINESE_NAME', 'COMPANY'].includes(v));
    details.appendChild(el('div', { className: 'pm-actions' }, [btn(t('panel.sens.preview'), () => run(async () => {
      const result = await awd.services.request('sensitive', 'preview', { fileId: r.fileId, strategies: await strategies(), mode: 'TOKEN',
        customTerms: core.secretNames(state.library), excludedTerms: [] }, { timeoutMs: 300000 });
      st.counts = Object.fromEntries(Object.entries((result && result.counts) || {}).map(([k, v]) => [labels[k] || k, v]));
    }))]));
    if (st.counts) {
      const entries = Object.entries(st.counts);
      details.appendChild(el('p', { text: entries.length ? t('panel.sens.counts', { list: entries.map(([k, v]) => k + ' ' + v).join(sep()) }) : t('panel.sens.none') }));
      const pwd = el('input', { className: 'awd-input', type: 'password', autocomplete: 'new-password', placeholder: t('panel.sens.password') });
      details.appendChild(el('div', { className: 'pm-toolbar' }, [pwd, btn(t('panel.sens.redact'), () => {
        if (!pwd.value) { notice(t('panel.sens.passwordRequired'), 'warn'); return; }
        const password = pwd.value;
        run(async () => {
          const out = await awd.services.request('sensitive', 'redact', { fileId: r.fileId, strategies: await strategies(), mode: 'TOKEN',
            customTerms: core.secretNames(state.library), excludedTerms: [], password }, { timeoutMs: 300000 });
          const file = out && out.file;
          st.copy = file ? (file.name || '') : '';
          await loadFiles(true);
          const hit = state.files.find((f) => file && f.name === file.name);
          if (hit) awd.ui.openFile(hit.path).catch(() => {});
          notice(t('panel.sens.done', { name: st.copy }), 'info');
        });
      })]));
    }
    return details;
  }

  // ---------- 启动 ----------

  function applyStatic() {
    document.documentElement.lang = locale;
    document.documentElement.dir = locale === 'ar-SA' ? 'rtl' : 'ltr';
    document.querySelectorAll('[data-i18n]').forEach((n) => { n.textContent = t(n.dataset.i18n); });
    document.title = t('panel.title');
  }

  async function handleFilesChanged() {
    if (state.busy || !state.projectId) return;
    const prevKnown = new Set(state.knownFilePaths);
    await loadFiles(false);
    const dropped = leadsCore.detectNewTenderFiles(state.files, prevKnown, state.tenderPath);
    state.knownFilePaths = new Set(state.files.map((f) => f.path));
    if (dropped.length && (state.leads.activeLeadSourceUrl || hasActiveLeadProject() || state.matrix.items.length || state.matrix.autoDraft)) {
      state.leads.droppedRfpPath = dropped[0].path;
      triggerDroppedRfpAutoComplete(dropped[0].path);
    } else {
      render();
    }
  }

  async function boot() {
    const ctx = await awd.ready();
    locale = (ctx && ctx.language) || 'zh-CN';
    state.projectId = (ctx && (ctx.projectId || ctx.openProjectId)) || '';
    state.accountKey = (ctx && ctx.accountKey) ? String(ctx.accountKey) : 'local';
    applyStatic();
    let userPickedTab = false;
    document.querySelectorAll('.pm-tabs [role=tab]').forEach((b) => b.addEventListener('click', () => {
      userPickedTab = true;
      state.tab = b.dataset.tab;
      state.editing = null;
      confirmBar('');
      if (state.tab === 'leads') {
        probeBidLeadsStatus().then(() => {
          if (!state.leads.searchedOnce && state.leads.status && state.leads.status.available) searchLeads('auto');
          else render();
        });
      } else if (state.tab !== 'library' && state.tab !== 'leads') {
        loadFiles(false).then(render);
      }
      render();
    }));

    await loadPreferences();
    await loadAll();
    await initLeadsProfile();
    await probeCloud();
    await probeBidLeadsStatus();

    // MF1：切进目标项目后自动接续 Steps 2-4；不设 5 分钟硬过期，也不在成功前清除 pendingAutoBid
    const pending = await autoBid.readStorageJson(awd, sKey('pendingAutoBid'), null);
    const pendingMatches = pending && pending.lead && state.projectId
      && String(pending.projectId) === String(state.projectId)
      && (!pending.accountKey || String(pending.accountKey) === String(state.accountKey));
    if (pendingMatches && (pending.status === 'failed' || (!pending.priceShown && !pending.noticePath))) {
      state.leads.failedPendingJob = pending;
      state.tab = state.matrix.items.length ? 'tender' : 'generate';
      render();
    } else if (pendingMatches) {
      prepareBidFromLead(pending.lead, true, pending.priceShown, String(pending.connectionRevision || ''));
    } else if (noBodyJob()) {
      state.leads.failedPendingJob = noBodyJob();
      if (!userPickedTab) state.tab = 'generate';
      render();
    } else if (state.matrix.items.length && !userPickedTab) {
      state.tab = 'tender';
      render();
    } else {
      state.tab = 'leads';
      render();
      if (state.leads.status && state.leads.status.available) {
        searchLeads('auto');
      }
    }

    try { awd.events.on('files.changed', () => { handleFilesChanged(); }); } catch (e) { /* older host */ }
    try {
      awd.events.on('settings.changed', () => {
        probeBidLeadsStatus().then(render);
      });
    } catch (e) { /* older host */ }
    try {
      awd.events.on('account.changed', async (data) => {
        clearTimeout(matrixTimer);
        projectGen++;
        leadsGen++;
        searchSeq++;
        accountEpoch++;
        lastConnectionKey = '';
        state.cancelled = true;
        if (data && data.accountKey) state.accountKey = String(data.accountKey);
        state.leads.status = null;
        state.leads.items = [];
        state.leads.ranked = [];
        state.leads.searchedOnce = false;
        state.leads.loading = false;
        state.leads.projectsByLead = {};
        state.leads.profileCache = null;
        state.leads.failedPendingJob = null;
        state.leads.failedDroppedRfp = null;
        state.lawfirmOverview = null;
        leadCache.clear();
        await loadPreferences();
        await loadAll();
        await initLeadsProfile();
        await probeBidLeadsStatus();
        render();
      });
    } catch (e) { /* older host */ }
    if (typeof document !== 'undefined' && typeof document.addEventListener === 'function') {
      // 宿主只在焦点刚移进面板时认得这次点击；先还回去，浏览器接着会把焦点移进来，
      // 刚点过页签或勾选框的律师就不用点第二次「准备投标」（dev-board#2934）
      document.addEventListener('pointerdown', (e) => {
        if (e.target && e.target.closest && e.target.closest('button') && window.parent && window.parent !== window) window.parent.focus();
      }, true);
      document.addEventListener('visibilitychange', () => {
        if (document.visibilityState === 'visible' && state.tab === 'leads' && Date.now() - lastStatusProbeAt > 5000) {
          probeBidLeadsStatus().then(render);
        }
      });
    }
    try {
      awd.events.on('project.switched', async (data) => {
        clearTimeout(matrixTimer);
        projectGen++;
        state.cancelled = true;
        state.projectId = (data && (data.projectId || data.openProjectId)) || '';
        state.results = [];
        state.sensitive = {};
        state.draftSource = null;
        state.nudge = '';
        state.nudgeFor = '';
        state.leads.droppedRfpPath = '';
        state.leads.pendingManualUpdate = false;
        state.leads.failedPendingJob = null;
        state.leads.failedDroppedRfp = null;
        state.gen = { client: '', project: '', word: state.prefs.wordTemplate || 'sample', ppt: state.prefs.pptTemplate || 'sample', outward: true, hideAmounts: false, includeMatrix: true };
        await loadAll();
        state.leads.failedPendingJob = noBodyJob();
        render();
      });
    } catch (e) { /* older host */ }
  }

  boot().catch((e) => notice(errText(e), 'error'));
})();
