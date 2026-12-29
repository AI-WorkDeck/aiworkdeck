// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 表格审阅面板（0.3.0）：表始终在屏幕上；点格子在右侧栏看短答案、理由和原文上下文；
// 表存在宿主文档库（docs.*），逐份读取由宿主运行（extract.*），插件只渲染和记录律师的确认与修改。
(function () {
  'use strict';

  const M = window.AWD_TR_MODEL;
  const TPL = window.AWD_TR_TEMPLATES;
  const G = window.AWD_TR_GRID;
  const XLSX = window.AWD_TR_XLSX;
  const DOCX = window.AWD_TR_DOCX;
  const CV = window.AWD_TR_COLVIEW;
  const AUTH = window.AWD_TR_AUTHORING;
  const { h, ic } = window.AWD_TR_UI;
  const L10N = window.AWD_TR_L10N || {};
  const B = window.AWD_TR_BRIDGE.create(window.awd, M.KIND);
  const POLL_MS = window.__TR_POLL_MS__ || 1500;
  const ROW_H = 72;

  // ---------------------------------------------------------------- 文案
  let locale = 'zh-CN';
  function t(key, params) {
    const hit = (L10N[locale] || {})[key] ?? (L10N['en-US'] || {})[key] ?? (L10N['zh-CN'] || {})[key] ?? key;
    return (window.awd?.brandText || String)(String(hit)).replace(/\{(\w+)\}/g, (m, k) => (params && params[k] != null ? String(params[k]) : m));
  }
  const isZh = () => locale.startsWith('zh');

  // ---------------------------------------------------------------- 状态
  const S = {
    projectId: '', phase: 'loading', tables: [], T: null,
    files: new Map(), cells: new Map(), seq: 0,
    run: null, runFiles: new Map(), runLabel: null, startedRunId: null, confirmAsked: new Set(),
    optimisticPending: null,
    ai: { ready: true }, ui: { search: '', assignee: 'all', chip: null, filters: {}, sort: null, nlFilter: null },
    rows: [], sel: null, panel: null, panelW: 400, editing: false, draftShort: null, editQ: null, renaming: false,
    advColOpen: false, drl: null, drlSeq: 0, grpSel: new Set(), grpManualOpen: false, grpSearch: '', grpLimit: 100,
    draftAdv: {}, optimisticToken: null,
    fileList: [], menu: null, toast: null, setup: null, passages: new Map(), justFilled: new Map(), pendingDelete: null, busy: false, fatal: null,
    drafts: {}, rereads: new Map(), rate: null, scanSeen: new Set(),
    askTab: 'ask', askBusy: false, askResult: null, askError: '',
    batchBusy: false, batchPreview: null, batchOverride: false, lastBatch: null,
    ddBusy: false, ddScope: 'all', ddLang: '', ddResult: null,
    // Track C: collaboration & external share
    collabOk: false, members: [], currentUserId: null, canWrite: true, canShare: false,
    assignments: new Map(), selRows: new Set(), commentCounts: new Map(),
    cellTab: 'details', cellComments: new Map(), cellAudit: new Map(), replyTo: null,
    exportIncludeComments: false, exportIncludeAudit: false, shares: [], sharesLoading: false, lastCreatedShare: null, shareDraft: null,
    // P1-6: Column View & Show Verification heat-view
    viewMode: 'grid', colViewColId: null, colViewFilter: 'all', showVerification: false,
    // Item 410: guided column builder, improve prompt, custom enums/formats/manual, table instructions, team templates
    tableInstOpen: false, colTypeDraft: { nc: {}, eq: {} }, improveState: { nc: {}, eq: {} }, improveSeq: 0,
    guided: null, guidedSeq: 0,
    teamTemplates: [], tplLoading: false, tplBusy: false, tplPanelMode: 'browse', tplDraft: null, tplDelId: null, tplApplyInst: true,
    notifications: [], unread: 0, notificationPage: 0, notificationMore: false, notificationBusy: false, notificationError: null
  };
  const ctx = () => ({
    files: S.files, cells: S.cells, cols: S.T ? S.T.cols : [], rows: S.T ? S.T.rows : [],
    rv: S.T ? S.T.rv : new Map(), run: S.run, runFiles: S.runFiles,
    optimisticPending: S.optimisticPending,
    assignments: S.assignments, currentUserId: S.currentUserId,
    tableInstructions: S.T && S.T.meta ? S.T.meta.tableInstructions || '' : ''
  });
  const app = document.getElementById('app');
  const $ = (sel) => app.querySelector(sel);
  let grid = null;
  let pollTimer = 0;
  let polling = false; let pollAgain = false;
  let onResizeTimer = 0;

  // ---------------------------------------------------------------- 工具
  function errText(e) {
    const code = e && e.code;
    if (code === 'unknown_method') return t('panel.err.upgrade');
    if (code === 'permission_denied') return t('panel.err.permission');
    if (code === 'quota_exceeded') return t('panel.err.quota');
    if (code === 'ai_unavailable') return t('panel.err.aiUnavailable');
    if (code === 'no_project') return t('panel.err.noProject');
    if (code === 'not_found') return t('panel.err.notFound');
    return t('panel.err.generic');
  }
  function money(cents, currency) {
    if (cents == null || !isFinite(cents) || !currency) return '';
    const v = cents / 100;
    try {
      return new Intl.NumberFormat(locale, { style: 'currency', currency, minimumFractionDigits: 2, maximumFractionDigits: v < 0.1 ? 3 : 2 }).format(v);
    } catch (e) { return currency + ' ' + v.toFixed(2); }
  }
  function when(iso) {
    if (!iso) return '';
    const d = new Date(iso);
    if (isNaN(d)) return '';
    try { return new Intl.DateTimeFormat(locale, { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' }).format(d); } catch (e) { return d.toISOString().slice(0, 16); }
  }
  function toast(text, act, fn, ms) {
    clearTimeout(toast.timer);
    S.toast = { text, act, fn };
    renderToast();
    toast.timer = setTimeout(() => { S.toast = null; renderToast(); }, ms || 4000);
  }
  const fileTag = (ext) => ({ pdf: 'PDF', xls: 'XLS', xlsx: 'XLS', csv: 'XLS', ppt: 'PPT', pptx: 'PPT', txt: 'TXT', md: 'TXT' }[ext] || 'DOC');
  const fileCls = (ext) => ({ pdf: 'pdf', xls: 'xlsx', xlsx: 'xlsx', csv: 'xlsx', ppt: 'pptx', pptx: 'pptx' }[ext] || 'docx');
  const prettyFolder = (f) => f.split('/').filter(Boolean).map((s) => s.replace(/^\d+(\.\d+)*[-_. ]+/, '')).join(' / ');

  // ---------------------------------------------------------------- 启动
  async function start() {
    const c = await window.awd.ready();
    locale = (c && c.language) || 'zh-CN';
    S.projectId = (c && c.projectId) || '';
    document.documentElement.lang = locale;
    document.documentElement.dir = locale === 'ar-SA' ? 'rtl' : 'ltr';
    document.title = t('panel.title');
    if (!S.projectId) { S.phase = 'message'; S.fatal = t('panel.err.noProject'); return render(); }
    try {
      S.tables = await B.listTables();
    } catch (e) {
      S.phase = 'message';
      S.fatal = e && e.code === 'unknown_method' ? t('panel.err.upgrade') : errText(e);
      return render();
    }
    await loadFiles();
    await refreshAi();
    try { const r = await window.awd.storage.get('rate'); if (r && r.centsPerCall > 0 && r.currency) S.rate = r; } catch (e) { /* 没记过单价 */ }
    // 这台设备上的宿主回过 ui.openSettings unknown_method：宿主能力表没变就不再给按钮（review-2414 #2）
    try { const n = await window.awd.storage.get('noOpenSettings'); if (n && n.caps === hostCaps()) S.noOpenSettings = true; } catch (e) { /* 没记过 */ }
    await migrateLegacy();
    if (S.tables.length) {
      let last = null;
      try { last = await window.awd.storage.get('last:' + S.projectId); } catch (e) { /* 没有就算了 */ }
      const pick = S.tables.find((d) => d.id === last) || S.tables.slice().sort((a, b) => String(b.updatedAt).localeCompare(String(a.updatedAt)))[0];
      await openTable(pick.id);
    } else {
      openSetup(null);
    }
    // 宿主在窗口回到前台、刷新文件时发 files.changed：有筛选时同数据变化一样不增删行、不关修改框（review-2414 #1）
    const onFilesRefresh = () => {
      loadFiles().then(async () => {
        await refreshPlaybookVersions();
        if (S.phase === 'grid') {
          if (viewFrozen()) refreshAfterData(new Set(S.rows.map((r) => r.fileId)));
          else { renderGridRows(); renderBanner(); if (S.panel === 'files') renderSide(); }
        } else if (S.phase === 'setup') render();
      });
    };
    try { window.awd.events.on('files.changed', onFilesRefresh); } catch (e) { /* 旧宿主没有事件通道 */ }
    // 左侧文件树默认折叠时，磁盘新增迟到合同不会触发宿主 FileTree 刷新；在切回前台/可见时与空闲低频检查自动刷新 Sync 横幅（dev-board#2569）
    let lastAutoFileCheck = 0;
    let fileCheckInFlight = false;
    const maybeRefreshFiles = (force) => {
      if (fileCheckInFlight || S.phase !== 'grid' || !S.T || S.busy || M.isActiveRun(S.run)) return;
      if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
      const now = Date.now();
      if (!force && now - lastAutoFileCheck < 4000) return;
      lastAutoFileCheck = now;
      fileCheckInFlight = true;
      const prevSig = (S.fileList || []).map((f) => f.id + ':' + f.path).join('|');
      loadFiles().then(async () => {
        if (S.phase !== 'grid' || !S.T) return;
        const nextSig = (S.fileList || []).map((f) => f.id + ':' + f.path).join('|');
        if (nextSig !== prevSig) {
          await refreshPlaybookVersions();
          if (viewFrozen()) refreshAfterData(new Set(S.rows.map((r) => r.fileId)));
          else { renderGridRows(); renderBanner(); if (S.panel === 'files') renderSide(); }
        } else if (force) {
          renderBanner();
          if (S.panel === 'files') renderSide();
        }
      }).finally(() => { fileCheckInFlight = false; });
    };
    S.refreshFilesForSync = maybeRefreshFiles;
    if (typeof window !== 'undefined' && window.addEventListener) {
      window.addEventListener('focus', () => maybeRefreshFiles(false));
    }
    if (typeof document !== 'undefined' && document.addEventListener) {
      document.addEventListener('visibilitychange', () => {
        if (document.visibilityState === 'visible') maybeRefreshFiles(false);
      });
    }
    if (typeof setInterval === 'function') {
      const syncTimer = setInterval(() => maybeRefreshFiles(false), 8000);
      if (syncTimer && typeof syncTimer.unref === 'function') syncTimer.unref();
    }
    // 右侧 AI 助手点击格级引用 [[cell:tableId:fileId:colId|...]] 时跳回精确行列并打开出处栏（dev-board#2557）
    try {
      window.awd.events.on('sidebar.command', (cmd) => {
        if (!cmd) return;
        if (cmd.command === 'focus-cell') focusCellFromCitation(cmd.tableId, cmd.fileId, cmd.colId);
        if (cmd.command === 'message-open' && cmd.view === 'table') jumpNotification(cmd).catch(e => toast(errText(e)));
      });
    } catch (e) { /* 旧宿主没有事件通道 */ }
    const notificationTimer = setInterval(() => { if (!document.hidden && S.collabOk) loadNotifications(); }, 60000);
    window.addEventListener('pagehide', () => clearInterval(notificationTimer), { once: true });
    window.addEventListener('focus', () => { if (S.collabOk) loadNotifications(); });
  }

  /** 按路径分段自然排序（文件夹同组聚拢、数值序），避免后端列表顺序把同一文件夹打散成轮询穿插（film r3 #1） */
  function comparePaths(a, b, cmp) {
    const ap = String(a || '').split('/');
    const bp = String(b || '').split('/');
    const n = Math.min(ap.length - 1, bp.length - 1);
    for (let i = 0; i < n; i++) {
      const d = cmp(ap[i], bp[i]);
      if (d) return d;
    }
    if (ap.length !== bp.length) return ap.length - bp.length;
    return cmp(ap[ap.length - 1], bp[bp.length - 1]);
  }
  async function loadFiles() {
    try {
      const list = await window.awd.files.list();
      let coll = null;
      try { if (typeof Intl !== 'undefined') coll = new Intl.Collator(locale || undefined, { numeric: true }); } catch (e) { coll = null; }
      const cmp = (a, b) => (coll ? coll.compare(a, b) : a.localeCompare(b));
      S.fileList = (list || [])
        .filter((f) => f && f.id != null && M.isReadable(f.path))
        .map((f) => ({ id: String(f.id), path: f.path, name: f.name || String(f.path).split('/').pop(), size: f.size }))
        .sort((a, b) => comparePaths(a.path, b.path, cmp) || cmp(a.id, b.id));
      S.files = new Map(S.fileList.map((f) => [f.id, f]));
    } catch (e) {
      S.fileList = S.fileList || [];
    }
  }
  async function refreshPlaybookVersions() {
    if (!S.T || !S.T.cols.some((c) => c.playbookFileId)) return;
    const tableId = S.T.id;
    try {
      const res = await B.results(tableId, 0);
      if (!S.T || S.T.id !== tableId) return;
      const changed = mergeCells(res.cells);
      S.seq = Math.max(S.seq, res.maxSeq);
      refreshAfterData(changed);
    } catch (e) { /* Preserve the previous result until the host is available again. */ }
  }

  async function refreshAi() {
    try { S.ai = await B.aiStatus(); } catch (e) { S.ai = { ready: true }; }
  }

  /**
   * 0.1.2 存在插件 KV 里的表：本机有旧数据就导入一张「审阅表（旧版迁移）」（项目里已有别人建的表也导入；KV 是每台设备各自的），
   * 全部写进去后才清掉 KV；中途失败删掉半成品，旧数据留着下次重试（review-2407 #5）
   */
  async function migrateLegacy() {
    let saved = null;
    try { saved = await window.awd.storage.get('review:' + S.projectId); } catch (e) { return; }
    const words = (k) => Object.keys(L10N).map((l) => (L10N[l] || {})[k]).filter(Boolean);
    const plan = M.migrateLegacy(saved, S.fileList || [], { yes: words('panel.v.yes'), no: words('panel.v.no'), colName: (n) => t('panel.table.colN', { n }) });
    if (!plan || !plan.cols) return;
    let doc = null;
    try {
      doc = await B.create(t('panel.table.migratedName'));
      await B.patch(doc.id, plan.set);
      await window.awd.storage.set('review:' + S.projectId, null);
      S.migrated = true;
    } catch (e) {
      if (doc && !S.migrated) { try { await B.remove(doc.id); } catch (e2) { /* 删不掉就留着，旧数据还在 */ } }
      toast(errText(e));
    }
    try { S.tables = await B.listTables(); } catch (e) { /* 用原来的清单 */ }
  }

  async function openTable(id, noFallback) {
    S.busy = true;
    stopPolling();
    let loaded;
    try {
      await commitPendingDelete();
      loaded = await B.loadEntries(id);
    } catch (e) {
      // 表已被删除或网络断了：不要卡在 busy（review-2407 #6）
      S.busy = false;
      toast(errText(e));
      try { S.tables = await B.listTables(); } catch (e2) { /* 下次再刷新 */ }
      if (S.T && S.phase === 'grid') { render(); if (M.isActiveRun(S.run)) startPolling(); }
      else if (!noFallback && S.tables.some((d) => d.id !== id)) return openTable(S.tables.find((d) => d.id !== id).id, true);
      else openSetup(null);
      return;
    }
    const { doc, entries } = loaded;
    S.T = M.tableFromEntries(doc, entries);
    S.cells = new Map(); S.seq = 0; S.run = null; S.runFiles = new Map(); S.runLabel = null; S.optimisticPending = null; S.passages = new Map();
    S.sel = null; S.panel = null; S.editing = false; S.editQ = null; S.menu = null; S.drl = null; S.grpSel = new Set();
    S.assignments = new Map(); S.selRows = new Set(); S.commentCounts = new Map();
    S.cellTab = 'details'; S.cellComments = new Map(); S.cellAudit = new Map(); S.replyTo = null;
    S.shares = []; S.lastCreatedShare = null; S.shareDraft = null;
    S.viewMode = 'grid'; S.colViewColId = null; S.colViewFilter = 'all';
    if (CV) await CV.loadVerificationPref(cvApi);
    const v = S.T.view || {};
    S.ui = { search: '', assignee: 'all', chip: null, filters: v.filters || {}, sort: v.sort || null, nlFilter: null };
    S.askResult = null; S.askError = ''; S.batchPreview = null; S.batchOverride = false; S.lastBatch = null; S.ddResult = null;
    try { await window.awd.storage.set('last:' + S.projectId, id); } catch (e) { /* KV 满了不影响 */ }
    if (!S.T.cols.length || !S.T.rows.length) { S.busy = false; return openSetup(S.T); }
    try {
      const res = await B.results(S.T.id, 0);
      mergeCells(res.cells, true);
      S.seq = res.maxSeq;
      applyStatus(await B.status({ tableId: S.T.id }));
      noteFinishedRun();
    } catch (e) { toast(errText(e)); }
    await loadCollabState(S.T.id);
    S.phase = 'grid';
    S.busy = false;
    render();
    if (M.isActiveRun(S.run)) startPolling();
    if (S.migrated) { S.migrated = false; toast(t('panel.toast.migrated'), null, null, 8000); }
  }

  async function loadCollabState(tableId) {
    try {
      const [mRes, aRes, cRes] = await Promise.all([
        B.members(),
        B.listAssignments(tableId),
        B.commentCounts(tableId)
      ]);
      if (!S.T || S.T.id !== tableId) return;
      S.collabOk = true;
      S.members = (mRes && Array.isArray(mRes.members)) ? mRes.members : [];
      S.currentUserId = mRes && mRes.currentUserId != null ? mRes.currentUserId : null;
      S.canWrite = mRes ? mRes.canWrite !== false : true;
      S.canShare = !!(mRes && mRes.canShare);
      S.assignments = new Map();
      const amap = (aRes && aRes.assignments) || {};
      Object.keys(amap).forEach((fid) => { if (amap[fid]) S.assignments.set(String(fid), amap[fid]); });
      S.commentCounts = new Map();
      const cmap = (cRes && cRes.counts) || {};
      Object.keys(cmap).forEach((k) => { if (cmap[k]) S.commentCounts.set(k, cmap[k]); });
      await loadNotifications();
    } catch (e) {
      if (e && e.code === 'unknown_method') S.collabOk = false;
    }
  }

  async function loadNotifications(more) {
    if (S.notificationBusy) return;
    S.notificationBusy = true; S.notificationError = null;
    if (S.menu && S.menu.type === 'notifications') renderMenu();
    try {
      const page = more ? S.notificationPage + 1 : 0;
      const res = await B.notifications(page);
      S.notifications = more ? S.notifications.concat(res.notifications || []) : (res.notifications || []);
      S.unread = res.unread || 0; S.notificationPage = page; S.notificationMore = !!res.hasMore;
    } catch (e) {
      S.notificationError = errText(e);
      if (e && e.code === 'permission_denied') { S.notifications = []; S.unread = 0; }
    } finally {
      S.notificationBusy = false;
      if (S.phase === 'grid') renderTop();
      if (S.menu && S.menu.type === 'notifications') renderMenu();
    }
  }

  async function jumpNotification(target) {
    if (!target || !target.tableId) return false;
    if (!S.T || String(S.T.id) !== String(target.tableId)) await openTable(String(target.tableId), true);
    if (!S.T || String(S.T.id) !== String(target.tableId)) return false;
    if (target.fileId && !await focusCellFromCitation(target.tableId, target.fileId,
      target.columnId || (S.T.cols[0] && S.T.cols[0].id))) return false;
    if (target.columnId && target.fileId) { S.cellTab = 'comments'; const cc = curCell(); if (cc) loadCellComments(cc.r.fileId, cc.c.id); renderSide(); }
    return true;
  }

  async function openNotification(id, jump) {
    const item = S.notifications.find(n => n.id === id); if (!item) return;
    try {
      if (jump) { closeMenu(); if (!await jumpNotification(item.target)) return; }
      await B.readNotification(id);
      if (!item.read) { item.read = true; S.unread = Math.max(0, S.unread - 1); }
      renderTop(); renderMenu();
    } catch (e) { toast(errText(e)); }
  }

  async function exportAudit(format) {
    const tableId = S.T && S.T.id; if (!tableId) return;
    toast(t('panel.toast.exporting'));
    try {
      const events = await window.AWD_TR_AUDIT.load(B, tableId);
      const content = format === 'csv' ? window.AWD_TR_AUDIT.csv(events) : JSON.stringify(events, null, 2);
      await window.awd.call('files.download', { name: 'audit-' + stamp() + '.' + format, data: new TextEncoder().encode(content) });
    } catch (e) { if (!e || e.code !== 'cancelled') toast(errText(e)); }
  }

  async function assignRowsAction(fileIds, assigneeUserId) {
    if (!S.T || !S.collabOk || !fileIds.length) return;
    try {
      const res = await B.assignRows(S.T.id, fileIds, assigneeUserId);
      const updated = (res && res.assignments) || {};
      Object.keys(updated).forEach((fid) => {
        if (updated[fid]) S.assignments.set(String(fid), updated[fid]);
        else S.assignments.delete(String(fid));
      });
      S.selRows.clear();
      // Invalidate cached audit for affected rows
      fileIds.forEach((fid) => {
        S.cellAudit.forEach((_, k) => { if (k.startsWith(String(fid) + ':')) S.cellAudit.delete(k); });
      });
      refreshAfterData(new Set(fileIds.map(String)));
      renderBatchBar();
      const targetMember = assigneeUserId == null ? null : S.members.find((m) => String(m.userId) === String(assigneeUserId));
      toast(targetMember ? t('panel.assign.toastAssigned', { n: fileIds.length, who: targetMember.displayName }) : t('panel.assign.toastCleared', { n: fileIds.length }));
    } catch (e) {
      toast(errText(e));
    }
  }

  function recordAuditSafe(fileId, colId, eventType, oldValue, newValue, detail, tableId) {
    const tid = tableId || (S.T && S.T.id);
    if (!tid || !S.collabOk) return;
    const k = M.cellKey(fileId, colId);
    B.recordAudit(tid, { fileId, columnId: colId, eventType, oldValue, newValue, detail })
      .then((res) => {
        if (!S.T || S.T.id !== tid) return;
        if (res && res.event) {
          const cached = S.cellAudit.get(k);
          if (cached && Array.isArray(cached.list)) cached.list.unshift(res.event);
          if (S.panel === 'cell' && S.cellTab === 'audit' && S.sel && S.sel.row === String(fileId) && S.sel.col === colId) renderSide();
        }
      })
      .catch(() => { /* best effort */ });
  }

  async function loadCellComments(fileId, colId) {
    if (!S.T || !S.collabOk) return;
    const k = M.cellKey(fileId, colId);
    S.cellComments.set(k, { loading: true, list: (S.cellComments.get(k) || {}).list || [] });
    if (S.panel === 'cell' && S.cellTab === 'comments') renderSide();
    try {
      const res = await B.listComments(S.T.id, fileId, colId);
      S.cellComments.set(k, { loading: false, list: (res && res.comments) || [] });
    } catch (e) {
      S.cellComments.set(k, { loading: false, list: [] });
      toast(errText(e));
    }
    if (S.panel === 'cell' && S.cellTab === 'comments') renderSide();
  }

  async function submitComment() {
    const cc = curCell();
    if (!cc || !S.T || !S.collabOk) return;
    const inp = $('#cm-body');
    const body = ((inp && inp.value) || '').trim();
    if (!body) return;
    const k = M.cellKey(cc.r.fileId, cc.c.id);
    try {
      const res = await B.addComment(S.T.id, cc.r.fileId, cc.c.id, body, S.replyTo || undefined);
      if (inp) inp.value = '';
      delete S.drafts['cm-body'];
      S.replyTo = null;
      const entry = S.cellComments.get(k) || { loading: false, list: [] };
      if (res && res.comment) entry.list = entry.list.concat([res.comment]);
      S.cellComments.set(k, entry);
      const prev = S.commentCounts.get(k) || { open: 0, total: 0 };
      S.commentCounts.set(k, { open: prev.open + (res && res.comment && !res.comment.parentId ? 1 : 0), total: prev.total + 1 });
      S.cellAudit.delete(k);
      if (grid) grid.patchRows([cc.r.fileId]);
      renderSide();
    } catch (e) {
      toast(errText(e));
    }
  }

  async function toggleCommentResolve(commentId, resolved) {
    const cc = curCell();
    if (!cc || !S.T || !S.collabOk) return;
    const k = M.cellKey(cc.r.fileId, cc.c.id);
    try {
      const res = await B.resolveComment(S.T.id, commentId, resolved);
      const entry = S.cellComments.get(k);
      if (entry && res && res.comment) {
        entry.list = entry.list.map((c) => (c.id === commentId ? res.comment : c));
        const open = entry.list.filter((c) => !c.resolved && !c.parentId).length;
        S.commentCounts.set(k, { open, total: entry.list.length });
      }
      S.cellAudit.delete(k);
      if (grid) grid.patchRows([cc.r.fileId]);
      renderSide();
    } catch (e) {
      toast(errText(e));
    }
  }

  async function loadCellAudit(fileId, colId) {
    if (!S.T || !S.collabOk) return;
    const k = M.cellKey(fileId, colId);
    S.cellAudit.set(k, { loading: true, list: (S.cellAudit.get(k) || {}).list || [] });
    if (S.panel === 'cell' && S.cellTab === 'audit') renderSide();
    try {
      const res = await B.listAudit(S.T.id, fileId, colId, 100);
      S.cellAudit.set(k, { loading: false, list: (res && res.events) || [] });
    } catch (e) {
      S.cellAudit.set(k, { loading: false, list: [] });
      toast(errText(e));
    }
    if (S.panel === 'cell' && S.cellTab === 'audit') renderSide();
  }

  async function loadShares() {
    if (!S.T || !S.collabOk || !S.canShare) return;
    S.sharesLoading = true;
    renderSide();
    try {
      const res = await B.listShares(S.T.id);
      S.shares = (res && res.shares) || [];
    } catch (e) {
      toast(errText(e));
    } finally {
      S.sharesLoading = false;
    }
    if (S.panel === 'share') renderSide();
  }

  async function createShareAction() {
    if (!S.T || !S.collabOk || !S.canShare) return;
    const d = S.shareDraft || defaultShareDraft();
    const selectedColumns = [...d.cols].filter((id) => S.T.cols.some((c) => c.id === id));
    if (!selectedColumns.length) { toast(t('panel.share.errNoCols')); return; }
    const title = (($('#sh-title') || {}).value || d.title || S.T.name || '').trim();
    const passcode = (($('#sh-pass') || {}).value || '').trim();
    if (passcode && passcode.length < 4) { toast(t('panel.share.errPassLen')); return; }
    try {
      const res = await B.createShare(S.T.id, {
        title,
        selectedColumns,
        viewMode: d.viewMode,
        expiresInDays: Number(d.expiresInDays) || 7,
        passcode: passcode || undefined,
        includeQuotes: !!d.includeQuotes,
        allowExport: !!d.allowExport
      });
      S.lastCreatedShare = res;
      if (res && res.share) S.shares = [res.share].concat(S.shares);
      S.shareDraft = defaultShareDraft();
      toast(t('panel.share.toastCreated'));
      renderSide();
    } catch (e) {
      toast(errText(e));
    }
  }

  async function revokeShareAction(shareId) {
    if (!S.T || !S.collabOk || !S.canShare) return;
    try {
      const res = await B.revokeShare(S.T.id, shareId);
      if (res && res.share) {
        S.shares = S.shares.map((s) => (s.id === shareId ? res.share : s));
      }
      if (S.lastCreatedShare && S.lastCreatedShare.share && S.lastCreatedShare.share.id === shareId) {
        S.lastCreatedShare = null;
      }
      toast(t('panel.share.toastRevoked'));
      renderSide();
    } catch (e) {
      toast(errText(e));
    }
  }

  function defaultShareDraft() {
    return {
      title: S.T ? S.T.name : '',
      cols: new Set((S.T ? S.T.cols : []).map((c) => c.id)),
      viewMode: 'SNAPSHOT',
      expiresInDays: 7,
      includeQuotes: false,
      allowExport: false
    };
  }

  // ---------------------------------------------------------------- 运行
  function applyStatus(st) {
    S.run = st && st.run ? st.run : null;
    S.runFiles = new Map(((st && st.files) || []).map((f) => [String(f.fileId), f]));
  }
  function mergeCells(list, initial) {
    const changed = new Set();
    const now = performance.now();
    list.forEach((c) => {
      const k = M.cellKey(c.fileId, c.columnId);
      const prev = S.cells.get(k);
      if (prev && prev.seq != null && c.seq != null && c.seq < prev.seq) return; // 晚到的旧响应不回滚（review-2407 #8）
      S.cells.set(k, c);
      changed.add(String(c.fileId));
      if (!initial && c.status === 'done' && (!prev || prev.status === 'pending' || prev.status === 'running')) S.justFilled.set(k, now);
    });
    return changed;
  }
  function startPolling() {
    stopPolling();
    pollTimer = setTimeout(pollOnce, POLL_MS);
  }
  function stopPolling() { clearTimeout(pollTimer); pollTimer = 0; pollAgain = false; }
  /** 同一时间只有一个轮询在路上；路上时再要求轮询，就在这次回来后立即再跑一次（review-2407 #8） */
  async function pollOnce() {
    clearTimeout(pollTimer); pollTimer = 0;
    if (polling) { pollAgain = true; return; }
    polling = true; pollAgain = false;
    let next = false;
    try { next = await pollStep(); } finally { polling = false; }
    if (!next) return;
    if (pollAgain) { pollAgain = false; pollOnce(); return; }
    if (M.isActiveRun(S.run)) pollTimer = setTimeout(pollOnce, POLL_MS);
    else { noteFinishedRun(); S.startedRunId = null; renderChrome(); }
  }
  async function pollStep() {
    if (!S.T || !S.run) return false;
    const tableId = S.T.id;
    try {
      const st = await B.status({ runId: S.run.id });
      if (!S.T || S.T.id !== tableId) return false;
      applyStatus(st);
      const res = await B.results(tableId, S.seq);
      if (!S.T || S.T.id !== tableId) return false;
      const changed = mergeCells(res.cells);
      S.seq = Math.max(S.seq, res.maxSeq);
      if (S.run && S.run.status === 'awaiting_confirmation' && S.startedRunId === S.run.id && !S.confirmAsked.has(S.run.id)) {
        S.confirmAsked.add(S.run.id);
        confirmRun(true);
      }
      refreshAfterData(changed);
    } catch (e) {
      if (e && e.code === 'not_found') { S.run = null; renderChrome(); return false; }
    }
    return true;
  }

  /** 乐观启动态：点击「加入并运行」「同步」「添加并运行」瞬间即切换为运行中 + 停止按钮，消除 1-2s 未运行闪烁（dev-board#2556） */
  function beginOptimistic(targets, label) {
    const plan = M.runPlan(targets, ctx());
    if (!plan.cells || plan.over) return null;
    const snap = { run: S.run, runFiles: S.runFiles, runLabel: S.runLabel, optimisticPending: S.optimisticPending, cancelled: false };
    S.optimisticToken = snap;
    S.runLabel = label || (plan.columns.length === 1 && plan.files.length > 1 ? plan.columns[0].title : null);
    S.run = { id: '__starting__', status: 'queued', counts: { filesTotal: plan.files.length, filesDone: 0, cellsTotal: plan.cells, cellsDone: 0 } };
    S.runFiles = new Map(plan.files.map((f) => [f, { fileId: f, status: 'queued' }]));
    S.optimisticPending = new Set(targets.map(([f, c]) => M.cellKey(f, c)));
    return snap;
  }
  function rollbackOptimistic(snap) {
    if (!snap) return;
    if (S.optimisticToken === snap) S.optimisticToken = null;
    S.run = snap.run;
    S.runFiles = snap.runFiles;
    S.runLabel = snap.runLabel;
    S.optimisticPending = snap.optimisticPending;
  }
  async function startRun(targets, label, rereads, optimisticSnap) {
    if (optimisticSnap && optimisticSnap.cancelled) return;
    if (!S.T || S.busy) { rollbackOptimistic(optimisticSnap); return; }
    if (!S.ai.ready) { rollbackOptimistic(optimisticSnap); toast(t('panel.err.aiUnavailable')); if (optimisticSnap) renderChrome(); return; }
    if (M.isActiveRun(S.run) && (!S.run || S.run.id !== '__starting__')) { toast(t('panel.toast.busy')); return; }
    const plan = M.runPlan(targets, ctx());
    if (!plan.cells) { rollbackOptimistic(optimisticSnap); toast(t('panel.toast.nothing')); if (optimisticSnap) renderChrome(); return; }
    if (plan.over) { rollbackOptimistic(optimisticSnap); toast(t('panel.err.limit.' + plan.over, { n: M.LIMITS[plan.over] })); if (optimisticSnap) renderChrome(); return; }
    const params = { tableId: S.T.id, files: plan.files, columns: plan.columns, language: locale };
    if (plan.skip.length) params.skip = plan.skip;
    if (plan.fileGroups) params.fileGroups = plan.fileGroups;
    if (plan.dependencyValues) params.dependencyValues = plan.dependencyValues;
    if (plan.tableInstructions) params.tableInstructions = plan.tableInstructions;
    S.busy = true;
    try {
      const res = await B.start(params);
      if (optimisticSnap && optimisticSnap.cancelled) {
        S.busy = false;
        try { await B.cancel(res.runId); } catch (e2) { /* 已经取消或结束 */ }
        pollOnce();
        return;
      }
      if (S.optimisticToken === optimisticSnap) S.optimisticToken = null;
      S.startedRunId = res.runId;
      if (rereads) S.rereads.set(String(res.runId), rereads);
      S.runLabel = label || (plan.columns.length === 1 && plan.files.length > 1 ? plan.columns[0].title : null);
      S.run = { id: res.runId, status: 'queued', counts: { filesTotal: plan.files.length, filesDone: 0, cellsTotal: plan.cells, cellsDone: 0 } };
      S.runFiles = new Map(plan.files.map((f) => [f, { fileId: f, status: 'queued' }]));
      S.optimisticPending = null;
    } catch (e) {
      S.busy = false;
      rollbackOptimistic(optimisticSnap);
      S.optimisticPending = null;
      if (e && e.code === 'run_in_progress') {
        try { applyStatus(await B.status({ tableId: S.T.id })); } catch (e2) { /* 下次轮询再说 */ }
        toast(t('panel.toast.busy'));
        renderChrome();
        if (M.isActiveRun(S.run)) startPolling();
        return;
      }
      if (e && e.code === 'ai_unavailable') { await refreshAi(); render(); }
      else if (optimisticSnap) refreshAfterData(new Set(plan.files));
      toast(errText(e));
      return;
    }
    S.busy = false;
    refreshAfterData(new Set(plan.files));
    pollOnce();
  }

  async function confirmRun(own) {
    if (!S.run) return;
    const runId = S.run.id;
    S.confirming = runId;
    renderTop();
    try {
      await B.confirm(runId);
    } catch (e) {
      if (e && e.code === 'declined') {
        if (own) { try { await B.cancel(runId); } catch (e2) { /* 已经不在等待状态 */ } }
        toast(t('panel.toast.declined'));
      } else if (e && e.code === 'permission_denied') toast(t('panel.err.notPayer'));
      else if (!(e && e.code === 'invalid_state')) toast(errText(e));
    } finally { S.confirming = null; }
    pollOnce();
  }
  async function stopRun() {
    if (!S.run) return;
    if (S.run.id === '__starting__') {
      if (S.optimisticToken) {
        S.optimisticToken.cancelled = true;
        rollbackOptimistic(S.optimisticToken);
        refreshAfterData(new Set());
      }
      return;
    }
    try { await B.cancel(S.run.id); } catch (e) { if (!(e && e.code === 'invalid_state')) toast(errText(e)); }
    pollOnce();
  }
  async function resumeRun() {
    if (!S.run) return;
    if (S.run.status === 'awaiting_confirmation') return confirmRun(false);
    if (!S.ai.ready) { toast(t('panel.err.aiUnavailable')); return; }
    try {
      await B.resume(S.run.id);
      S.startedRunId = S.run.id;
      S.confirmAsked.delete(S.run.id);
      S.run = Object.assign({}, S.run, { status: 'queued' });
      renderChrome();
      pollOnce();
    } catch (e) {
      toast(e && e.code === 'permission_denied' ? t('panel.err.notPayer') : errText(e));
    }
  }

  // ---------------------------------------------------------------- 律师层（rv:<fileId>:<colId>）
  async function writeRv(k, value) {
    const T = S.T;
    const key = 'rv:' + k;
    const before = T.rv.get(k);
    if (value) T.rv.set(k, value); else T.rv.delete(k);
    refreshAfterData(new Set([k.slice(0, k.indexOf(':'))]));
    const ifVersions = {}; ifVersions[key] = T.versions.get(key) || 0;
    let ok = false;
    try {
      const res = value ? await B.patch(T.id, { [key]: value }, null, ifVersions) : await B.patch(T.id, null, [key], ifVersions);
      if (res && res.conflicts && res.conflicts.length) {
        const c = res.conflicts[0];
        T.versions.set(key, c.version);
        if (c.value) T.rv.set(k, c.value); else T.rv.delete(k);
        toast(t('panel.toast.conflict', { who: c.updatedBy || '' }));
      } else if (res) {
        (res.entries || []).forEach((e) => T.versions.set(e.key, e.version));
        if (!value) T.versions.delete(key);
        ok = true;
      }
    } catch (e) {
      if (before) T.rv.set(k, before); else T.rv.delete(k);
      toast(errText(e));
    }
    refreshAfterData(new Set([k.slice(0, k.indexOf(':'))]));
    return ok;
  }
  async function writeEntries(set, remove, table) {
    const T = table || S.T;
    try {
      const res = await B.patch(T.id, set || {}, remove || []);
      if (res && res.entries) res.entries.forEach((e) => T.versions.set(e.key, e.version));
      return true;
    } catch (e) { toast(errText(e)); return false; }
  }
  function saveView() {
    const v = { sort: S.ui.sort || null, filters: S.ui.filters || {}, widths: (S.T.view && S.T.view.widths) || {} };
    S.T.view = v;
    clearTimeout(saveView.timer);
    saveView.timer = setTimeout(() => { if (S.T) writeEntries({ view: v }); }, 600);
  }

  // ---------------------------------------------------------------- 选中与动作
  function curCell() {
    if (!S.sel || !S.T) return null;
    const r = S.T.rows.find((x) => x.fileId === S.sel.row);
    const c = S.T.cols.find((x) => x.id === S.sel.col);
    if (!r || !c) return null;
    return { r, c, info: M.cellInfo(r, c, ctx(), t) };
  }
  const canReview = (cc) => cc && cc.info.kind === 'answer' && !!cc.info.cell;
  function select(fileId, colId, open) {
    const prev = S.sel && S.sel.row;
    const changedCell = !S.sel || S.sel.row !== fileId || S.sel.col !== colId;
    S.sel = { row: fileId, col: colId };
    S.editing = false; S.draftShort = null; S.replyTo = null;
    if (changedCell) { S.cellTab = 'details'; delete S.drafts['ed-v']; delete S.drafts['ed-note']; }
    if (open) S.panel = 'cell';
    const idx = S.rows.findIndex((r) => r.fileId === fileId);
    if (grid && idx >= 0) grid.ensureRowVisible(idx);
    if (grid) grid.patchRows([prev, fileId].filter(Boolean));
    renderSide();
    ensureColVisible(colId); // 右侧栏打开后表变窄，按变窄后的宽度算
    focusGrid();
  }
  /** 选中格所在列整列露出在冻结的文件列之外；按列宽算，不靠渲染出来的位置（film r1 #9，LTR / RTL 同一算法） */
  function ensureColVisible(colId, rowId) {
    const wrap = $('.grid-wrap'); if (!wrap || !S.T || !grid) return;
    const k = S.T.cols.findIndex((c) => c.id === colId); if (k < 0) return;
    const rId = rowId != null ? rowId : (S.sel && S.sel.row);
    if (rId != null) {
      const row = S.T.rows.find((x) => x.fileId === rId);
      if (row && M.rowBad(M.fileState(row, ctx()))) return;
      if (wrap.querySelector('tr[data-row="' + cssEsc(rId) + '"] td.rowmsg')) return;
    }
    const view = wrap.clientWidth || 0;
    if (!view) return;
    const fileW = fileColW();
    const starts = []; const ends = [];
    let x = fileW;
    S.T.cols.forEach((c) => { starts.push(x); x += colW(c); ends.push(x); });
    // 表比面板窄时被拉满（没有横向滚动），按比例放大的列宽不用管
    const tw = parseFloat(grid.table.style.width) || x;
    if (tw <= view) return setPad(wrap, 0);
    const rtl = document.documentElement.dir === 'rtl';
    // RTL 时 scrollLeft 从 0 往负数走；换成“从行首量起的距离”再算
    const pos = Math.abs(wrap.scrollLeft || 0);
    const r = M.scrollForColumn({ pos, fileW, view, starts, ends, index: k, max: tw - view });
    setPad(wrap, r.over ? tw + r.over : 0);
    if (r.pos !== pos) wrap.scrollLeft = rtl && r.pos ? -r.pos : r.pos;
  }
  /** 最后几列要贴着冻结列露出时，表尾补一段空白（一个不占版面的定位点把可滚动宽度撑到 w） */
  function setPad(wrap, w) {
    let pad = wrap.querySelector(':scope > .g-pad');
    if (!w) { if (pad) pad.remove(); return; }
    if (!pad) { pad = h('div', { class: 'g-pad', attrs: { 'aria-hidden': 'true' } }); wrap.appendChild(pad); }
    pad.style.insetInlineStart = (w - 1) + 'px';
  }
  function cssEsc(s) { return String(s).replace(/["\\]/g, '\\$&'); }
  function focusGrid() { const g = $('.grid-wrap'); if (g && document.activeElement !== g && !isTyping()) g.focus({ preventScroll: true }); }
  // 轮询会重画标题行与右侧栏：正在输入的框按 id 记下草稿，重画后放回原值、焦点和光标（review-2407 #1）
  const DRAFT_IDS = ['ed-v', 'ed-note', 'eq-name', 'eq-q', 'rename', 'nc-name', 'nc-q', 'grp-search', 'ask-q', 'batch-q', 'dd-folder', 'cm-body', 'sh-title', 'sh-pass', 'tbl-tinst', 'setup-tinst', 'guided-goal', 'tpl-name', 'tpl-desc', 'nc-choice-in', 'eq-choice-in', 'nc-lang-custom', 'eq-lang-custom'];
  const draft = (id, fallback) => (S.drafts[id] != null ? S.drafts[id] : fallback);
  function keepFocus(box) {
    const a = document.activeElement;
    if (!a || !a.id || !box.contains(a) || DRAFT_IDS.indexOf(a.id) < 0) return () => {};
    const id = a.id; let s0 = null; let s1 = null;
    try { s0 = a.selectionStart; s1 = a.selectionEnd; } catch (e) { /* 没有选区 */ }
    return () => {
      const el = document.getElementById(id);
      if (!el || el === document.activeElement) return;
      el.focus({ preventScroll: true });
      try { if (s0 != null) el.setSelectionRange(s0, s1); } catch (e) { /* 没有选区 */ }
    };
  }
  function isTyping() { const a = document.activeElement; const tag = a && a.tagName; return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT'; }

  function move(dr, dc) {
    const rows = S.rows; const cols = S.T.cols;
    if (!rows.length || !cols.length) return;
    if (!S.sel) return select(rows[0].fileId, cols[0].id, false);
    let ri = rows.findIndex((r) => r.fileId === S.sel.row); let ci = cols.findIndex((c) => c.id === S.sel.col);
    if (ri < 0) ri = 0; if (ci < 0) ci = 0;
    const rtl = document.documentElement.dir === 'rtl';
    ri = Math.max(0, Math.min(rows.length - 1, ri + dr));
    ci = Math.max(0, Math.min(cols.length - 1, ci + (rtl ? -dc : dc)));
    select(rows[ri].fileId, cols[ci].id, false);
  }
  function confirmCell(advance) {
    const cc = curCell();
    if (cc && M.isExplicitLocked(cc.info.rv)) { toast(t('panel.lock.lockedHint')); return; }
    if (canReview(cc) && !cc.info.locked) {
      const prev = cc.info.rv || {};
      const hasBatch = prev.batchValue != null || prev.batchShort != null;
      const next = Object.assign({}, prev, {
        state: 'confirmed',
        at: new Date().toISOString(),
        aiSeq: cc.info.cell.seq || 0,
        aiHash: M.answerHash(cc.info.cell),
        scopeSeq: cc.r.scopeSeq || 0
      });
      if (hasBatch) {
        // 冻结当前展示的批量归类结果及其来源，绝不清空 batchValue 回退到旧 AI 原抽取
        if (cc.c.type === 'yesno' && prev.batchShort != null) next.confirmedShort = prev.batchShort;
        if (prev.batchValue != null) next.confirmedValue = prev.batchValue;
        next.confirmedFrom = 'batch';
        if (prev.batch && prev.batch.batchId) next.confirmedBatchId = prev.batch.batchId;
      }
      const tid = S.T && S.T.id;
      const fileId = cc.r.fileId; const colId = cc.c.id;
      const persistedText = M.display(cc.info.cell, cc.c, next, t).text;
      writeRv(M.cellKey(fileId, colId), next).then((ok) => {
        if (ok) recordAuditSafe(fileId, colId, 'LAWYER_CONFIRMED', null, persistedText, null, tid);
      });
    }
    if (advance) move(1, 0); else renderSide();
  }
  function saveEdit() {
    const cc = curCell(); if (!cc) return;
    if (M.isExplicitLocked(cc.info.rv)) { toast(t('panel.lock.lockedHint')); return; }
    const oldVal = cc.info.d ? cc.info.d.text : '';
    const note = ($('#ed-note') || {}).value || '';
    const prev = cc.info.rv || {};
    const rv = { state: 'edited', note: note.slice(0, 2000), at: new Date().toISOString(), aiSeq: (cc.info.cell && cc.info.cell.seq) || 0, editSeq: S.seq || 0 };
    if (prev.flag) rv.flag = prev.flag;
    if (prev.flagReason) rv.flagReason = prev.flagReason;
    if (prev.risk) rv.risk = prev.risk;
    if (cc.c.type === 'yesno') rv.short = S.draftShort || (cc.info.rv && cc.info.rv.short) || defaultShort(cc);
    else rv.value = (($('#ed-v') || {}).value || '').slice(0, 2000);
    const newVal = cc.c.type === 'yesno' ? t('panel.v.' + rv.short) : rv.value;
    S.editing = false; S.draftShort = null; delete S.drafts['ed-v']; delete S.drafts['ed-note'];
    const tid = S.T && S.T.id;
    const fileId = cc.r.fileId; const colId = cc.c.id;
    writeRv(M.cellKey(fileId, colId), rv).then((ok) => {
      if (ok) recordAuditSafe(fileId, colId, 'LAWYER_EDITED', oldVal, newVal, null, tid);
    });
    renderSide();
    if (S.viewMode !== 'column') focusGrid();
    else if (cvApi.slotEl()) cvApi.slotEl().focus({ preventScroll: true });
  }
  /** 单独设置或清除单元格风险旗标（不改变律师确认/修改状态） */
  function setCellFlag(flag) {
    const cc = curCell(); if (!cc) return;
    const k = M.cellKey(cc.r.fileId, cc.c.id);
    const prev = S.T.rv.get(k);
    const oldFlag = M.cellFlag ? M.cellFlag(prev) : (prev && prev.flag) || null;
    const next = Object.assign({}, prev || {});
    delete next.risk;
    if (!flag || flag === 'none' || oldFlag === flag) {
      delete next.flag;
      delete next.flagReason;
    } else {
      next.flag = flag;
      delete next.flagReason;
    }
    const newFlag = next.flag || null;
    const tid = S.T && S.T.id;
    const fileId = cc.r.fileId; const colId = cc.c.id;
    const meaningful = next.state || next.flag || next.locked || next.batchValue != null || next.batchShort != null;
    const p = writeRv(k, meaningful ? next : null);
    if ((oldFlag || 'none') !== (newFlag || 'none')) {
      p.then((ok) => {
        if (ok) recordAuditSafe(fileId, colId, 'RISK_FLAG_CHANGED', oldFlag || 'none', newFlag || 'none', null, tid);
      });
    }
    renderSide();
  }
  function toggleCellLock() {
    const cc = curCell(); if (!cc) return;
    const k = M.cellKey(cc.r.fileId, cc.c.id);
    const prev = cc.info.rv ? Object.assign({}, cc.info.rv) : {};
    const nextLocked = !M.isExplicitLocked(prev);
    prev.locked = nextLocked;
    prev.lockedAt = nextLocked ? new Date().toISOString() : null;
    const tid = S.T && S.T.id;
    const fileId = cc.r.fileId; const colId = cc.c.id;
    const meaningful = nextLocked || prev.state || prev.risk || prev.flag || prev.batchValue != null || prev.batchShort != null;
    const p = writeRv(k, meaningful ? prev : null);
    if (nextLocked) { S.editing = false; S.draftShort = null; }
    p.then((ok) => {
      if (ok) {
        recordAuditSafe(fileId, colId, nextLocked ? 'CELL_LOCKED' : 'CELL_UNLOCKED',
          nextLocked ? 'unlocked' : 'locked', nextLocked ? 'locked' : 'unlocked', null, tid);
      }
    });
    renderSide();
  }
  function setCellRisk(risk) {
    const cc = curCell(); if (!cc) return;
    const k = M.cellKey(cc.r.fileId, cc.c.id);
    const prev = cc.info.rv ? Object.assign({}, cc.info.rv) : {};
    const oldRisk = M.riskOf(prev) || 'none';
    const nextRisk = (risk === 'high' || risk === 'medium' || risk === 'low') ? risk : null;
    if (oldRisk === (nextRisk || 'none')) return;
    if (nextRisk) prev.risk = nextRisk; else delete prev.risk;
    const tid = S.T && S.T.id;
    const fileId = cc.r.fileId; const colId = cc.c.id;
    const meaningful = prev.state || prev.locked || prev.risk || prev.flag || prev.batchValue != null || prev.batchShort != null;
    const p = writeRv(k, meaningful ? prev : null);
    p.then((ok) => {
      if (ok) recordAuditSafe(fileId, colId, 'RISK_FLAG_CHANGED', oldRisk, nextRisk || 'none', null, tid);
    });
    renderSide();
  }
  /** 跳回并选中指定格，同时打开出处栏（供表内问答引用与右侧 AI 助手双向点击定位） */
  async function focusCellFromCitation(tableId, fileId, colId) {
    const fid = String(fileId || '');
    const cid = String(colId || '');
    if (!fid || !cid) return false;
    if (tableId && (!S.T || S.T.id !== String(tableId))) {
      await openTable(String(tableId), true);
    } else if (S.T && S.phase === 'grid') {
      // 同表已打开时刷新条目层，确保右侧 AI 助手刚刚应用的批量标色/修改立即可见
      try { await reloadEntriesOnly(); } catch (e) { /* 网络瞬断时沿用内存态 */ }
    }
    if (!S.T || S.phase !== 'grid' || (tableId && String(S.T.id) !== String(tableId))) return false;
    const rowExists = S.T.rows.some((r) => !r.off && String(r.fileId) === fid);
    const colExists = S.T.cols.some((c) => c.id === cid);
    if (!rowExists || !colExists) {
      toast(t('panel.ask.citeMissing'));
      return false;
    }
    if (!S.rows.some((r) => String(r.fileId) === fid)) {
      S.ui.chip = null; S.ui.assignee = 'all'; S.ui.filters = {}; S.ui.search = ''; S.ui.nlFilter = null;
      const si = $('#search'); if (si) si.value = '';
      renderCount();
      renderGridRows();
      if (grid) grid.refreshHead();
      toast(t('panel.ask.filterCleared'));
    }
    if (S.viewMode === 'column' && CV) CV.exit(cvApi);
    select(fid, cid, true);
    return true;
  }
  async function reloadEntriesOnly() {
    if (!S.T) return;
    const loaded = await B.loadEntries(S.T.id);
    const prevView = S.T.view;
    S.T = M.tableFromEntries(loaded.doc, loaded.entries);
    if (!S.T.view || !Object.keys(S.T.view).length) S.T.view = prevView || {};
    renderGridRows();
    renderChrome();
  }
  async function submitAsk() {
    if (!S.T || S.askBusy) return;
    const q = String((($('#ask-q') || {}).value ?? S.drafts['ask-q']) || '').trim();
    if (!q) return;
    if (!S.ai.ready) { toast(t('panel.err.aiUnavailable')); return; }
    S.askBusy = true; S.askError = ''; S.drafts['ask-q'] = q;
    renderSide();
    try {
      const params = { tableId: S.T.id, question: q, language: locale };
      if (filterOn() && S.rows.length < M.activeRows(ctx()).length) params.fileIds = S.rows.map((r) => r.fileId);
      S.askResult = await B.ask(params);
    } catch (e) {
      S.askError = errText(e);
    } finally {
      S.askBusy = false;
      renderSide();
    }
  }
  async function sendAskToAssistant() {
    if (!S.T) return;
    const q = String((($('#ask-q') || {}).value ?? S.drafts['ask-q']) || '').trim();
    const prompt = q
      ? t('panel.ask.handoffPrompt', { name: S.T.name, q })
      : t('panel.ask.handoffDefault', { name: S.T.name });
    try {
      await window.awd.call('chat.send', { prompt });
      toast(t('panel.ask.sentToChat'));
    } catch (e) { toast(errText(e)); }
  }
  async function submitBatchPreview() {
    if (!S.T || S.batchBusy) return;
    const ins = String((($('#batch-q') || {}).value ?? S.drafts['batch-q']) || '').trim();
    if (!ins) return;
    if (!S.ai.ready) { toast(t('panel.err.aiUnavailable')); return; }
    S.batchBusy = true; S.batchPreview = null; S.batchOverride = false; S.drafts['batch-q'] = ins;
    renderSide();
    try {
      S.batchPreview = await B.batchPreview({ tableId: S.T.id, instruction: ins, overrideLocked: false, language: locale });
    } catch (e) {
      toast(errText(e));
    } finally {
      S.batchBusy = false;
      renderSide();
    }
  }
  async function applyBatchEdit() {
    const pv = S.batchPreview;
    if (!S.T || !pv || S.batchBusy) return;
    if (pv.operation === 'filter' && pv.filter) {
      const f = pv.filter;
      const failedCount = f.failedCount || pv.failedCount || 0;
      const uninspectedCount = f.uninspectedCount || pv.uninspectedCount || 0;
      const failedRowIds = f.failedRowIds || pv.failedRowIds || [];
      S.ui.nlFilter = {
        fileIds: f.matchingFileIds || [],
        summary: f.summary || pv.summary || '',
        failedCount,
        uninspectedCount,
        failedRowIds,
        totalCandidates: f.totalCandidates || pv.totalCandidates || 0
      };
      S.batchPreview = null;
      renderGridRows(); renderCount(); renderSide();
      const unknownCnt = failedCount + uninspectedCount;
      toast(unknownCnt > 0
        ? t('panel.batch.filterAppliedUnknown', { n: S.rows.length, u: unknownCnt })
        : t('panel.batch.filterApplied', { n: S.rows.length }));
      return;
    }
    if (!pv.previewId) return;
    S.batchBusy = true;
    renderSide();
    try {
      const res = await B.batchApply({ tableId: S.T.id, previewId: pv.previewId, overrideLocked: !!S.batchOverride });
      S.batchPreview = null; S.batchOverride = false;
      if (res && res.batchId) {
        S.lastBatch = res;
        await reloadEntriesOnly();
        const msg = res.skippedLockedCount > 0
          ? t('panel.batch.appliedSkipped', { n: res.appliedCells, r: res.appliedRows, s: res.skippedLockedCount })
          : t('panel.batch.applied', { n: res.appliedCells, r: res.appliedRows });
        toast(msg, t('panel.batch.undo'), () => undoBatchEdit(res.batchId), 10000);
      } else {
        toast(t('panel.batch.noneApplied'));
      }
    } catch (e) {
      toast(errText(e));
    } finally {
      S.batchBusy = false;
      renderSide();
    }
  }
  async function undoBatchEdit(batchId) {
    const id = batchId || (S.lastBatch && S.lastBatch.batchId);
    if (!S.T || !id || S.batchBusy) return;
    S.batchBusy = true;
    renderSide();
    try {
      const res = await B.batchUndo({ tableId: S.T.id, batchId: id });
      if (S.lastBatch && S.lastBatch.batchId === id) S.lastBatch = null;
      await reloadEntriesOnly();
      toast(t('panel.batch.undone', { n: (res.restoredEntries || 0) + (res.removedEntries || 0) }));
    } catch (e) {
      toast(errText(e));
    } finally {
      S.batchBusy = false;
      renderSide();
    }
  }
  async function submitDdReport() {
    if (!S.T || S.ddBusy) return;
    const scope = S.ddScope || 'all';
    const lang = S.ddLang || (isZh() ? 'zh-CN' : 'en-US');
    const folder = String((($('#dd-folder') || {}).value ?? S.drafts['dd-folder']) || '').trim();
    S.ddBusy = true; S.ddResult = null;
    renderSide();
    try {
      const params = { tableId: S.T.id, scope, language: lang, folderPath: folder, includeAiSummary: true };
      if (scope === 'filtered') params.fileIds = S.rows.map((r) => r.fileId);
      S.ddResult = await B.ddReport(params);
      toast(t('panel.dd.saved', { f: S.ddResult.fileName }), t('panel.dd.open'), () => openGeneratedReport(S.ddResult), 9000);
    } catch (e) {
      toast(errText(e));
    } finally {
      S.ddBusy = false;
      renderSide();
    }
  }
  async function openGeneratedReport(rep) {
    if (!rep || !rep.fileId) return;
    try {
      await window.awd.call('ui.openFile', { fileId: String(rep.fileId), path: rep.filePath });
    } catch (e) { toast(errText(e)); }
  }
  function defaultShort(cc) { const s = cc.info.d && cc.info.d.short; return s === 'yes' || s === 'no' || s === 'none' ? s : 'yes'; }

  function rerunCell() {
    const cc = curCell();
    if (!cc || cc.info.locked || cc.info.kind === 'rowmsg') return;
    startRun([[cc.r.fileId, cc.c.id]], cc.c.title);
  }
  function rerunRow(fileId) {
    const row = S.T.rows.find((r) => r.fileId === fileId);
    const bad = row && M.rowBad(M.fileState(row, ctx()));
    startRun(M.rowTargets(fileId, ctx()), null, bad ? [fileId] : null);
  }
  function rerunCol(colId, dryRun) {
    const c = S.T.cols.find((x) => x.id === colId);
    let targets = M.columnTargets(colId, ctx());
    if (dryRun) targets = M.dryRunTargets(targets, ctx(), 10).sampleTargets;
    startRun(targets, c && c.title);
  }
  function runPending() { startRun(M.pendingTargets(ctx(), t)); }
  function runnableRowCount() { return S.T ? M.activeRows(ctx()).filter((r) => M.runnableRow(r, ctx())).length : 0; }

  async function openInDoc(q) {
    const cc = curCell(); if (!cc || !q) return;
    const loc = Object.assign({}, q.locator || {});
    // 文件组引文直接跳转到所属具体成员文件（q.locator.fileId / q.fileId）
    const targetFid = String(loc.fileId || q.fileId || cc.r.fileId);
    const f = S.files.get(targetFid);
    if (!loc.type) loc.type = M.extOf(f && f.path) === 'pdf' ? 'pdf' : 'docx';
    // 一段之内的引文发全文：宿主先找整句、找不到再自己按词边界截短（locator.quote 在后端截成 120 字，会停在词中间）；
    // 跨段的引文宿主会把换行压成空格、整句找不到，仍发定位句
    // 宿主的 occurrence 数的是定位句出现的次数，多段拼起来（“…”）的也不是原文：这两种仍发定位句（review-2408-b #2）
    const full = String(q.text || '');
    const flat = (x) => String(x || '').replace(/\s+/g, '');
    if (full && !/[\r\n]/.test(full) && (loc.occurrence || 1) === 1 && full.indexOf('\u2026') < 0 && (!loc.quote || flat(full).indexOf(flat(loc.quote)) >= 0)) loc.quote = full;
    else if (!loc.quote) loc.quote = full;
    try {
      await window.awd.call('ui.openFile', { fileId: targetFid, path: f ? f.path : (targetFid === cc.r.fileId ? cc.r.pathAtAdd : ''), locator: loc });
    } catch (e) { toast(errText(e)); }
  }
  async function openPlaybookFile(fileId) {
    const fid = String(fileId || '');
    if (!fid) return;
    const f = S.files.get(fid);
    try { await window.awd.call('ui.openFile', { fileId: fid, path: f ? f.path : '' }); }
    catch (e) { toast(errText(e)); }
  }

  // 问题（列）
  function readAdvFields(prefix, cols, selfId, curCol) {
    const domDeps = [...document.querySelectorAll('input[data-dep="' + prefix + '"]')];
    const pbEl = document.getElementById(prefix + '-pb');
    const langSel = document.getElementById(prefix + '-lang');
    const langCustom = document.getElementById(prefix + '-lang-custom');
    const draft = S.draftAdv[prefix];
    let rawDeps;
    if (domDeps.length) rawDeps = domDeps.filter((b) => b.checked).map((b) => b.value);
    else if (draft && Array.isArray(draft.deps)) rawDeps = draft.deps;
    else rawDeps = (curCol && curCol.dependsOnColumnIds) || [];
    const validIds = new Set((cols || []).map((x) => x.id));
    const deps = rawDeps.filter((id) => id && validIds.has(id) && id !== selfId && !M.wouldCreateCycle(cols, selfId, id)).slice(0, M.LIMITS.dependsOn);
    let pbId;
    if (pbEl) pbId = String(pbEl.value || '').trim();
    else if (draft && draft.pb !== undefined) pbId = String(draft.pb || '').trim();
    else pbId = (curCol && curCol.playbookFileId) ? String(curCol.playbookFileId).trim() : '';
    const pbFile = pbId ? S.files.get(pbId) : null;
    const fallbackName = pbId && curCol && String(curCol.playbookFileId || '') === pbId ? curCol.playbookFileName : undefined;
    let rawLang;
    if (langSel) {
      rawLang = langSel.value === '__custom__' ? ((langCustom && langCustom.value) || '') : langSel.value;
    } else if (draft && draft.outputLanguage !== undefined) {
      rawLang = draft.outputLanguage === '__custom__' ? '' : draft.outputLanguage;
    } else {
      rawLang = (curCol && curCol.outputLanguage) || '';
    }
    const outputLanguage = M.normOutputLang(rawLang);
    return {
      dependsOnColumnIds: deps.length ? deps : undefined,
      playbookFileId: pbId || undefined,
      playbookFileName: pbFile ? pbFile.name : fallbackName,
      outputLanguage: outputLanguage || undefined
    };
  }
  function readTypeExtras(prefix, type, curCol) {
    const td = (S.colTypeDraft && S.colTypeDraft[prefix]) || {};
    const out = {};
    if (type === 'choice') {
      const base = Array.isArray(td.choices) ? td.choices : ((curCol && Array.isArray(curCol.choices)) ? curCol.choices : []);
      const pendingEl = document.getElementById(prefix + '-choice-in');
      const merged = pendingEl && pendingEl.value && pendingEl.value.trim()
        ? AUTH.splitChoiceInput(pendingEl.value, base, M)
        : base;
      out.choices = M.cleanChoices(merged);
    } else if (type === 'date') {
      const df = td.dateFormat || (curCol && curCol.dateFormat) || 'iso';
      if (df !== 'iso') out.dateFormat = df;
    } else if (type === 'amount') {
      const af = td.amountFormat || (curCol && curCol.amountFormat) || 'original';
      if (af !== 'original') out.amountFormat = af;
    }
    return out;
  }
  async function saveQ(colId) {
    const c = S.T.cols.find((x) => x.id === colId); if (!c) return;
    const title = ($('#eq-name').value || '').trim().slice(0, M.LIMITS.title);
    const prompt = (($('#eq-q') || {}).value || '').trim().slice(0, M.LIMITS.prompt);
    const typeExtras = readTypeExtras('eq', c.type, c);
    if (c.type === 'choice' && (!typeExtras.choices || !typeExtras.choices.length)) {
      toast(t('panel.choice.needOne'));
      return;
    }
    if (title) c.title = title;
    if (M.isManualCol(c)) c.prompt = '';
    else if (prompt) c.prompt = prompt;
    if (c.type === 'choice') c.choices = typeExtras.choices; else delete c.choices;
    if (c.type === 'date' && typeExtras.dateFormat) c.dateFormat = typeExtras.dateFormat; else delete c.dateFormat;
    if (c.type === 'amount' && typeExtras.amountFormat) c.amountFormat = typeExtras.amountFormat; else delete c.amountFormat;
    const adv = M.isManualCol(c) ? {} : readAdvFields('eq', S.T.cols, c.id, c);
    if (adv.dependsOnColumnIds) c.dependsOnColumnIds = adv.dependsOnColumnIds; else delete c.dependsOnColumnIds;
    if (adv.playbookFileId) { c.playbookFileId = adv.playbookFileId; c.playbookFileName = adv.playbookFileName; }
    else { delete c.playbookFileId; delete c.playbookFileName; }
    if (adv.outputLanguage) c.outputLanguage = adv.outputLanguage; else delete c.outputLanguage;
    S.editQ = null;
    S.advColOpen = false;
    delete S.draftAdv.eq;
    S.colTypeDraft.eq = {};
    S.improveState.eq = {};
    S.improveSeq++;
    await writeEntries({ ['col:' + c.id]: M.colEntry(c) });
    render();
  }
  async function moveCol(colId, d) {
    const cols = S.T.cols; const k = cols.findIndex((c) => c.id === colId); const j = k + d;
    if (k < 0 || j < 0 || j >= cols.length) return;
    const [c] = cols.splice(k, 1); cols.splice(j, 0, c);
    const set = {};
    cols.forEach((x, i) => { x.order = i; set['col:' + x.id] = M.colEntry(x); });
    render();
    await writeEntries(set);
  }
  function delCol(colId) {
    commitPendingDelete();
    const cols = S.T.cols; const k = cols.findIndex((c) => c.id === colId); if (k < 0) return;
    const [c] = cols.splice(k, 1);
    const strippedDeps = [];
    cols.forEach((other) => {
      if (Array.isArray(other.dependsOnColumnIds) && other.dependsOnColumnIds.indexOf(colId) >= 0) {
        strippedDeps.push({ col: other, prev: other.dependsOnColumnIds.slice() });
        const next = other.dependsOnColumnIds.filter((d) => d !== colId);
        if (next.length) other.dependsOnColumnIds = next;
        else delete other.dependsOnColumnIds;
      }
    });
    if (S.sel && S.sel.col === colId) { S.sel = null; if (S.panel === 'cell') S.panel = null; }
    if (S.colViewColId === colId) { S.colViewColId = cols[0] ? cols[0].id : null; if (!cols.length) S.viewMode = 'grid'; }
    if (S.ui.sort && S.ui.sort.col === colId) S.ui.sort = null;
    delete S.ui.filters[colId];
    // 记下是哪张表：6 秒内换了表，提交与撤销都只动这张表（review-2407 #2）
    const pd = { T: S.T, col: c, index: k, strippedDeps, timer: setTimeout(() => commitPendingDelete(), 6000) };
    pd.undo = () => {
      clearTimeout(pd.timer);
      if (S.pendingDelete !== pd) return;
      S.pendingDelete = null;
      pd.T.cols.splice(pd.index, 0, pd.col);
      pd.strippedDeps.forEach((s) => { s.col.dependsOnColumnIds = s.prev; });
      if (S.T === pd.T) render();
    };
    S.pendingDelete = pd;
    render();
    toast(t('panel.toast.deleted', { c: c.title }), t('panel.toast.undo'), pd.undo, 6000);
  }
  function commitPendingDelete() {
    const pd = S.pendingDelete; if (!pd) return null;
    S.pendingDelete = null;
    clearTimeout(pd.timer);
    if (S.toast && S.toast.fn === pd.undo) { S.toast = null; renderToast(); }
    const T = pd.T;
    const remove = ['col:' + pd.col.id];
    T.rv.forEach((_, k) => { if (k.endsWith(':' + pd.col.id)) remove.push('rv:' + k); });
    remove.forEach((k) => { if (k.startsWith('rv:')) T.rv.delete(k.slice(3)); });
    const set = {}; T.cols.forEach((x, i) => { x.order = i; set['col:' + x.id] = M.colEntry(x); });
    return writeEntries(set, remove, T);
  }
  async function addCol(dryRun) {
    const title = ($('#nc-name').value || '').trim().slice(0, M.LIMITS.title);
    const type = $('#nc-type').value || 'text';
    const isManual = type === 'manual';
    const prompt = isManual ? '' : (($('#nc-q') || {}).value || '').trim().slice(0, M.LIMITS.prompt);
    if (!title || (!isManual && !prompt)) { toast(t('panel.err.colIncomplete')); return; }
    const typeExtras = readTypeExtras('nc', type, null);
    if (type === 'choice' && (!typeExtras.choices || !typeExtras.choices.length)) {
      toast(t('panel.choice.needOne'));
      return;
    }
    if (S.T.cols.length >= M.LIMITS.columns) { toast(t('panel.err.limit.columns', { n: M.LIMITS.columns })); return; }
    const newId = M.newColumnId(S.T.cols);
    const adv = isManual ? {} : readAdvFields('nc', S.T.cols, newId, null);
    const col = Object.assign({ id: newId, title, prompt, type, order: S.T.cols.length }, typeExtras, adv);
    S.T.cols.push(col);
    S.draftCol = null;
    delete S.draftAdv.nc;
    S.colTypeDraft.nc = {};
    S.improveState.nc = {};
    S.improveSeq++;
    S.panel = null; S.addingCol = false; S.advColOpen = false;
    let targets = isManual ? [] : M.columnTargets(col.id, ctx());
    if (dryRun) targets = M.dryRunTargets(targets, ctx(), 10).sampleTargets;
    const canStart = !isManual && S.ai.ready && !M.isActiveRun(S.run) && targets.length > 0;
    const optSnap = canStart ? beginOptimistic(targets, col.title) : null;
    render();
    const wrap = $('.grid-wrap'); if (wrap) wrap.scrollLeft = document.documentElement.dir === 'rtl' ? -wrap.scrollWidth : wrap.scrollWidth;
    if (await writeEntries({ ['col:' + col.id]: M.colEntry(col) })) {
      if (optSnap && optSnap.cancelled) return;
      if (targets.length) startRun(targets, col.title, null, optSnap);
      else if (optSnap) { rollbackOptimistic(optSnap); renderChrome(); }
    } else if (optSnap && !optSnap.cancelled) {
      rollbackOptimistic(optSnap);
      renderChrome();
    }
  }

  // 文件
  async function toggleFolder(folder, on) {
    const set = {};
    S.T.rows.forEach((r) => {
      if (folderOf(r) !== folder) return;
      r.off = !on;
      set['row:' + r.fileId] = M.rowEntry(r);
    });
    renderGridRows(); renderChrome();
    await writeEntries(set);
  }
  function folderOf(r) { const lab = M.fileLabel(r, ctx()); return lab.folder.split('/')[0] || ''; }
  async function addFiles(ids, updateSyncStamp) {
    const have = new Set();
    S.T.rows.forEach((r) => M.rowFileIds(r).forEach((x) => have.add(x)));
    const fresh = ids.filter((id) => !have.has(String(id)));
    if (!fresh.length) return;
    if (S.T.rows.length + fresh.length > M.LIMITS.files) { toast(t('panel.err.limit.files', { n: M.LIMITS.files })); return; }
    const rank = new Map((S.fileList || []).map((f, i) => [f.id, i]));
    fresh.sort((a, b) => (rank.has(a) ? rank.get(a) : 1e9) - (rank.has(b) ? rank.get(b) : 1e9));
    const set = {};
    if (updateSyncStamp) {
      // 增量同步：按项目文件自然文件夹顺序插入新行并重排 order，不触碰已有 rv:* 或单元格
      fresh.forEach((id) => {
        const f = S.files.get(id);
        S.T.rows.push({ fileId: id, pathAtAdd: f ? f.path : '', order: 0 });
      });
      S.T.rows.sort((a, b) => {
        const ra = rank.has(a.fileId) ? rank.get(a.fileId) : 1e9;
        const rb = rank.has(b.fileId) ? rank.get(b.fileId) : 1e9;
        return ra - rb || (a.order || 0) - (b.order || 0);
      });
      S.T.rows.forEach((r, i) => { r.order = i; set['row:' + r.fileId] = M.rowEntry(r); });
      S.T.meta = Object.assign({}, S.T.meta || {}, { lastSyncedAt: new Date().toISOString() });
      set.meta = S.T.meta;
    } else {
      let order = S.T.rows.reduce((n, r) => Math.max(n, (r.order || 0) + 1), 0);
      fresh.forEach((id) => {
        const f = S.files.get(id);
        const row = { fileId: id, pathAtAdd: f ? f.path : '', order: order++ };
        S.T.rows.push(row);
        set['row:' + id] = M.rowEntry(row);
      });
    }
    S.panel = null; S.addSel = null;
    const targets = fresh.reduce((out, id) => out.concat(M.rowTargets(id, ctx())), []);
    const optSnap = S.ai.ready && !M.isActiveRun(S.run) && targets.length ? beginOptimistic(targets, null) : null;
    render();
    if (!updateSyncStamp && grid) grid.scrollToRow(S.rows.length - 1, 0.6);
    if (await writeEntries(set)) {
      if (optSnap && optSnap.cancelled) return;
      if (targets.length) startRun(targets, null, null, optSnap);
      else if (optSnap) { rollbackOptimistic(optSnap); renderChrome(); }
    } else if (optSnap && !optSnap.cancelled) {
      rollbackOptimistic(optSnap);
      renderChrome();
    }
  }
  async function syncNewFiles() {
    if (!S.T || S.busy) return;
    await loadFiles();
    const { newFiles } = M.detectNewFiles(S.T, S.fileList);
    if (!newFiles.length) { toast(t('panel.sync.upToDate')); renderBanner(); return; }
    await addFiles(newFiles.map((f) => f.id), true);
  }
  async function autoGroupFiles() {
    if (!S.T || M.isActiveRun(S.run)) return;
    const res = M.autoGroupBySubfolder(S.T.rows, S.files, locale, S.seq);
    if (!res.createdGroups.length) { toast(t('panel.grp.noneToGroup')); return; }
    S.T.rows = res.rows;
    const set = {};
    S.T.rows.forEach((r) => { set['row:' + r.fileId] = M.rowEntry(r); });
    const remove = res.removedRowIds.map((id) => 'row:' + id);
    S.grpSel = new Set();
    render();
    if (await writeEntries(set, remove)) {
      toast(t('panel.grp.grouped', { n: res.createdGroups.length }));
      const targets = res.createdGroups.reduce((out, g) => out.concat(M.rowTargets(g.fileId, ctx())), []);
      if (targets.length && S.ai.ready) startRun(targets, null);
    }
  }
  async function mergeSelectedFiles() {
    if (!S.T || M.isActiveRun(S.run)) return;
    const ids = [...S.grpSel];
    if (ids.length < 2) return;
    const res = M.mergeRowsIntoGroup(S.T.rows, ids, S.files, null, locale, S.seq);
    if (!res) { toast(t('panel.grp.limit', { n: M.LIMITS.groupFiles })); return; }
    S.T.rows = res.rows;
    const set = {};
    S.T.rows.forEach((r) => { set['row:' + r.fileId] = M.rowEntry(r); });
    const remove = res.removedRowIds.map((id) => 'row:' + id);
    S.grpSel = new Set();
    render();
    if (await writeEntries(set, remove)) {
      toast(t('panel.grp.merged', { n: res.groupRow.groupFileIds.length }));
      const targets = M.rowTargets(res.groupRow.fileId, ctx());
      if (targets.length && S.ai.ready) startRun(targets, null);
    }
  }
  async function ungroupFileRow(rowFileId) {
    if (!S.T || M.isActiveRun(S.run)) return;
    const res = M.ungroupRow(S.T.rows, rowFileId, S.files, S.seq);
    if (!res) return;
    S.T.rows = res.rows;
    const set = {};
    S.T.rows.forEach((r) => { set['row:' + r.fileId] = M.rowEntry(r); });
    render();
    await writeEntries(set);
  }

  // DRL 导入生列
  function scrollDrlIntoView() {
    const go = () => {
      const b = $('.drl-box');
      if (b && typeof b.scrollIntoView === 'function') b.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    };
    if (typeof requestAnimationFrame === 'function') requestAnimationFrame(go);
    else setTimeout(go, 0);
  }
  function openDrl(inSetup) {
    S.drlSeq++;
    S.drl = { loading: false, sourceName: '', selectedFileId: '', items: [], error: '', inSetup: !!inSetup };
    if (!inSetup) { S.panel = 'drl'; renderTop(); renderSide(); }
    else { renderSetup(); scrollDrlIntoView(); }
  }
  async function runDrlParse(payload) {
    if (!S.drl) S.drl = { loading: false, sourceName: '', selectedFileId: '', items: [], error: '', inSetup: S.phase === 'setup' };
    const drlRef = S.drl;
    if (payload && payload.fileId) drlRef.selectedFileId = String(payload.fileId);
    const reqSeq = ++S.drlSeq;
    const tableId = S.T ? S.T.id : null;
    drlRef.loading = true; drlRef.error = ''; drlRef.items = [];
    if (S.phase === 'setup') { renderSetup(); scrollDrlIntoView(); } else renderSide();
    const staleReq = () => S.drl !== drlRef || reqSeq !== S.drlSeq || (tableId !== null && (!S.T || S.T.id !== tableId));
    try {
      const res = await B.parseDrl(Object.assign({ language: locale, maxColumns: M.LIMITS.columns }, payload));
      if (staleReq()) return;
      const cols = (res && res.columns) || [];
      drlRef.loading = false;
      drlRef.sourceName = (res && res.sourceName) || payload.fileName || '';
      drlRef.items = cols.map((c, i) => ({
        idx: i, checked: true, title: String(c.title || ''), prompt: String(c.prompt || ''),
        type: M.TYPES.indexOf(c.type) >= 0 ? c.type : 'text', guidance: String(c.guidance || '')
      }));
      if (!drlRef.items.length) drlRef.error = t('panel.drl.empty');
    } catch (e) {
      if (staleReq()) return;
      drlRef.loading = false;
      drlRef.error = errText(e);
    }
    if (S.phase === 'setup') { renderSetup(); scrollDrlIntoView(); } else renderSide();
  }
  function readFileAsText(file) {
    return new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onerror = () => reject(new Error(t('panel.err.generic')));
      reader.onload = () => resolve(String(reader.result || ''));
      reader.readAsText(file);
    });
  }
  function drlParseLocalFiles(files) {
    const list = Array.from(files || []).filter(Boolean);
    if (!list.length) return;
    if (list.some((f) => f.size > 10 * 1024 * 1024)) { toast(t('panel.drl.tooLarge')); return; }

    const pb = typeof window !== 'undefined' ? window.AWD_TR_SKILL_MD : null;
    const isTextLike = (f) => {
      const ext = M.extOf(f.name);
      return ext === 'yaml' || ext === 'yml' || ext === 'txt' || ext === 'md' || ext === 'csv';
    };

    const textFiles = list.filter(isTextLike);
    if (textFiles.length) {
      Promise.all(textFiles.map((f) => readFileAsText(f).then((text) => ({ name: f.name, text }))))
        .then((entries) => {
          if (pb && typeof pb.parsePlaybookFiles === 'function') {
            let outcome;
            try {
              outcome = pb.parsePlaybookFiles(entries);
            } catch (e) {
              S.drlSeq++;
              if (!S.drl) S.drl = { loading: false, sourceName: '', items: [], error: '', inSetup: S.phase === 'setup' };
              S.drl.loading = false;
              S.drl.items = [];
              S.drl.error = errText(e);
              if (S.phase === 'setup') renderSetup(); else renderSide();
              return;
            }
            if (outcome.status === 'parsed') {
              S.drlSeq++;
              if (!S.drl) S.drl = { loading: false, sourceName: '', items: [], error: '', inSetup: S.phase === 'setup' };
              S.drl.loading = false;
              S.drl.error = '';
              S.drl.sourceName = outcome.sourceName || entries[0].name;
              S.drl.items = (outcome.columns || []).map((c, i) => ({
                idx: i, checked: true, title: String(c.title || ''), prompt: String(c.prompt || ''),
                type: M.TYPES.indexOf(c.type) >= 0 ? c.type : 'text', guidance: String(c.guidance || '')
              }));
              if (!S.drl.items.length) S.drl.error = t('panel.drl.empty');
              if (S.phase === 'setup') renderSetup(); else renderSide();
              return;
            }
            if (outcome.status === 'needs-table-columns') {
              S.drlSeq++;
              if (!S.drl) S.drl = { loading: false, sourceName: '', items: [], error: '', inSetup: S.phase === 'setup' };
              S.drl.loading = false;
              S.drl.items = [];
              S.drl.sourceName = outcome.sourceName || entries[0].name;
              S.drl.error = t('panel.drl.needTableColumnsYaml', { name: outcome.sourceName || entries[0].name });
              if (S.phase === 'setup') renderSetup(); else renderSide();
              return;
            }
          }
          runDrlParse({ fileName: entries[0].name, text: entries[0].text });
        })
        .catch(() => toast(t('panel.err.generic')));
      return;
    }

    const file = list[0];
    const reader = new FileReader();
    reader.onerror = () => toast(t('panel.err.generic'));
    reader.onload = () => {
      const bytes = new Uint8Array(reader.result);
      let bin = '';
      for (let i = 0; i < bytes.length; i += 8192) bin += String.fromCharCode.apply(null, bytes.subarray(i, i + 8192));
      runDrlParse({ fileName: file.name, contentBase64: btoa(bin) });
    };
    reader.readAsArrayBuffer(file);
  }
  async function drlApply(dryRun) {
    if (!S.drl) return;
    const picked = S.drl.items.filter((x) => x.checked && x.title.trim() && x.prompt.trim());
    if (!picked.length) { toast(t('panel.err.colIncomplete')); return; }
    if (S.phase === 'setup' && S.setup) {
      const room = Math.max(0, M.LIMITS.columns - S.setup.cols.length);
      if (picked.length > room) { toast(t('panel.err.limit.columns', { n: M.LIMITS.columns })); return; }
      picked.forEach((item) => {
        S.setup.cols.push({
          id: M.newColumnId(S.setup.cols), title: item.title.trim().slice(0, M.LIMITS.title),
          prompt: item.prompt.trim().slice(0, M.LIMITS.prompt), type: item.type || 'text',
          guidance: item.guidance ? item.guidance.trim().slice(0, M.LIMITS.guidance) : undefined,
          order: S.setup.cols.length
        });
      });
      if (S.setup.tpl !== 'blank') S.setup.tpl = null;
      S.drl = null;
      renderSetup();
      return;
    }
    if (!S.T) return;
    const room = Math.max(0, M.LIMITS.columns - S.T.cols.length);
    if (picked.length > room) { toast(t('panel.err.limit.columns', { n: M.LIMITS.columns })); return; }
    const added = [];
    const set = {};
    picked.forEach((item) => {
      const col = {
        id: M.newColumnId(S.T.cols), title: item.title.trim().slice(0, M.LIMITS.title),
        prompt: item.prompt.trim().slice(0, M.LIMITS.prompt), type: item.type || 'text',
        guidance: item.guidance ? item.guidance.trim().slice(0, M.LIMITS.guidance) : undefined,
        order: S.T.cols.length
      };
      S.T.cols.push(col);
      added.push(col);
      set['col:' + col.id] = M.colEntry(col);
    });
    S.drl = null; S.panel = null;
    let targets = added.reduce((out, c) => out.concat(M.columnTargets(c.id, ctx())), []);
    if (dryRun) targets = M.dryRunTargets(targets, ctx(), 10).sampleTargets;
    const optSnap = S.ai.ready && !M.isActiveRun(S.run) && targets.length ? beginOptimistic(targets, added.length === 1 ? added[0].title : null) : null;
    render();
    if (await writeEntries(set)) {
      if (optSnap && optSnap.cancelled) return;
      if (targets.length) startRun(targets, added.length === 1 ? added[0].title : null, null, optSnap);
      else if (optSnap) { rollbackOptimistic(optSnap); renderChrome(); }
    } else if (optSnap && !optSnap.cancelled) {
      rollbackOptimistic(optSnap);
      renderChrome();
    }
  }

  // 表
  async function renameTable(name) {
    const n = String(name || '').trim().slice(0, M.LIMITS.name);
    S.renaming = false;
    if (!n || n === S.T.name) return render();
    S.T.name = n;
    render();
    try { await B.rename(S.T.id, n); S.tables = await B.listTables(); } catch (e) { toast(errText(e)); }
  }

  // ---------------------------------------------------------------- 首次设置
  function openSetup(T) {
    stopPolling();
    commitPendingDelete();
    resetEst(true);
    const tpl = 'ma';
    S.setup = {
      table: T, prev: S.T && S.T !== T ? S.T.id : null,
      sel: new Set(T ? T.rows.map((r) => r.fileId) : []),
      tpl: T && T.cols.length ? null : tpl,
      tplTab: 'preset', teamTplId: null,
      tableInstructions: (T && T.meta && T.meta.tableInstructions) || '',
      instOpen: !!(T && T.meta && T.meta.tableInstructions),
      cols: T && T.cols.length ? T.cols.map((c) => Object.assign({}, c)) : TPL.columnsOf(tpl, t),
      adding: false
    };
    S.guided = null;
    S.colTypeDraft.nc = {};
    S.improveState.nc = {};
    S.improveSeq++;
    S.phase = 'setup';
    S.menu = null;
    loadTeamTemplates();
    render();
  }
  function setupGroups() {
    const groups = new Map();
    (S.fileList || []).forEach((f) => {
      const parts = f.path.split('/');
      const g = parts.length > 1 ? parts[0] : '';
      if (!groups.has(g)) groups.set(g, []);
      groups.get(g).push(f.id);
    });
    return [...groups.entries()].sort((a, b) => a[0].localeCompare(b[0], locale, { numeric: true }));
  }
  async function runFromSetup(dryRun) {
    const st = S.setup;
    if (!st || !st.sel.size || !st.cols.length || S.busy) return;
    resetEst(false);
    S.busy = true;
    renderSetupFoot();
    try {
      let doc = st.table;
      if (!doc) {
        const tplName = st.tpl && st.tpl !== 'blank' ? t('panel.tpl.' + st.tpl + '.name') : t('panel.table.defaultName', { n: S.tables.length + 1 });
        const created = await B.create(tplName.slice(0, M.LIMITS.name));
        doc = { id: created.id, name: created.name, version: created.version };
      }
      const nowIso = new Date().toISOString();
      const allSelected = st.sel.size === (S.fileList || []).length;
      const selFolders = new Set();
      const allFolders = new Set();
      (S.fileList || []).forEach((f) => {
        const parts = f.path.split('/');
        const top = parts.length > 1 ? parts[0] : '';
        allFolders.add(top);
        if (st.sel.has(f.id)) selFolders.add(top);
      });
      const excludedFolders = [...allFolders].filter((dir) => !selFolders.has(dir));
      const syncScope = allSelected ? { all: true } : { all: false, folders: [...selFolders], excludedFolders };
      const tableInstructions = M.normTableInstructions(st.tableInstructions);
      const meta = { schema: 1, template: st.teamTplId ? ('team:' + st.teamTplId) : (st.tpl || 'custom'), createdAt: nowIso, lastSyncedAt: nowIso, syncScope };
      if (tableInstructions) meta.tableInstructions = tableInstructions;
      const set = { meta, view: { sort: null, filters: {}, widths: {} } };
      const remove = [];
      if (st.table) {
        st.table.cols.forEach((c) => { if (!st.cols.some((x) => x.id === c.id)) remove.push('col:' + c.id); });
        st.table.rows.forEach((r) => { if (!st.sel.has(r.fileId)) remove.push('row:' + r.fileId); });
      }
      st.cols.forEach((c, i) => { c.order = i; set['col:' + c.id] = M.colEntry(c); });
      let order = 0;
      (S.fileList || []).forEach((f) => { if (st.sel.has(f.id)) set['row:' + f.id] = { fileId: f.id, pathAtAdd: f.path, order: order++ }; });
      await B.patch(doc.id, set, remove);
      S.tables = await B.listTables();
      S.busy = false;
      resetEst(true);
      S.setup = null;
      S.drl = null;
      S.guided = null;
      await openTable(doc.id);
      let targets = M.pendingTargets(ctx(), t);
      if (dryRun) targets = M.dryRunTargets(targets, ctx(), 10).sampleTargets;
      if (targets.length) startRun(targets);
    } catch (e) {
      S.busy = false;
      toast(errText(e));
      renderSetupFoot();
    }
  }

  // ---------------------------------------------------------------- 导出
  function stamp() {
    const d = new Date(); const p = (n) => String(n).padStart(2, '0');
    return d.getFullYear() + p(d.getMonth() + 1) + p(d.getDate()) + '-' + p(d.getHours()) + p(d.getMinutes());
  }
  /**
   * extract.passage 与 docs.* 共用宿主每（插件，用户）每分钟 300 次的额度（PLUGIN_SPEC §8.4）。导出取上下文在一分钟里
   * 最多用 PASSAGE_PER_MIN 次，其余额度留给确认 / 修改 / 存视图；右侧栏的单次读取也记进来但不拦。
   */
  const PASSAGE_PER_MIN = 120;
  const PASSAGE_BEFORE = 400; // 右侧栏与导出同一个前文长度：条款号从前文里找，长度不同位置就随谁先取而变
  const passageTimes = [];
  function passageBudget() {
    const now = Date.now();
    while (passageTimes.length && now - passageTimes[0] > 60000) passageTimes.shift();
    return PASSAGE_PER_MIN - passageTimes.length;
  }
  /**
   * 导出前把每处引文的上下文取齐（出处表的“位置”要从前文里找条款号，film r1 #15）。已取过的复用；
   * 同时最多 6 个请求；超出本分钟的份额或遇到额度错误就停，这些不记成取不到（下次导出再取）。
   * 返回 { done, total }：done 是已有结果的（取到，或宿主说引文不存在）。
   */
  async function loadPassagesFor(rows) {
    const c = ctx(); const keys = new Map();
    rows.forEach((r) => {
      c.cols.forEach((col) => {
        const cell = c.cells.get(M.cellKey(r.fileId, col.id));
        if (!cell || cell.basis !== 'clause') return;
        const qs = (cell.quotes || []).concat(M.oldQuotes(cell));
        qs.forEach((q) => {
          const targetFid = String((q.locator && q.locator.fileId) || q.fileId || r.fileId);
          const tf = S.files.get(targetFid);
          if (M.extOf((tf && tf.path) || (targetFid === r.fileId ? M.fileLabel(r, c).path : '')) === 'pdf') return;
          const key = passageKey(targetFid, q);
          if (!keys.has(key)) keys.set(key, [targetFid, q, key]);
        });
      });
    });
    const settled = (p) => p && (p.state === 'ok' || (p.state === 'err' && !p.retry));
    const list = [...keys.values()].filter(([, , k]) => !settled(S.passages.get(k)));
    let next = 0; let stop = false;
    const worker = async () => {
      while (!stop && next < list.length) {
        if (passageBudget() <= 0) { stop = true; break; }
        const [fid, q, key] = list[next++];
        passageTimes.push(Date.now());
        const loc = q.locator || {};
        try {
          const params = { tableId: S.T.id, fileId: fid, quote: loc.quote || q.text, before: PASSAGE_BEFORE, after: 200 };
          if (loc.occurrence) params.occurrence = loc.occurrence;
          const data = await B.passage(params);
          S.passages.set(key, { state: 'ok', data, q });
        } catch (e) {
          if (e && e.code === 'not_found') S.passages.set(key, { state: 'err', q });
          else if (e && e.code === 'quota_exceeded') stop = true;
        }
      }
    };
    await Promise.all(Array.from({ length: Math.min(6, list.length) }, worker));
    let done = 0;
    keys.forEach((v, k) => { if (settled(S.passages.get(k))) done++; });
    return { done, total: keys.size };
  }
  async function exportAs(fmt, filtered) {
    const rows = filtered ? S.rows : M.activeRows(ctx());
    if (rows.length > 20) toast(t('panel.toast.exporting'));
    const got = await loadPassagesFor(rows);
    let allComments = [];
    if (fmt === 'xlsx' && S.exportIncludeComments && S.collabOk) {
      try {
        const res = await B.listComments(S.T.id);
        allComments = (res && res.comments) || [];
      } catch (e) { /* best effort */ }
    }
    const passageOf = (fid, q) => { const p = S.passages.get(passageKey(fid, q)); return p && p.state === 'ok' ? p.data : null; };
    const data = M.exportRows(ctx(), rows, t, { passageOf, includeComments: fmt === 'xlsx' && S.exportIncludeComments, comments: allComments });
    const base = String(S.T.name || t('panel.title')).replace(/[\\/:*?"<>|]+/g, ' ').trim().slice(0, 80) + (filtered ? t('panel.export.filteredSuffix') : '');
    const name = base + '-' + stamp() + '.' + fmt;
    let bytes;
    if (fmt === 'xlsx') {
      const sheets = [{ name: t('panel.export.sheetMain'), rows: data.main, widths: data.mainWidths, fills: data.mainFills }, { name: t('panel.export.sheetSrc'), rows: data.src, widths: data.srcWidths }];
      if (data.comments && data.comments.length > 1) sheets.push({ name: t('panel.export.sheetComments'), rows: data.comments, widths: data.commentsWidths });
      if (S.exportIncludeAudit && S.collabOk) {
        try {
          const events = await window.AWD_TR_AUDIT.load(B, S.T.id);
          sheets.push({ name: t('panel.audit.sheet'), rows: window.AWD_TR_AUDIT.rows(events) });
        } catch (e) { toast(errText(e)); return; }
      }
      bytes = XLSX.buildXlsx(sheets);
    } else {
      const c = ctx();
      bytes = DOCX.buildDocx({
        title: S.T.name, subtitle: t('panel.export.docSub', { n: rows.length, c: c.cols.length, d: new Date().toLocaleDateString(locale) }),
        head: [t('panel.export.file')].concat(c.cols.map((x) => x.title)), widths: [1.3].concat(c.cols.map(() => 1)),
        rows: rows.map((r) => {
          const fs = M.fileState(r, c);
          const lab = M.fileLabel(r, c);
          // 读不了的文件：原因只在文件格里写一次，问题格留空（film r1 #15）
          const bad = M.rowBad(fs);
          const first = { main: lab.name, sub: prettyFolder(lab.folder) + (bad ? (lab.folder ? '\n' : '') + M.fileReason(fs, t) : fs.cat === 'partial' ? (lab.folder ? '\n' : '') + t('panel.file.partial', { p: fs.pct }) : '') };
          return [first].concat(c.cols.map((col) => {
            if (bad) return { main: '' };
            const ci = M.cellInfo(r, col, c, t, fs);
            if (ci.kind === 'notReached') return { main: ci.failed ? t('panel.v.notRead') : t('panel.v.notReached') };
            if (ci.kind !== 'answer') return { main: '—' };
            const tag = ci.cat === 'check' ? (ci.d.mismatch ? t('panel.tag.mismatch') : t('panel.cc.check')) : ci.cat === 'confirmed' || ci.cat === 'edited' || ci.cat === 'stale' ? t('panel.cc.' + ci.cat) : '';
            return { main: ci.d.mismatch && !ci.d.edited ? ci.d.why : ci.d.text, sub: ci.d.mismatch && !ci.d.edited ? '' : ci.d.why, tag };
          }));
        }),
        appendixTitle: t('panel.side.src'),
        appendix: data.src.slice(1).map((s) => ({ heading: s[0] + ' · ' + s[1] + (s[4] ? ' · ' + s[4] : ''), text: s[5], struck: String(s[4]).startsWith(t('panel.src.old')) }))
      });
    }
    try {
      const res = await window.awd.call('files.download', { name, data: bytes });
      // 宿主存好了（saved:true）会自己说存在哪里、给「打开 / 在访达中显示」，插件不再说“已开始下载”
      const saved = !!(res && res.saved === true);
      // 没取齐的引文位置说清楚，不让出处表悄悄留空（review-2408 #1）
      if (got.done < got.total) toast((saved ? '' : t('panel.toast.exported', { f: name }) + (/^(zh|ja)/.test(locale) ? '。' : '. ')) + t('panel.toast.whereSome', { x: got.done, y: got.total }), null, null, 10000);
      else if (!saved) toast(t('panel.toast.exported', { f: name }));
    } catch (e) {
      if (e && e.code === 'cancelled') return; // 用户自己关了另存为对话框
      toast(errText(e));
    }
  }

  // ---------------------------------------------------------------- 渲染：外壳
  function render() {
    S.menu = S.menu && S.phase === 'grid' ? S.menu : null;
    app.textContent = '';
    grid = null;
    if (S.phase === 'loading') { app.appendChild(h('div', { class: 'tr-msg' }, h('span', { class: 'skel' }), h('span', { class: 'skel' }))); return; }
    if (S.phase === 'message') { app.appendChild(h('div', { class: 'tr-msg', attrs: { role: 'status' } }, h('p', { text: S.fatal }))); return; }
    const tr = h('div', { class: 'tr' });
    app.appendChild(tr);
    if (S.phase === 'setup') {
      tr.append(h('div', { class: 'tr-banner' }), h('div', { class: 'setup' }));
      renderBanner(); renderSetup();
    } else {
      tr.append(h('div', { class: 'tr-top' }), h('div', { class: 'tr-banner' }), h('div', { class: 'tr-count', attrs: { role: 'toolbar' } }),
        h('div', { class: 'tr-batch-slot' }),
        h('div', { class: 'tr-body' },
          h('div', { class: 'grid-wrap', attrs: { tabindex: '0', 'aria-label': S.T.name } }),
          h('div', { class: 'cv-slot', attrs: { tabindex: '0', hidden: S.viewMode !== 'column' } }),
          h('div', { class: 'side-slot' })));
      setupGrid();
      cvApi.applyVerificationClass();
      cvApi.syncBodyMode();
      renderTop(); renderBanner(); renderCount(); renderBatchBar(); renderGridRows(); renderSide();
      if (S.viewMode === 'column' && CV) CV.render(cvApi);
    }
    renderMenu(); renderToast();
  }
  function renderChrome() {
    if (S.phase !== 'grid') return;
    renderTop(); renderBanner(); renderCount();
    if (grid) grid.refreshHead();
    renderSide();
    if (S.viewMode === 'column' && CV) CV.render(cvApi);
  }
  /** 有筛选、查找或排序时，表里的行由用户的操作决定，数据变化不增删、不挪动行（film r2 #13 / #15） */
  function renderBatchBar() {
    const slot = $('.tr-batch-slot'); if (!slot) return;
    const tr = $('.tr');
    if (tr) tr.classList.toggle('batch-on', S.selRows.size > 0);
    slot.textContent = '';
    if (!S.collabOk || !S.canWrite || !S.selRows.size) return;
    slot.appendChild(h('div', { class: 'tr-batch', attrs: { role: 'region' } },
      h('b', { text: t('panel.assign.selectedRows', { n: S.selRows.size }) }),
      h('button', { class: 'btn xs primary', data: { act: 'batchAssignMenu' }, text: t('panel.assign.batchBtn') }),
      h('button', { class: 'btn xs', data: { act: 'batchUnassign' }, text: t('panel.assign.clear') }),
      h('span', { class: 'grow' }),
      h('button', { class: 'btn xs ghost', data: { act: 'clearRowSel' }, text: t('panel.btn.cancel') })));
  }
  function viewFrozen() {
    const f = S.ui.filters || {};
    return !!(S.ui.chip || S.ui.search || S.ui.sort || S.ui.nlFilter || (S.ui.assignee && S.ui.assignee !== 'all') || Object.keys(f).some((k) => f[k] && f[k].length));
  }
  const filterOn = () => { const f = S.ui.filters || {}; return !!(S.ui.chip || S.ui.search || S.ui.nlFilter || (S.ui.assignee && S.ui.assignee !== 'all') || Object.keys(f).some((k) => f[k] && f[k].length)); };
  function refreshAfterData(changedFiles) {
    if (S.phase !== 'grid' || !grid) return;
    const next = M.visibleRows(ctx(), S.ui, t, locale);
    if (viewFrozen()) {
      // 行集合与顺序保持到用户改筛选或点「刷新筛选」；只去掉已不在表里的行（取消勾选的文件夹等），变了几行写在计数行
      const active = new Set(M.activeRows(ctx()).map((r) => r.fileId));
      const kept = S.rows.filter((r) => active.has(r.fileId));
      S.drift = viewDrift(kept, next);
      if (kept.length !== S.rows.length) { S.rows = kept; fixSel(); grid.setRows(kept); }
      else grid.patchRows([...changedFiles]);
    } else {
      S.drift = 0;
      if (next.map((r) => r.fileId).join('|') !== S.rows.map((r) => r.fileId).join('|')) { S.rows = next; fixSel(); grid.setRows(next); }
      else grid.patchRows([...changedFiles]);
    }
    renderChrome();
    setTimeout(() => { const now = performance.now(); S.justFilled.forEach((v, k) => { if (now - v > 400) S.justFilled.delete(k); }); }, 500);
  }
  /** 眼前的行与按当前筛选重算的行差几行：多出的 + 少了的；集合相同只是顺序变了时数位置变了的行 */
  function viewDrift(cur, next) {
    const a = new Set(cur.map((r) => r.fileId)); const b = new Set(next.map((r) => r.fileId));
    let n = 0;
    a.forEach((id) => { if (!b.has(id)) n++; });
    b.forEach((id) => { if (!a.has(id)) n++; });
    if (!n) cur.forEach((r, i) => { if (next[i] && next[i].fileId !== r.fileId) n++; });
    return n;
  }
  /** 找这一行里符合当前格子状态筛选的第一列（优先保留当前列）；读不了的整行消息返回 null（film r3 #3） */
  function matchingColForChip(row, preferredColId) {
    if (!S.T || !S.T.cols.length) return preferredColId;
    const c = ctx();
    const fs = M.fileState(row, c);
    if (M.rowBad(fs)) return null;
    const ch = S.ui.chip && S.ui.chip.k === 'c' ? S.ui.chip.v : null;
    if (!ch) return preferredColId;
    const pref = preferredColId ? S.T.cols.find((x) => x.id === preferredColId) : null;
    if (pref && M.cellInfo(row, pref, c, t, fs).cat === ch) return pref.id;
    const hit = S.T.cols.find((x) => M.cellInfo(row, x, c, t, fs).cat === ch);
    return hit ? hit.id : preferredColId;
  }
  /**
   * 选中格所在的行不在表里了（换了筛选）：右侧栏开着就移到第一行符合当前格子状态筛选的列（无状态筛选时保留同列），
   * 一行都没有就关掉右侧栏；右侧栏没开时只取消选中（film r2 #9 / r3 #3）。
   * 刚点击开启格子状态筛选（preferChip=true）且当前行仍在表里、非编辑态时，也切到这一行第一个命中列。返回是否改了选中。
   */
  function fixSel(preferChip) {
    if (!S.sel) return false;
    const curRow = S.rows.find((r) => r.fileId === S.sel.row);
    if (curRow) {
      if (preferChip && !S.editing) {
        const nextCol = matchingColForChip(curRow, S.sel.col);
        if (nextCol && nextCol !== S.sel.col) {
          S.sel = { row: curRow.fileId, col: nextCol };
          return true;
        }
      }
      return false;
    }
    S.editing = false; S.draftShort = null;
    if (S.panel === 'cell' && S.rows.length) {
      const col = matchingColForChip(S.rows[0], S.sel.col) || S.sel.col;
      S.sel = { row: S.rows[0].fileId, col };
    } else { S.sel = null; if (S.panel === 'cell') S.panel = null; }
    return true;
  }
  function renderGridRows(preferChip) {
    if (!grid) return;
    S.rows = M.visibleRows(ctx(), S.ui, t, locale);
    S.drift = 0;
    const moved = fixSel(!!preferChip);
    grid.setRows(S.rows);
    if (moved) {
      if (!S.panel || S.panel === 'cell') renderSide();
      if (S.sel) {
        const idx = S.rows.findIndex((r) => r.fileId === S.sel.row);
        if (idx >= 0) grid.ensureRowVisible(idx);
        ensureColVisible(S.sel.col, S.sel.row);
      }
    }
    if (S.viewMode === 'column' && CV) CV.render(cvApi);
  }

  // ---------------------------------------------------------------- 标题行
  /** 走用户自己 AI 账户的运行：费用由那一家收，不报金额（dev-board#2863） */
  const ownAccount = (R) => !!(R && R.cost && R.cost.channel === 'own');
  const noCost = (R) => t(ownAccount(R) ? 'panel.cost.own' : 'panel.cost.unknown');
  function statusLine() {
    const R = S.run;
    if (!R) return null;
    const c = R.counts || {};
    const cost = R.cost || {};
    const est = R.estimate || {};
    const currency = cost.currency || est.currency;
    const active = M.isActiveRun(R);
    const estCents = est.cents != null ? est.cents : cost.estimateCents;
    const estText = estCents != null && currency ? money(estCents, currency) : '';
    let costFrag = '';
    if (active) {
      // 运行中：已花多少 + 宿主给的预计总数（film r1 #3）
      const spent = c.calls ? M.runCents(R) : null;
      if (spent != null && currency) costFrag = estText ? t('panel.cost.soFarOf', { c: money(spent, currency), e: estText }) : t('panel.cost.soFar', { c: money(spent, currency) });
      else if (estText) costFrag = t('panel.cost.estimate', { e: estText });
      else if (c.calls > 0 || est.calls > 0) costFrag = noCost(R); // 有调用而价格未知：明说，不留空（dev-board#2837）
    } else costFrag = finishedCost(R);
    let text; let cls = '';
    if (R.status === 'awaiting_confirmation') {
      text = S.startedRunId === R.id ? t('panel.st.confirming', { calls: est.calls || '' }) : t('panel.st.confirmingOther'); cls = 'warn';
      costFrag = S.startedRunId !== R.id ? '' : estText ? t('panel.cost.estimate', { e: estText }) : noCost(R);
    } else if (active) {
      cls = 'busy';
      if (S.runLabel) text = t('panel.st.runningCol', { col: S.runLabel, d: c.cellsDone || 0, n: c.cellsTotal || 0 });
      else text = t('panel.st.reading', { d: c.filesDone || 0, n: c.filesTotal || 0 });
    } else if (R.status === 'interrupted') { text = t('panel.st.interrupted', { r: R.remainingFiles || 0 }); cls = 'warn'; costFrag = ''; }
    else if (R.status === 'cancelled') { text = t('panel.st.stopped', { d: c.filesDone || 0, n: c.filesTotal || 0 }); cls = 'warn'; }
    else if (R.status === 'failed') { text = t('panel.st.failed') + (R.error ? ' · ' + R.error : ''); cls = 'warn'; }
    else if (stoppedEarly(R)) { text = t('panel.st.stoppedEarly') + (R.error ? ' · ' + R.error : ''); cls = 'warn'; }
    else {
      const k = M.activeRows(ctx()).filter((r) => M.fileState(r, ctx()).cat === 'failed').length;
      text = k ? t('panel.st.doneFailed', { k }) : t('panel.st.done');
      if (k) cls = 'warn';
    }
    // 扫描件的云端识别另行计费、不在这些金额里：表里有扫描件才说（老宿主不带 ocr 就不说，contract-changes 29）
    const ocrApart = cost.ocr === 'billed_separately' || (R.tableCost && R.tableCost.ocr === 'billed_separately');
    if (costFrag && ocrApart && M.hasScan(ctx(), S.scanSeen)) costFrag += ' · ' + t('panel.cost.ocrApart');
    return { text: costFrag ? text + ' · ' + costFrag : text, cls, pct: active ? pctOf(R) : 0, active, title: R.error || '' };
  }
  /**
   * 跑完的运行：这张表一共花了多少（表里记下的每次运行之和），有过不止一次运行时也写本次花了多少；
   * 一次什么也没做的重跑（0）不显示成“花费 $0.00”顶掉之前的花费（film r1 #11）
   */
  function finishedCost(R) {
    if (ownAccount(R)) return R.counts && R.counts.calls > 0 ? noCost(R) : '';
    const mine = M.runCents(R);
    const cur = (R.cost && R.cost.currency) || (R.estimate && R.estimate.currency);
    const tot = M.tableCost(S.T && S.T.runs, R);
    // 有花费未知的运行：不写合计，只写本次自己已知的金额（dev-board#2837）
    if (tot && tot.runs > 1 && tot.unknown) return (mine > 0 && cur ? t('panel.cost.thisRun', { c: money(mine, cur) }) + ' · ' : '') + t('panel.cost.unknown');
    if (M.costUnknown(R)) return t('panel.cost.unknown');
    if (tot && tot.runs > 1 && tot.cents > 0) {
      // 宿主给的 tableCost 数的就是全表；老宿主用插件自己的账：只有表里每次运行都记进了账（格子上的 runId 都在账上、
      // 没有别的币种）才叫“全表合计”，否则说清是几次的合计
      const known = new Set(S.T.runs.keys()); known.add(M.safeId(R.id, 'run'));
      let whole = !tot.skipped && !tot.own;
      if (whole && !tot.whole) S.cells.forEach((c) => { if (c.runId != null && !known.has(M.safeId(c.runId, 'run'))) whole = false; });
      const all = whole ? t('panel.cost.total', { c: money(tot.cents, tot.currency) }) : t('panel.cost.recorded', { n: tot.runs, c: money(tot.cents, tot.currency) });
      return mine > 0 && cur ? t('panel.cost.thisRun', { c: money(mine, cur) }) + ' · ' + all : all;
    }
    if (!(mine > 0) || !cur) return '';
    return R.cost && R.cost.settled && R.cost.settledCents != null ? t('panel.cost.settled', { c: money(mine, cur) }) : t('panel.cost.about', { c: money(mine, cur) });
  }
  /** 运行结束（或打开表时看到的是已结束的运行）：记进表的花费账、记下单价给下次预估、告诉用户重读的结果 */
  function noteFinishedRun() {
    const R = S.run; const T = S.T;
    if (!T || !R || M.isActiveRun(R) || R.status === 'awaiting_confirmation') return;
    const cents = M.runCents(R);
    const cur = (R.cost && R.cost.currency) || (R.estimate && R.estimate.currency);
    const unknown = M.costUnknown(R); // 花费未知也记一笔，之后的合计才知道少了它
    if ((cents != null || unknown) && cur && !T.ledgerReadOnly) {
      const id = M.safeId(R.id, 'run');
      const v = { cents: unknown ? null : Math.round(cents * 100) / 100, currency: cur, settled: !!(R.cost && R.cost.settled) };
      if (unknown) v.unknown = true;
      const prev = T.runs.get(id);
      T.unsavedRuns = T.unsavedRuns || new Set();
      if (!prev || prev.cents !== v.cents || prev.currency !== v.currency || prev.settled !== v.settled) {
        T.runs.set(id, Object.assign({ at: R.finishedAt || new Date().toISOString() }, v));
        T.unsavedRuns.add(id);
      }
      // 之前没写进去的（额度、网络）这次一并补记；只有没有写权限才不再写
      if (T.unsavedRuns.size) {
        const ids = [...T.unsavedRuns]; const set = {};
        ids.forEach((k) => { set['run:' + k] = T.runs.get(k); });
        B.patch(T.id, set).then((res) => { ids.forEach((k) => T.unsavedRuns.delete(k)); (res && res.entries || []).forEach((e) => T.versions.set(e.key, e.version)); })
          .catch((e) => { if (e && e.code === 'permission_denied') T.ledgerReadOnly = true; }); // 只读成员写不进：只显示本次的花费
      }
    }
    const calls = R.counts && R.counts.calls;
    if (cents > 0 && calls > 0 && cur) {
      S.rate = { centsPerCall: cents / calls, currency: cur };
      try { window.awd.storage.set('rate', S.rate); } catch (e) { /* 存不下就只用这次 */ }
    }
    const ids = S.rereads.get(String(R.id));
    if (ids) {
      S.rereads.delete(String(R.id));
      const c = ctx();
      ids.forEach((fid) => {
        const row = T.rows.find((r) => r.fileId === fid); if (!row) return;
        const fs = M.fileState(row, c);
        const name = M.fileLabel(row, c).name;
        // 宿主只有“扫描件没开识别”这一句按运行语言写（简繁中文或英文，写明去设置里哪一项改，contract-changes 27），
        // 运行语言与界面一致且是中英文时优先用它；其余原因宿主只写中文或英文（繁体也是简体），一律用插件自己按失败类翻译的原因与提示（review-2408-b #3）
        const rf = S.runFiles && S.runFiles.get(String(fid));
        const detail = M.ocrOff(fs) && R.language === locale && /^(zh|en)/i.test(locale) ? String((rf && rf.failureDetail) || '').trim().replace(/[。．.!！\s]+$/u, '') : '';
        if (M.rowBad(fs) && detail) toast(t('panel.toast.rereadStill', { f: name, why: detail }), null, null, 10000);
        else if (M.rowBad(fs)) toast(t('panel.toast.rereadStill', { f: name, why: M.fileReason(fs, t) }) + (M.ocrOff(fs) ? (/^(zh|ja)/.test(locale) ? '' : ' ') + t('panel.file.ocrHint') : ''), null, null, 8000);
        else toast(t('panel.toast.rereadOk', { f: name }));
      });
    }
  }
  /** 额度用完或插件被停用而提前结束的 partial（contract-changes 17/18）：要说原因、给“继续运行”（review-2407 #3） */
  function stoppedEarly(R) { return !!R && R.status === 'partial' && (!!R.error || R.remainingFiles > 0); }
  function pctOf(R) {
    const c = R.counts || {};
    if (S.runLabel && c.cellsTotal) return Math.round((c.cellsDone / c.cellsTotal) * 100);
    return c.filesTotal ? Math.round(((c.filesDone || 0) / c.filesTotal) * 100) : 0;
  }
  function renderTop() {
    const top = $('.tr-top'); if (!top) return;
    const restore = keepFocus(top);
    top.textContent = '';
    const st = statusLine();
    const R = S.run;
    const noAi = !S.ai.ready;
    let runBtn = null;
    if (R && M.isActiveRun(R) && R.status !== 'awaiting_confirmation') {
      runBtn = h('button', { class: 'btn sm', data: { act: 'stop' }, title: t('panel.btn.stop') }, ic('stop', 'sm'), h('span', { class: 'lbl-txt', text: t('panel.btn.stop') }));
    } else if (R && (R.status === 'interrupted' || R.status === 'cancelled' || R.status === 'failed' || stoppedEarly(R) || (R.status === 'awaiting_confirmation' && S.confirming !== R.id))) {
      runBtn = h('button', { class: 'btn sm primary', data: { act: 'resume' }, disabled: noAi, title: t('panel.btn.resume') }, ic('play', 'sm'), h('span', { class: 'lbl-txt', text: t('panel.btn.resume') }));
    } else if (!R || !M.isActiveRun(R)) {
      const pend = M.pendingTargets(ctx(), t);
      if (pend.length) {
        const pendCols = new Set(pend.map((x) => x[1]));
        const pendRows = new Set(pend.map((x) => x[0]));
        const allNeverRan = pend.every((x) => !S.cells.has(M.cellKey(x[0], x[1])));
        const someAlreadyRanSameCols = M.activeRows(ctx()).some((r) => !pendRows.has(r.fileId) && [...pendCols].some((cid) => {
          const cell = S.cells.get(M.cellKey(r.fileId, cid));
          return cell && cell.basis && cell.basis !== 'not_read';
        }));
        const lbl = allNeverRan && someAlreadyRanSameCols
          ? t('panel.btn.runRemaining', { n: pendRows.size })
          : t('panel.btn.runK', { k: pend.length });
        runBtn = h('button', { class: 'btn sm primary', data: { act: 'runPending' }, disabled: noAi, title: lbl }, ic('play', 'sm'), h('span', { class: 'lbl-txt', text: lbl }));
      }
    }
    const nameEl = S.renaming
      ? h('input', { class: 'inp rename', attrs: { id: 'rename', maxlength: String(M.LIMITS.name), 'aria-label': t('panel.menu.rename') }, value: draft('rename', S.T.name) })
      : h('button', { class: 'tr-name', data: { act: 'tables' }, attrs: { 'aria-haspopup': 'menu' } }, h('span', { text: S.T.name }), ic('chev', 'sm'));
    top.append(nameEl);
    if (st) top.append(h('span', { class: 'tr-run ' + st.cls, title: st.title, attrs: { 'aria-live': 'polite' } }, h('i', { class: 'dot' }), h('span', { text: st.text })));
    top.append(h('span', { class: 'tr-actions' },
      runBtn,
      S.collabOk ? h('button', { class: 'btn sm', data: { act: 'notifications' }, title: t('panel.notify.title'), attrs: { 'aria-haspopup': 'menu', 'aria-label': t('panel.notify.title') } },
        ic('bell', 'sm'), h('span', { class: 'lbl-txt', text: t('panel.notify.title') }),
        S.unread ? h('span', { class: 'notification-badge', text: String(S.unread > 99 ? '99+' : S.unread), attrs: { 'aria-live': 'polite' } }) : null) : null,
      h('button', { class: 'btn sm' + (S.panel === 'ask' ? ' on' : ''), data: { act: 'ask' }, title: t('panel.btn.ask'), attrs: { 'aria-pressed': String(S.panel === 'ask') } }, ic('ask', 'sm'), h('span', { class: 'lbl-txt', text: t('panel.btn.ask') })),
      h('button', { class: 'btn sm' + (S.panel === 'files' || S.panel === 'add' ? ' on' : ''), data: { act: 'files' }, title: t('panel.btn.files'), attrs: { 'aria-pressed': String(S.panel === 'files') } }, ic('file', 'sm'), h('span', { class: 'lbl-txt', text: t('panel.btn.files') })),
      h('button', { class: 'btn sm' + (S.panel === 'questions' ? ' on' : ''), data: { act: 'questions' }, title: t('panel.btn.questions'), attrs: { 'aria-pressed': String(S.panel === 'questions') } }, ic('list', 'sm'), h('span', { class: 'lbl-txt', text: t('panel.btn.questions') })),
      S.collabOk && S.canShare ? h('button', { class: 'btn sm' + (S.panel === 'share' ? ' on' : ''), data: { act: 'share' }, title: t('panel.share.btn'), attrs: { 'aria-pressed': String(S.panel === 'share') } }, ic('share', 'sm'), h('span', { class: 'lbl-txt', text: t('panel.share.btn') })) : null,
      h('button', { class: 'btn sm', data: { act: 'export' }, title: t('panel.btn.export'), attrs: { 'aria-haspopup': 'menu' } }, ic('dl', 'sm'), h('span', { class: 'lbl-txt', text: t('panel.btn.export') }))));
    if (st && st.active) top.append(h('div', { class: 'tr-prog' }, h('i', { style: { width: st.pct + '%' } })));
    restore();
    if (S.renaming) setTimeout(() => { const i = $('#rename'); if (i && document.activeElement !== i) { i.focus(); i.select(); } }, 0);
  }
  function renderBanner() {
    const b = $('.tr-banner'); if (!b) return;
    b.textContent = '';
    if (!S.ai.ready) {
      const reason = S.ai.reason || 'sign_in';
      const box = h('div', { class: 'notice', attrs: { role: 'status' } }, h('span', { text: t('panel.ai.' + (reason === 'no_balance' ? (S.ai.topUp === false ? 'noBalanceNoTopUp' : 'noBalance') : reason === 'sign_in' ? 'signIn' : 'unavailable')) }));
      if (reason === 'sign_in') box.append(h('button', { class: 'btn xs', data: { act: 'signin' }, text: t('panel.btn.signIn') }));
      b.appendChild(box);
    }
    if (S.phase === 'grid' && S.T && !M.isActiveRun(S.run)) {
      const { newFiles } = M.detectNewFiles(S.T, S.fileList);
      if (newFiles.length) {
        const lastAt = S.T.meta && S.T.meta.lastSyncedAt ? when(S.T.meta.lastSyncedAt) : '';
        b.appendChild(h('div', { class: 'notice sync', attrs: { role: 'status' } },
          ic('sync', 'sm'),
          h('span', { text: t('panel.sync.found', { n: newFiles.length }) }),
          lastAt ? h('span', { class: 'sync-time', text: t('panel.sync.last', { d: lastAt }) }) : null,
          h('button', { class: 'btn xs primary', data: { act: 'syncNew' }, disabled: S.busy, text: t('panel.sync.btn') })));
      }
    }
  }

  // ---------------------------------------------------------------- 计数行
  function renderCount() {
    const box = $('.tr-count'); if (!box) return;
    const prevSearch = $('#search');
    const hadFocus = prevSearch && document.activeElement === prevSearch;
    const pos = hadFocus ? prevSearch.selectionStart : null;
    box.textContent = '';
    const n = M.counts(ctx(), t, S.ui);
    const queuedLbl = M.isActiveRun(S.run) ? t('panel.fc.queued') : t('panel.fc.toread');
    const chip = (k, key, num, lbl, warn) => {
      const on = !!(S.ui.chip && S.ui.chip.k === k && S.ui.chip.v === key);
      // 待确认（AI 答了、你还没确认）与需核对（AI 自己标出没把握）字面相近：悬停说清区别（film r1 #12）
      const tip = k === 'c' && (key === 'todo' || key === 'check') ? t('panel.cc.' + key + 'Tip') : null;
      return h('button', { class: 'chip' + (on ? ' on' : '') + (num ? '' : ' zero') + (warn ? ' warn' : ''), data: { chip: k + ':' + key }, title: tip, attrs: { 'aria-pressed': String(on) } },
        key === 'confirmed' ? ic('check', 'mk ok') : key === 'edited' ? ic('pen', 'mk ed') : null,
        // 正在筛选的格子计数写上单位（43 格），与导出菜单的「39 份文件」不会混成一个数（film r2 #17）
        lbl + ' ', h('b', { text: on && k === 'c' ? t('panel.count.cells', { n: num }) : String(num) }), on ? ic('x', 'sm x') : null);
    };
    const files = ['read', 'bad', 'partial', 'failed', 'queued'].filter((k) => k === 'read' || n.fc[k]);
    const cells = ['todo', 'confirmed', 'edited', 'none', 'check'].concat(['stale', 'pending', 'nores'].filter((k) => n.cc[k]));
    const rfKeys = M.FLAGS.filter((k) => n.rf && n.rf[k]);
    const flagChips = rfKeys.length ? [
      h('span', { class: 'sep' }),
      h('span', { class: 'cg' }, rfKeys.map((k) => {
        const on = !!(S.ui.chip && S.ui.chip.k === 'r' && S.ui.chip.v === k);
        return h('button', { class: 'chip rf-' + k + (on ? ' on' : ''), data: { chip: 'r:' + k }, attrs: { 'aria-pressed': String(on) } },
          h('i', { class: 'fdot ' + k }), t('panel.flag.' + k) + ' ', h('b', { text: String(n.rf[k]) }), on ? ic('x', 'sm x') : null);
      }))
    ] : [];
    const nlUnknown = S.ui.nlFilter ? ((S.ui.nlFilter.failedCount || 0) + (S.ui.nlFilter.uninspectedCount || 0)) : 0;
    const nlLabel = nlUnknown > 0
      ? t('panel.batch.nlActiveUnknown', { n: S.rows.length, u: nlUnknown })
      : t('panel.batch.nlActive', { n: S.rows.length });
    const nlTitle = S.ui.nlFilter
      ? (nlUnknown > 0
          ? (S.ui.nlFilter.summary ? S.ui.nlFilter.summary + ' · ' : '') + t('panel.batch.scanWarning', {
              f: S.ui.nlFilter.failedCount || 0,
              u: S.ui.nlFilter.uninspectedCount || 0,
              n: S.ui.nlFilter.totalCandidates || 0
            })
          : (S.ui.nlFilter.summary || ''))
      : '';
    const nlPill = S.ui.nlFilter ? [
      h('span', { class: 'nl-pill' + (nlUnknown > 0 ? ' warn' : ''), title: nlTitle, attrs: nlUnknown > 0 ? { 'data-unknown': String(nlUnknown) } : null },
        h('span', { text: nlLabel }),
        h('button', { data: { act: 'clearNlFilter' }, title: t('panel.menu.clearFilter'), attrs: { 'aria-label': t('panel.menu.clearFilter') } }, ic('x', 'sm')))
    ] : [];
    box.append(
      h('span', { class: 'cg' }, h('span', { class: 'total num', text: t('panel.count.files', { n: n.files }) }),
        files.map((k) => chip('f', k, n.fc[k], k === 'queued' ? queuedLbl : t('panel.fc.' + k), k === 'bad' || k === 'partial' || k === 'failed'))),
      h('span', { class: 'sep' }),
      h('span', { class: 'cg' }, h('span', { class: 'total num', text: t('panel.count.cells', { n: n.cells }) }),
        cells.map((k) => chip('c', k, n.cc[k], t('panel.cc.' + k), k === 'check'))),
      ...flagChips,
      ...nlPill,
      ...(S.drift ? [h('span', { class: 'drift', attrs: { role: 'status' } }, h('span', { text: t('panel.filter.changed', { n: S.drift }) }),
        h('button', { class: 'lnk', data: { act: 'refreshView' }, text: t(filterOn() ? 'panel.filter.refresh' : 'panel.filter.resort') }))] : []),
      ...(S.collabOk ? [h('button', {
        class: 'chip assign-filter' + (S.ui.assignee && S.ui.assignee !== 'all' ? ' on' : ''),
        data: { act: 'assigneeFilter' },
        attrs: { 'aria-haspopup': 'menu' }
      }, ic('user', 'sm'), h('span', { text: assigneeFilterLabel() }), ic('chev', 'sm'))] : []),
      ...(CV ? [CV.renderToolbarControls(cvApi)] : []),
      h('span', { class: 'search-wrap' }, ic('search', 'sm'), h('input', { class: 'tr-search', attrs: { id: 'search', type: 'search', placeholder: t('panel.count.search'), 'aria-label': t('panel.count.search') }, value: S.ui.search })));
    if (hadFocus) { const s = $('#search'); s.focus(); try { s.setSelectionRange(pos, pos); } catch (e) { /* type=search 某些内核不支持 */ } }
  }

  // ---------------------------------------------------------------- 表格
  const DEFAULT_W = { file: 240, yesno: 168, date: 140, amount: 200, text: 220, quote: 260 };
  const colW = (c) => { const w = (S.T.view && S.T.view.widths) || {}; return w[c.id] || DEFAULT_W[c.type] || 220; };
  /** 冻结的文件列宽度：与 panel.css 的断点一致（插件宽 ≤900 时 190，窗口 ≤700 时 132） */
  function fileColW() {
    const v = (S.T.view && S.T.view.widths) || {};
    if (v.__file) return v.__file;
    const tr = $('.tr');
    if (window.innerWidth && window.innerWidth <= 700) return 132;
    if (tr && tr.clientWidth && tr.clientWidth <= 900) return 190;
    return DEFAULT_W.file;
  }
  const tableW = () => fileColW() + S.T.cols.reduce((n, c) => n + colW(c), 0);
  function setupGrid() {
    const wrap = $('.grid-wrap');
    grid = G.createGrid({
      wrap, rowHeight: ROW_H, overscan: 10,
      colSpan: () => S.T.cols.length + 1,
      renderColgroup(cg) {
        const widths = (S.T.view && S.T.view.widths) || {};
        cg.append(h('col', { class: 'w-file', style: widths.__file ? { width: widths.__file + 'px' } : null }));
        S.T.cols.forEach((c) => cg.append(h('col', { data: { col: c.id }, style: { width: colW(c) + 'px' } })));
        // 表宽写死成各列之和：table-layout: fixed 只有在表有确定宽度时才按列宽排，否则长答案会把列撑宽（film r1 #4）
        if (cg.parentNode) cg.parentNode.style.width = tableW() + 'px';
      },
      renderHead(thead) {
        const tr = h('tr');
        const sortIc = (id) => (S.ui.sort && S.ui.sort.col === id ? ic(S.ui.sort.dir === 'asc' ? 'arrUp' : 'arrDown', 'sm sort') : null);
        tr.append(h('th', { class: 'fcol', attrs: { scope: 'col' } }, h('div', { class: 'th-in' },
          h('button', { class: 'th-btn', data: { sort: '__file' } }, h('span', { text: t('panel.grid.file') }), sortIc('__file')))));
        const pending = staleCols();
        S.T.cols.forEach((c) => {
          const filt = S.ui.filters[c.id] && S.ui.filters[c.id].length;
          tr.append(h('th', { data: { col: c.id }, attrs: { scope: 'col' } }, h('div', { class: 'th-in' },
            h('button', { class: 'th-btn', data: { sort: c.id }, title: c.prompt }, h('span', { text: c.title }), sortIc(c.id)),
            pending.has(c.id) ? h('span', { class: 'th-stale', text: t('panel.cc.stale') }) : null,
            h('button', { class: 'th-menu' + (S.menu && S.menu.type === 'col' && S.menu.col === c.id ? ' on' : '') + (filt ? ' filtered' : ''), data: { colmenu: c.id }, attrs: { 'aria-label': t('panel.menu.colMenu', { c: c.title }), 'aria-haspopup': 'menu' } }, ic(filt ? 'filter' : 'dots', 'sm'))),
          h('span', { class: 'th-grip', data: { grip: c.id }, attrs: { 'aria-hidden': 'true' } })));
        });
        thead.appendChild(tr);
      },
      renderEmpty() {
        if (!M.activeRows(ctx()).length && !S.ui.search && !S.ui.chip) return h('div', { class: 'g-empty' }, h('b', { text: t('panel.grid.noRowsAll') }), h('button', { class: 'btn sm', data: { act: 'files' }, text: t('panel.btn.files') }));
        return h('div', { class: 'g-empty' }, h('b', { text: t('panel.grid.noRows') }), emptyWhy() ? h('p', { text: emptyWhy() }) : null,
          h('button', { class: 'btn sm', data: { act: 'clearFilters' }, text: t('panel.menu.clearFilter') }));
      },
      renderRow
    });
  }
  /** 筛选后一行都没有时说清为什么（film r1 #12） */
  function emptyWhy() {
    const ch = S.ui.chip;
    if (ch && ch.k === 'c' && ch.v === 'check') return t('panel.grid.noCheck');
    if (ch) return t('panel.grid.noChip', { c: ch.k === 'f' ? (ch.v === 'queued' ? t(M.isActiveRun(S.run) ? 'panel.fc.queued' : 'panel.fc.toread') : t('panel.fc.' + ch.v)) : (ch.k === 'r' ? t('panel.flag.' + ch.v) : t('panel.cc.' + ch.v)) });
    if (S.ui.search) return t('panel.grid.noSearch', { q: S.ui.search });
    return '';
  }
  function staleCols() {
    const out = new Set();
    const c = ctx();
    S.T.cols.forEach((col) => {
      if (M.isManualCol(col)) return;
      const h0 = M.promptHash(col, c.tableInstructions);
      for (const r of c.rows) {
        if (r.off) continue;
        const cell = c.cells.get(M.cellKey(r.fileId, col.id));
        if (cell && cell.basis !== 'not_read' && (cell.status === 'stale_prompt' || cell.status === 'stale_playbook' || (cell.promptHash && cell.promptHash !== h0)) && !M.cellInfo(r, col, c, t).locked) { out.add(col.id); break; }
      }
    });
    return out;
  }

  function assigneeFilterLabel() {
    const f = S.ui.assignee || 'all';
    if (f === 'all') return t('panel.assign.filterAll');
    if (f === 'mine') return t('panel.assign.filterMine');
    if (f === 'unassigned') return t('panel.assign.filterUnassigned');
    if (f.startsWith('user:')) {
      const uid = f.slice(5);
      const m = S.members.find((x) => String(x.userId) === uid);
      return m ? m.displayName : t('panel.assign.filterMember');
    }
    return t('panel.assign.filterAll');
  }

  function renderRow(row) {
    const c = ctx();
    const fs = M.fileState(row, c);
    const lab = M.fileLabel(row, c);
    const selRow = S.sel && S.sel.row === row.fileId;
    const tr = h('tr', { class: 'r' + (selRow ? ' sel-row' : '') });
    let meta;
    if (fs.cat === 'partial') {
      meta = h('div', { class: 'fmeta warn' }, t('panel.file.partial', { p: fs.pct }), fs.retryable ? ' · ' : null,
        fs.retryable ? h('button', { class: 'lnk', data: { rowact: 'reread', row: row.fileId }, text: t('panel.btn.reread') }) : null);
    } else if (fs.staleFile) {
      meta = h('div', { class: 'fmeta warn' }, t('panel.file.stale'), ' · ', h('button', { class: 'lnk', data: { rowact: 'reread', row: row.fileId }, text: t('panel.btn.reread') }));
    } else if (lab.groupCount > 1) {
      const members = lab.memberNames || [];
      const groupMetaText = (members.length > 1 && lab.name === members[0])
        ? '+ ' + members.slice(1).join(' · ')
        : members.join(' · ');
      meta = h('div', { class: 'fmeta', title: members.join('\n'), text: groupMetaText });
    } else meta = h('div', { class: 'fmeta', text: prettyFolder(lab.folder) });
    const badge = lab.groupCount > 1
      ? h('span', { class: 'ft grp', text: t('panel.grp.badge', { n: lab.groupCount }) })
      : h('span', { class: 'ft ' + fileCls(lab.ext), text: fileTag(lab.ext) });
    const nameTitle = lab.groupCount > 1 ? (lab.memberNames || []).join('\n') : lab.path;
    const fnameEl = h('div', { class: 'fname' }, badge, h('b', { title: nameTitle, text: lab.name }));
    const assign = S.collabOk ? S.assignments.get(String(row.fileId)) : null;
    const assignBtn = S.collabOk && (assign || S.canWrite)
      ? h('button', {
        class: 'assign-pill' + (assign ? '' : ' empty'),
        data: { assignrow: row.fileId },
        disabled: !S.canWrite,
        title: assign ? t('panel.assign.assignedTo', { who: assign.assigneeName }) : t('panel.assign.assignRow'),
        text: assign ? assign.assigneeName : t('panel.assign.short')
      })
      : null;
    const chk = S.collabOk && S.canWrite
      ? (() => { const cb = h('input', { class: 'row-chk', attrs: { type: 'checkbox', 'aria-label': lab.name }, data: { selrow: row.fileId } }); cb.checked = S.selRows.has(String(row.fileId)); return cb; })()
      : null;
    const metaBlock = assignBtn ? h('div', { class: 'fmeta-row' }, meta, assignBtn) : meta;
    tr.append(h('td', { class: 'fcol' },
      chk
        ? h('div', { class: 'fcol-row' }, chk, h('div', { class: 'fcol-main' }, fnameEl, metaBlock))
        : [fnameEl, metaBlock]));
    if (M.rowBad(fs)) {
      const err = fs.cat !== 'failed';
      let act = null;
      let hint = null;
      if (fs.cat === 'failed') act = h('button', { class: 'btn xs', data: { rowact: 'retry', row: row.fileId }, disabled: !S.ai.ready, text: t('panel.btn.retry') });
      // 扫描件：OCR 没开时重读什么也不会发生，只说原因和去哪里开（film r1 #5）；开了但识别失败的才给重读
      else if (M.ocrOff(fs)) {
        hint = h('span', { class: 'rm-hint', text: t('panel.file.ocrHint') });
        // 宿主能直接打开 OCR 设置时给一个按钮（film r2 #7）；老宿主只留这句话
        if (!S.noOpenSettings) act = h('button', { class: 'btn xs', data: { act: 'openOcr' }, text: t('panel.btn.ocrSettings') });
      }
      else if (fs.cls === 'no_text_layer') act = h('button', { class: 'btn xs', data: { rowact: 'retry', row: row.fileId }, disabled: !S.ai.ready, text: t('panel.btn.reread') });
      const hasManual = S.T.cols.some((col) => M.isManualCol(col));
      if (!hasManual) {
        const selBad = selRow ? ' sel' : '';
        tr.append(h('td', { class: 'rowmsg ' + (err ? 'err' : 'warn') + selBad, data: { cell: row.fileId + '|' + (S.T.cols[0] ? S.T.cols[0].id : '') }, attrs: { colspan: String(S.T.cols.length) } },
          h('div', { class: 'rm' }, h('span', { text: M.fileReason(fs, t) }), hint, act)));
        return tr;
      }
      let shownMainMsg = false;
      for (let i = 0; i < S.T.cols.length; ) {
        const col = S.T.cols[i];
        if (M.isManualCol(col)) {
          tr.append(renderCell(row, col, fs));
          i++;
          continue;
        }
        const start = i;
        while (i < S.T.cols.length && !M.isManualCol(S.T.cols[i])) i++;
        const span = i - start;
        const runSel = selRow && S.sel && S.T.cols.slice(start, i).some((x) => x.id === S.sel.col) ? ' sel' : '';
        const content = !shownMainMsg
          ? h('div', { class: 'rm' }, h('span', { text: M.fileReason(fs, t) }), hint, act)
          : h('div', { class: 'rm' }, h('span', { text: M.fileReason(fs, t) }));
        shownMainMsg = true;
        tr.append(h('td', { class: 'rowmsg ' + (err ? 'err' : 'warn') + runSel, data: { cell: row.fileId + '|' + S.T.cols[start].id }, attrs: { colspan: String(span) } }, content));
      }
      return tr;
    }
    S.T.cols.forEach((col) => tr.append(renderCell(row, col, fs)));
    return tr;
  }

  function renderCell(row, col, fs) {
    const c = ctx();
    const info = M.cellInfo(row, col, c, t, fs);
    const k = M.cellKey(row.fileId, col.id);
    const sel = S.sel && S.sel.row === row.fileId && S.sel.col === col.id;
    const dim = (S.ui.chip && S.ui.chip.k === 'c' && S.ui.chip.v !== info.cat) || (S.ui.chip && S.ui.chip.k === 'r' && S.ui.chip.v !== info.flag);
    let cls = '';
    let inner;
    if (info.kind === 'queued' && !info.old) { inner = [h('div', { class: 'v' }, h('span', { class: 't', text: '—' }))]; cls = 'c-queued'; }
    else if (info.kind === 'queued') { inner = cellBody(info.old, col, info); cls = 'c-stale'; }
    else if (info.kind === 'running') { inner = [h('span', { class: 'skel' }), h('span', { class: 'skel' })]; cls = 'c-running'; }
    else if (info.kind === 'manualEmpty') { inner = [h('div', { class: 'v' }, h('span', { class: 't', text: t('panel.manual.clickToEnter') }))]; cls = 'c-manual-empty'; }
    else if (info.kind === 'notRun') { inner = [h('div', { class: 'v' }, h('span', { class: 't', text: '—' }))]; cls = 'c-queued'; }
    else if (info.kind === 'depSkipped') {
      inner = [h('div', { class: 'v' }, h('span', { class: 't', text: t('panel.v.depSkipped') }))];
      if (info.detail) inner.push(h('div', { class: 'why', text: info.detail }));
      cls = 'c-skipped';
    }
    else if (info.kind === 'notReached') { inner = [h('div', { class: 'v' }, h('span', { class: 't', text: info.failed ? t('panel.v.notRead') : t('panel.v.notReached') }))]; cls = 'c-partial'; }
    else {
      inner = cellBody(info.d, col, info);
      if (info.cat === 'stale') cls = 'c-stale';
      else if (info.cat === 'check') cls = 'c-check';
      else if (info.cat === 'none') cls = 'c-none';
    }
    const flagCls = info.flag ? 'f-' + info.flag : '';
    const filled = S.justFilled.get(k);
    const age = filled ? performance.now() - filled : 1e9;
    const box = h('div', { class: age < 140 ? 'fill-in' : '', style: age < 140 ? { 'animation-delay': '-' + Math.round(age) + 'ms' } : null }, inner);
    const cm = S.collabOk ? S.commentCounts.get(k) : null;
    const hasCm = !!(cm && cm.total > 0);
    const metaIcons = hasCm
      ? h('span', { class: 'cell-meta', attrs: { 'aria-hidden': 'true' } },
        h('span', { class: 'cm-badge', title: t('panel.comments.countTip', { n: cm.total }) }, ic('comment', 'sm'), String(cm.open || cm.total)))
      : null;
    const vCls = CV ? CV.verifyClass(info) : '';
    return h('td', { class: [cls, flagCls, vCls, hasCm ? 'has-cm' : '', dim ? 'c-dim' : '', sel ? 'sel' : ''].filter(Boolean).join(' '), data: { cell: row.fileId + '|' + col.id, verify: vCls ? vCls.slice(3) : undefined } },
      h('button', { class: 'cell', data: { cell: row.fileId + '|' + col.id }, attrs: { tabindex: '-1', 'aria-label': col.title } }, box, metaIcons));
  }
  function cellBody(d, col, info) {
    const expLock = M.isExplicitLocked(info.rv);
    const mk = expLock
      ? ic('lock', 'mk lk')
      : (info.locked ? ic(info.rv.state === 'confirmed' ? 'check' : 'pen', 'mk ' + (info.rv.state === 'confirmed' ? 'ok' : 'ed')) : null);
    const fdot = info.flag ? h('i', { class: 'fdot ' + info.flag, title: info.flagReason || t('panel.flag.' + info.flag) }) : null;
    const out = [];
    if (info.cat === 'stale') {
      out.push(h('div', { class: 'v' }, fdot, h('span', { class: 't num', text: d.text }), h('span', { class: 'tag mute', text: t('panel.cc.stale') })));
    } else if (!d.edited && (d.mismatch || (col.type === 'yesno' && d.short === 'check'))) {
      out.push(h('div', { class: 'v' }, fdot, mk, h('span', { class: 'tag warn', text: d.mismatch ? t('panel.tag.mismatch') : t('panel.cc.check'), title: d.check || null })));
    } else {
      const tag = !d.edited && info.cat === 'check'
        ? h('span', { class: 'tag warn', text: t('panel.cc.check'), title: d.check || null })
        : (d.batchEdited ? h('span', { class: 'tag mute', text: t('panel.tag.reclassified') }) : null);
      out.push(h('div', { class: 'v' }, fdot, mk, h('span', { class: 't num', text: d.text }), tag));
    }
    if (d.why) out.push(h('div', { class: 'why', text: d.why }));
    return out;
  }

  // ---------------------------------------------------------------- 右侧栏
  function renderSide() {
    const slot = $('.side-slot'); if (!slot) return;
    const keepScroll = slot.querySelector('.side-body');
    const top = keepScroll ? keepScroll.scrollTop : 0;
    const sameView = renderSide.last === sideKey();
    const restore = keepFocus(slot);
    // 修改框打开时重画右侧栏（轮询、原文上下文取回）不换掉修改框：输入框的大小、焦点和光标都不动，
    // 「保存」不会在按下和松开之间跳走（film r2 #12）
    const keptEdit = sameView && S.editing && S.panel === 'cell' ? slot.querySelector('.edit-box') : null;
    slot.textContent = '';
    if (!S.panel) {
      renderSide.last = null;
      if (S.viewMode === 'column' && CV) CV.render(cvApi);
      return;
    }
    let parts;
    if (S.panel === 'cell') parts = sideCell();
    else if (S.panel === 'ask') parts = sideAsk();
    else if (S.panel === 'ddReport') parts = sideDdReport();
    else if (S.panel === 'questions') parts = sideQuestions();
    else if (S.panel === 'drl') parts = sideDrl();
    else if (S.panel === 'guided') parts = AUTH.renderGuidedSide(S, authoringHelpers());
    else if (S.panel === 'templates') parts = AUTH.renderTemplatesSide(S, authoringHelpers());
    else if (S.panel === 'files') parts = sideFiles();
    else if (S.panel === 'add') parts = sideAdd();
    else if (S.panel === 'share') parts = sideShare();
    if (!parts) { S.panel = null; return; }
    const wideCls = (S.panel === 'ask' && S.askWide) ? ' side-wide' : '';
    const side = h('aside', { class: 'side' + (sameView ? ' still' : '') + wideCls, style: { '--side-w': S.panelW + 'px' }, attrs: { 'aria-label': parts.label || '' } },
      h('div', { class: 'side-grip', data: { sidegrip: '1' } }),
      h('div', { class: 'side-head' }, parts.head),
      parts.tabs || null,
      h('div', { class: 'side-body' }, parts.body),
      parts.foot && parts.foot.length ? h('div', { class: 'side-foot' + (parts.footCls ? ' ' + parts.footCls : '') }, parts.foot) : null);
    if (keptEdit) { const fresh = side.querySelector('.edit-box'); if (fresh) fresh.replaceWith(keptEdit); }
    slot.appendChild(side);
    renderSide.last = sideKey();
    // 按键提示放不下时（长语种、窄栏）先收起提示，不让按钮换行或被截断
    const foot = side.querySelector('.side-foot');
    if (foot && (foot.scrollWidth > foot.clientWidth + 1 || [...foot.querySelectorAll('.bl')].some((b) => b.scrollWidth > b.clientWidth + 1))) foot.classList.add('compact');
    if (sameView) side.querySelector('.side-body').scrollTop = top;
    restore();
    if (S.focusAfter) { const el = side.querySelector(S.focusAfter); S.focusAfter = null; if (el) { el.focus(); if (el.select && el.tagName === 'INPUT') el.select(); } }
    if (S.viewMode === 'column' && CV) CV.render(cvApi);
  }
  const sideKey = () => S.panel + '|' + (S.panel === 'cell' && S.sel ? S.sel.row + '|' + S.sel.col : '');
  const bl = (text) => h('span', { class: 'bl', text });
  const closeBtn = () => h('button', { class: 'icon-btn', data: { act: 'closeSide' }, title: t('panel.side.close'), attrs: { 'aria-label': t('panel.side.close') } }, ic('x'));

  function sideCell() {
    const cc = curCell(); if (!cc) return null;
    const { r, c, info } = cc;
    const lab = M.fileLabel(r, ctx());
    const idx = S.rows.findIndex((x) => x.fileId === r.fileId);
    const subText = lab.groupCount > 1 ? lab.name + ' · ' + t('panel.grp.badge', { n: lab.groupCount }) : lab.name;
    const subTitle = lab.groupCount > 1 ? (lab.memberNames || []).join('\n') : lab.path;
    const head = [h('div', { class: 'tt' }, h('h3', { text: c.title }), h('p', { title: subTitle, text: subText })),
      h('button', { class: 'icon-btn', data: { act: 'prevRow' }, title: t('panel.side.prev'), attrs: { 'aria-label': t('panel.side.prev') }, disabled: idx <= 0 }, ic('up')),
      h('button', { class: 'icon-btn', data: { act: 'nextRow' }, title: t('panel.side.next'), attrs: { 'aria-label': t('panel.side.next') }, disabled: idx < 0 || idx >= S.rows.length - 1 }, ic('down')),
      closeBtn()];
    const body = []; const foot = [];
    const pbBar = () => {
      if (!c.playbookFileId) return null;
      const pf = S.files.get(String(c.playbookFileId));
      const pname = (pf && pf.name) || c.playbookFileName || String(c.playbookFileId);
      const coverage = info.cell && info.cell.looked && info.cell.looked.playbook;
      return h('div', { class: 'pb-bar' },
        h('span', { text: t('panel.pb.attached', { f: pname }) }),
        coverage && coverage.charsRead < coverage.charsTotal
          ? h('span', { text: t('panel.file.partial', { p: M.pctOf(coverage.charsRead, coverage.charsTotal) }) }) : null,
        h('button', { class: 'lnk', data: { act: 'openPlaybook', fid: String(c.playbookFileId) }, text: t('panel.pb.open') }));
    };
    const k = M.cellKey(r.fileId, c.id);
    const cmCnt = S.collabOk ? (S.commentCounts.get(k) || { open: 0, total: 0 }) : { open: 0, total: 0 };
    const tabs = S.collabOk ? h('div', { class: 'side-tabs', attrs: { role: 'tablist' } },
      h('button', { class: 'side-tab' + (S.cellTab === 'details' ? ' on' : ''), data: { celltab: 'details' }, attrs: { role: 'tab', 'aria-selected': String(S.cellTab === 'details') }, text: t('panel.tab.details') }),
      h('button', { class: 'side-tab' + (S.cellTab === 'comments' ? ' on' : ''), data: { celltab: 'comments' }, attrs: { role: 'tab', 'aria-selected': String(S.cellTab === 'comments') } },
        ic('comment', 'sm'), h('span', { text: t('panel.tab.comments') }), cmCnt.total ? h('span', { class: 'cnt', text: String(cmCnt.total) }) : null),
      h('button', { class: 'side-tab' + (S.cellTab === 'audit' ? ' on' : ''), data: { celltab: 'audit' }, attrs: { role: 'tab', 'aria-selected': String(S.cellTab === 'audit') } },
        ic('history', 'sm'), h('span', { text: t('panel.tab.audit') }))) : null;

    if (S.collabOk && S.cellTab === 'comments') {
      return sideCellComments(head, tabs, r, c, k);
    }
    if (S.collabOk && S.cellTab === 'audit') {
      return sideCellAudit(head, tabs, r, c, k);
    }
    if (M.isManualCol(c)) {
      const expLocked = M.isExplicitLocked(info.rv);
      const lockBtn = (S.collabOk && S.canWrite)
        ? h('button', { class: 'btn xs lock-push' + (expLocked ? ' on' : ''), data: { act: 'toggleLock' } }, ic(expLocked ? 'unlock' : 'lock', 'sm'), t(expLocked ? 'panel.lock.unlock' : 'panel.lock.lock'))
        : null;
      if (expLocked) body.push(h('div', { class: 'lock-bar' }, ic('lock', 'sm'), h('span', { text: t('panel.lock.lockedHint') })));
      body.push(h('div', { class: 'flag-row' },
        M.FLAGS.map((fk) => h('button', { class: 'flag-btn ' + fk + (info.flag === fk ? ' on' : ''), data: { setflag: fk }, attrs: { 'aria-pressed': String(info.flag === fk) } },
          h('i', { class: 'fdot ' + fk }), t('panel.flag.' + fk))),
        info.flag ? h('button', { class: 'btn xs ghost', data: { setflag: 'none' }, text: t('panel.flag.clear') }) : null,
        lockBtn));
      body.push(AUTH.renderManualCellBody(cc, draft, { h, t, M }));
      return { head, tabs, body, foot, label: c.title };
    }
    if (info.kind === 'rowmsg') {
      const fs = info.fs;
      body.push(h('div', { class: 'row-msg-side' + (fs.cat === 'failed' ? '' : ' err'), text: M.fileReason(fs, t) }));
      const busy = M.isActiveRun(S.run);
      if (fs.cat === 'failed') foot.push(h('button', { class: 'btn sm primary', data: { rowact: 'retry', row: r.fileId }, disabled: !S.ai.ready || busy }, ic('redo', 'sm'), t('panel.btn.retry')));
      else if (M.ocrOff(fs)) {
        // 用户去设置里开了 OCR 之后才有用：按钮写明前提，结果用提示条告诉他（film r1 #5）
        body.push(h('p', { class: 'row-msg-hint', text: t('panel.file.ocrHint') }));
        if (!S.noOpenSettings) foot.push(h('button', { class: 'btn sm primary', data: { act: 'openOcr' } }, t('panel.btn.ocrSettings')));
        foot.push(h('button', { class: 'btn sm', data: { rowact: 'retry', row: r.fileId }, disabled: !S.ai.ready || busy }, ic('redo', 'sm'), t('panel.btn.rereadOcr')));
      } else if (fs.cls === 'no_text_layer') foot.push(h('button', { class: 'btn sm', data: { rowact: 'retry', row: r.fileId }, disabled: !S.ai.ready || busy }, ic('redo', 'sm'), t('panel.btn.reread')));
    } else if (info.kind === 'running' || (info.kind === 'queued' && !info.old)) {
      body.push(h('span', { class: 'skel' }), h('span', { class: 'skel' }));
    } else if (info.kind === 'depSkipped') {
      body.push(h('div', { class: 'ans' }, h('span', { class: 'big none', text: t('panel.v.depSkipped') })));
      if (info.detail) body.push(h('div', { class: 'ans-why', text: info.detail }));
      const pb = pbBar(); if (pb) body.push(pb);
      body.push(h('div', { class: 'ans-q', text: t('panel.side.question', { q: c.prompt }) }));
      if (info.depColId) foot.push(h('button', { class: 'btn sm', data: { act: 'jumpDep', row: r.fileId, col: info.depColId }, text: t('panel.dep.jump') }));
    } else if (info.kind === 'notRun') {
      body.push(h('div', { class: 'ans' }, h('span', { class: 'big none', text: '—' })), h('div', { class: 'ans-why', text: t('panel.side.notRun') }));
      const pb = pbBar(); if (pb) body.push(pb);
      body.push(h('div', { class: 'ans-q', text: t('panel.side.question', { q: c.prompt }) }));
      foot.push(h('button', { class: 'btn sm primary', data: { act: 'rerunCell' }, disabled: !S.ai.ready || M.isActiveRun(S.run) }, ic('play', 'sm'), t('panel.btn.runCell')));
    } else if (info.kind === 'notReached') {
      const pct = info.fs.pct != null ? info.fs.pct : (info.cell && info.cell.looked && M.parseChars(info.cell.looked.chars) ? M.pctOf(M.parseChars(info.cell.looked.chars).read, M.parseChars(info.cell.looked.chars).total) : 0);
      body.push(h('div', { class: 'ans' }, h('span', { class: 'big warn', text: info.failed ? t('panel.v.notRead') : t('panel.v.notReached') })));
      body.push(h('div', { class: 'ans-why', text: info.failed ? t('panel.side.notReadWhy') : t('panel.side.partial', { p: pct }) }));
      const pb = pbBar(); if (pb) body.push(pb);
      body.push(h('div', { class: 'ans-q', text: t('panel.side.question', { q: c.prompt }) }));
      if (info.failed || info.fs.retryable) foot.push(h('button', { class: 'btn sm primary', data: { rowact: 'reread', row: r.fileId }, disabled: !S.ai.ready || M.isActiveRun(S.run) }, ic('redo', 'sm'), t(info.failed ? 'panel.btn.retry' : 'panel.btn.reread')));
    } else {
      const d = info.kind === 'queued' ? info.old : info.d;
      const cell = info.cell;
      const tag = info.cat === 'stale' ? h('span', { class: 'tag mute', text: t('panel.tag.stale') })
        : info.cat === 'confirmed' ? h('span', { class: 'tag ok', text: t('panel.cc.confirmed') })
          : info.cat === 'edited' ? h('span', { class: 'tag ed', text: t('panel.cc.edited') })
            : info.cat === 'check' && !(c.type === 'yesno' && d.short === 'check' && !d.mismatch) ? h('span', { class: 'tag warn', text: d.mismatch ? t('panel.tag.mismatch') : t('panel.cc.check') }) : null;
      const big = d.mismatch && !d.edited ? d.why : (c.type === 'yesno' && d.short === 'check' && !d.edited ? t('panel.cc.check') : d.text);
      const expLocked = M.isExplicitLocked(info.rv);
      body.push(h('div', { class: 'ans' }, h('span', { class: 'big' + (d.silent && !d.edited ? ' none' : ''), text: big || '—' }), tag,
        expLocked ? h('span', { class: 'tag mute' }, ic('lock', 'sm'), ' ', t('panel.lock.locked')) : null));
      if (expLocked) body.push(h('div', { class: 'lock-bar' }, ic('lock', 'sm'), h('span', { text: t('panel.lock.lockedHint') })));
      if (info.reconfirm) body.push(h('div', { class: 'ans-edit-was', text: t('panel.side.reconfirm') }));
      const why = d.mismatch && !d.edited ? '' : d.why;
      if (why) body.push(h('div', { class: 'ans-why', text: why }));
      if (info.cat === 'check' && d.check) body.push(h('div', { class: 'ans-why ans-check', text: d.check }));
      if (d.edited && cell) body.push(h('div', { class: 'ans-edit-was', text: t('panel.side.aiWas', { v: M.display(cell, c, null, t).text || '—' }) }));
      if (d.batchEdited && cell) body.push(h('div', { class: 'ans-edit-was', text: t('panel.side.aiWas', { v: M.display(cell, c, null, t).text || '—' }) }));
      // 统一风险旗标与锁定控制行（避免重复的旗标+风险下拉控件）
      const lockBtn = (S.collabOk && S.canWrite && !S.editing)
        ? h('button', { class: 'btn xs lock-push' + (expLocked ? ' on' : ''), data: { act: 'toggleLock' } }, ic(expLocked ? 'unlock' : 'lock', 'sm'), t(expLocked ? 'panel.lock.unlock' : 'panel.lock.lock'))
        : null;
      body.push(h('div', { class: 'flag-row' },
        M.FLAGS.map((fk) => h('button', { class: 'flag-btn ' + fk + (info.flag === fk ? ' on' : ''), data: { setflag: fk }, attrs: { 'aria-pressed': String(info.flag === fk) } },
          h('i', { class: 'fdot ' + fk }), t('panel.flag.' + fk))),
        info.flag ? h('button', { class: 'btn xs ghost', data: { setflag: 'none' }, text: t('panel.flag.clear') }) : null,
        lockBtn));
      if (info.flagReason) body.push(h('div', { class: 'flag-note', text: info.flagReason }));
      if (S.editing && !expLocked) body.push(editBox(cc));
      const quotes = (cell && cell.quotes) || [];
      const old = M.oldQuotes(cell);
      const n = quotes.length + old.length;
      body.push(h('div', { class: 'src-h', text: n > 1 ? t('panel.side.srcN', { n }) : t('panel.side.src') }));
      if (!n) body.push(h('p', { class: 'src-none', text: cell && cell.basis === 'silent' ? t('panel.side.noSrc') : (cell ? t('panel.side.noQuote') : t('panel.side.legacy')) }));
      quotes.forEach((q) => body.push(sourceBlock(r, q, false)));
      old.forEach((q) => body.push(sourceBlock(r, q, true)));
      if (cell && cell.basis === 'silent' && cell.looked && cell.looked.related) body.push(sourceBlock(r, cell.looked.related, false, true));
      const pb = pbBar(); if (pb) body.push(pb);
      body.push(h('div', { class: 'ans-q', text: t('panel.side.question', { q: c.prompt }) }));
      if (!S.editing && info.kind === 'answer') {
        const busy = M.isActiveRun(S.run);
        if (expLocked) {
          foot.push(h('button', { class: 'btn sm', data: { act: 'toggleLock' } }, ic('unlock', 'sm'), bl(t('panel.lock.unlock'))));
        } else {
          if (cell && info.rv && info.rv.state === 'confirmed') foot.push(h('button', { class: 'btn sm', data: { act: 'unconfirm' } }, bl(t('panel.btn.unconfirm'))));
          else if (cell && !(info.rv && info.rv.state === 'edited')) foot.push(h('button', { class: 'btn sm primary', data: { act: 'confirm' } }, ic('check', 'sm'), bl(t('panel.btn.confirm')), h('kbd', { text: 'Enter' })));
          foot.push(h('button', { class: 'btn sm', data: { act: 'edit' } }, bl(t('panel.btn.edit')), h('kbd', { text: 'E' })));
          if (info.rv && (info.rv.state === 'edited' || info.batchEdited) && cell) foot.push(h('button', { class: 'btn sm ghost', data: { act: 'restore' } }, bl(t('panel.btn.restore'))));
          if (!info.locked) foot.push(h('button', { class: 'btn sm ghost', data: { act: 'rerunCell' }, title: 'R', disabled: !S.ai.ready || busy }, ic('redo', 'sm'), bl(t('panel.btn.rerunCell'))));
        }
        foot.push(h('span', { class: 'grow' }), h('button', { class: 'icon-btn', data: { act: 'cellMore' }, title: t('panel.side.more'), attrs: { 'aria-label': t('panel.side.more'), 'aria-haspopup': 'menu' } }, ic('dots')));
      }
    }
    return { head, tabs, body, foot, label: c.title };
  }

  function sideCellComments(head, tabs, r, c, k) {
    const entry = S.cellComments.get(k);
    const body = [];
    if (!entry || entry.loading) {
      body.push(h('span', { class: 'skel' }), h('span', { class: 'skel' }));
    } else if (!entry.list.length) {
      body.push(h('p', { class: 'src-none', text: t('panel.comments.empty') }));
    } else {
      const roots = entry.list.filter((x) => !x.parentId);
      const repliesByRoot = new Map();
      entry.list.forEach((x) => {
        if (!x.parentId) return;
        if (!repliesByRoot.has(x.parentId)) repliesByRoot.set(x.parentId, []);
        repliesByRoot.get(x.parentId).push(x);
      });
      const list = h('div', { class: 'cm-list' });
      roots.forEach((cm) => {
        const item = h('div', { class: 'cm-item' + (cm.resolved ? ' resolved' : '') },
          h('div', { class: 'cm-head' },
            h('b', { text: cm.authorName || '' }),
            cm.resolved ? h('span', { class: 'tag ok', text: t('panel.comments.resolved') }) : null,
            h('span', { class: 'cm-time', text: when(cm.createdAt) })),
          h('div', { class: 'cm-body', text: cm.body }),
          h('div', { class: 'cm-acts' },
            h('button', { class: 'lnk', data: { cmreply: cm.id }, text: t('panel.comments.reply') }),
            h('button', { class: 'lnk', data: { cmresolve: cm.id, next: cm.resolved ? '0' : '1' }, text: t(cm.resolved ? 'panel.comments.reopen' : 'panel.comments.resolve') })));
        list.appendChild(item);
        (repliesByRoot.get(cm.id) || []).forEach((rep) => {
          list.appendChild(h('div', { class: 'cm-item reply' + (cm.resolved ? ' resolved' : '') },
            h('div', { class: 'cm-head' }, h('b', { text: rep.authorName || '' }), h('span', { class: 'cm-time', text: when(rep.createdAt) })),
            h('div', { class: 'cm-body', text: rep.body })));
        });
      });
      body.push(list);
    }
    const ta = h('textarea', { class: 'inp', attrs: { id: 'cm-body', rows: '2', maxlength: '4000', placeholder: t('panel.comments.placeholder'), 'aria-label': t('panel.comments.placeholder') } });
    ta.value = draft('cm-body', '');
    const replyTarget = S.replyTo && entry ? entry.list.find((x) => x.id === S.replyTo) : null;
    const composer = h('div', { class: 'cm-compose' },
      replyTarget ? h('div', { class: 'cm-reply-bar' },
        h('span', { text: t('panel.comments.replyingTo', { who: replyTarget.authorName || '' }) }),
        h('button', { class: 'lnk', data: { act: 'cancelReply' }, text: t('panel.btn.cancel') })) : null,
      ta,
      h('select', { class: 'inp', data: { mention: '1' }, attrs: { 'aria-label': t('panel.notify.mention') } },
        h('option', { value: '', text: t('panel.notify.mention') }),
        S.members.filter(m => m.userId !== S.currentUserId).map(m => h('option', { value: String(m.userId), text: m.displayName }))),
      h('div', { class: 'cm-compose-row' }, h('button', { class: 'btn sm primary', data: { act: 'postComment' }, text: t('panel.comments.post') })));
    return { head, tabs, body, foot: [composer], footCls: 'stack', label: c.title };
  }

  function sideCellAudit(head, tabs, r, c, k) {
    const entry = S.cellAudit.get(k);
    const body = [];
    if (!entry || entry.loading) {
      body.push(h('span', { class: 'skel' }), h('span', { class: 'skel' }));
    } else if (!entry.list.length) {
      body.push(h('p', { class: 'src-none', text: t('panel.audit.empty') }));
    } else {
      const list = h('div', { class: 'au-list' });
      const formatAuditVal = (evType, v) => {
        if (v == null || v === '') return '';
        const s = String(v).trim();
        if (evType === 'RISK_FLAG_CHANGED') {
          if (s === 'red' || s === 'high') return t('panel.flag.red');
          if (s === 'amber' || s === 'medium') return t('panel.flag.amber');
          if (s === 'green' || s === 'low') return t('panel.flag.green');
          if (s === 'none') return t('panel.risk.none');
        }
        return s;
      };
      entry.list.forEach((ev) => {
        const isAi = ev.actorType === 'AI';
        const hideLockTokens = (ev.eventType === 'CELL_LOCKED' || ev.eventType === 'CELL_UNLOCKED')
          && (ev.oldValue === 'locked' || ev.oldValue === 'unlocked')
          && (ev.newValue === 'locked' || ev.newValue === 'unlocked');
        const oldTxt = hideLockTokens ? '' : formatAuditVal(ev.eventType, ev.oldValue);
        const newTxt = hideLockTokens ? '' : formatAuditVal(ev.eventType, ev.newValue);
        const diff = (oldTxt || newTxt)
          ? h('div', { class: 'au-diff' },
            oldTxt ? h('span', { class: 'au-old', text: oldTxt }) : null,
            oldTxt && newTxt ? h('span', { text: ' → ' }) : null,
            newTxt ? h('span', { class: 'au-new', text: newTxt }) : null)
          : null;
        list.appendChild(h('div', { class: 'au-item' },
          h('span', { class: 'au-dot' + (isAi ? ' ai' : '') }),
          h('div', { class: 'au-head' },
            h('b', { text: t('panel.audit.ev.' + ev.eventType) }),
            h('span', { class: 'au-actor', text: ev.modelName || ev.actorName || '' }),
            h('span', { class: 'au-time', text: when(ev.createdAt) })),
          diff));
      });
      body.push(list);
    }
    return { head, tabs, body, foot: [], label: c.title };
  }

  function sideShare() {
    if (!S.T || !S.collabOk || !S.canShare) return null;
    if (!S.shareDraft) S.shareDraft = defaultShareDraft();
    const d = S.shareDraft;
    const head = [h('div', { class: 'tt' }, h('h3', { text: t('panel.share.title') }), h('p', { text: S.T.name })), closeBtn()];
    const body = [];

    if (S.lastCreatedShare) {
      const url = S.lastCreatedShare.shareUrl || S.lastCreatedShare.sharePath || '';
      const urlInput = h('input', { class: 'inp sh-url ltr', attrs: { id: 'sh-created-url', type: 'text', readonly: '', 'aria-label': t('panel.share.createdReady') } });
      urlInput.value = url;
      body.push(h('div', { class: 'sh-sec' },
        h('div', { class: 'sh-created' },
          h('div', { class: 'lbl', text: t('panel.share.createdReady') }),
          urlInput,
          h('div', { class: 'sh-note', text: t('panel.share.oneTimeHint') }),
          h('div', { class: 'sh-row' },
            h('button', { class: 'btn xs primary', data: { act: 'copyShareUrl' } }, ic('copy', 'sm'), t('panel.share.copyLink')),
            h('button', { class: 'btn xs', data: { act: 'dismissCreatedShare' }, text: t('panel.side.close') })))));
    }

    const colBoxes = h('div', { class: 'sh-cols' }, S.T.cols.map((col) => {
      const cb = h('input', { attrs: { type: 'checkbox' }, data: { shcol: col.id } });
      cb.checked = d.cols.has(col.id);
      return h('label', { class: 'sh-chk' }, cb, h('span', { text: col.title }));
    }));
    const expSel = h('select', { class: 'sel', attrs: { id: 'sh-exp', 'aria-label': t('panel.share.expiry') }, data: { shexp: '1' } },
      [7, 14, 30, 90].map((days) => {
        const opt = h('option', { attrs: { value: String(days) }, text: t('panel.share.days', { d: days }) });
        if (Number(d.expiresInDays) === days) opt.selected = true;
        return opt;
      }));
    const qCb = h('input', { attrs: { type: 'checkbox' }, data: { shopt: 'includeQuotes' } }); qCb.checked = !!d.includeQuotes;
    const exCb = h('input', { attrs: { type: 'checkbox' }, data: { shopt: 'allowExport' } }); exCb.checked = !!d.allowExport;

    body.push(h('div', { class: 'sh-sec' },
      h('div', { class: 'lbl', text: t('panel.share.newTitle') }),
      h('input', { class: 'inp', attrs: { id: 'sh-title', maxlength: '200', placeholder: t('panel.share.titlePlaceholder'), 'aria-label': t('panel.share.titlePlaceholder') }, value: draft('sh-title', d.title) }),
      h('div', { class: 'lbl', text: t('panel.share.columns') }),
      colBoxes,
      h('div', { class: 'lbl', text: t('panel.share.mode') }),
      h('div', { class: 'seg', attrs: { role: 'radiogroup' } },
        ['SNAPSHOT', 'LIVE_APPROVED_ONLY'].map((mode) => h('button', {
          class: d.viewMode === mode ? 'on' : '',
          data: { shmode: mode },
          attrs: { role: 'radio', 'aria-checked': String(d.viewMode === mode) },
          text: t(mode === 'SNAPSHOT' ? 'panel.share.modeSnapshot' : 'panel.share.modeApproved')
        }))),
      h('div', { class: 'sh-row' }, h('span', { class: 'lbl', text: t('panel.share.expiry') }), expSel),
      h('input', { class: 'inp', attrs: { id: 'sh-pass', type: 'password', autocomplete: 'new-password', maxlength: '64', placeholder: t('panel.share.passcodePlaceholder'), 'aria-label': t('panel.share.passcodePlaceholder') }, value: draft('sh-pass', '') }),
      h('label', { class: 'sh-chk' }, qCb, h('span', { text: t('panel.share.includeQuotes') })),
      h('label', { class: 'sh-chk' }, exCb, h('span', { text: t('panel.share.allowExport') })),
      h('div', { class: 'sh-note', text: t('panel.share.securityNote') }),
      h('button', { class: 'btn sm primary', data: { act: 'createShare' }, text: t('panel.share.createBtn') })));

    const listSec = h('div', { class: 'sh-sec' }, h('div', { class: 'lbl', text: t('panel.share.listTitle') }));
    if (S.sharesLoading) {
      listSec.appendChild(h('span', { class: 'skel' }));
    } else if (!S.shares.length) {
      listSec.appendChild(h('p', { class: 'src-none', text: t('panel.share.empty') }));
    } else {
      S.shares.forEach((sh) => {
        const stCls = sh.status === 'ACTIVE' ? 'ok' : (sh.status === 'REVOKED' ? 'risk-high' : 'mute');
        const stKey = sh.status === 'ACTIVE' ? 'panel.share.stActive' : (sh.status === 'REVOKED' ? 'panel.share.stRevoked' : 'panel.share.stExpired');
        listSec.appendChild(h('div', { class: 'sh-item' },
          h('div', { class: 'sh-item-h' }, h('b', { text: sh.title }), h('span', { class: 'tag ' + stCls, text: t(stKey) })),
          h('div', { class: 'sh-item-meta' },
            h('span', { text: t(sh.viewMode === 'LIVE_APPROVED_ONLY' ? 'panel.share.modeApproved' : 'panel.share.modeSnapshot') }),
            h('span', { text: '· ' + t('panel.share.visits', { n: sh.accessCount || 0 }) }),
            sh.hasPasscode ? h('span', { text: '· ' + t('panel.share.hasPasscode') }) : null,
            sh.expiresAt ? h('span', { text: '· ' + t('panel.share.view.expires', { d: when(sh.expiresAt) }) }) : null),
          sh.status === 'ACTIVE'
            ? h('div', { class: 'sh-item-acts' }, h('button', { class: 'btn xs ghost danger', data: { revokeshare: sh.id }, text: t('panel.share.revoke') }))
            : null));
      });
    }
    body.push(listSec);
    return { head, body, foot: [], label: t('panel.share.title') };
  }

  function passageKey(fileId, q) { const loc = q.locator || {}; return fileId + '|' + (loc.quote || q.text) + '|' + (loc.occurrence || 1); }
  function sourceBlock(row, q, struck, related) {
    const loc = q.locator || {};
    const targetFid = String(loc.fileId || q.fileId || row.fileId);
    const key = passageKey(targetFid, q);
    let p = S.passages.get(key);
    if (!p) { p = { state: 'loading' }; S.passages.set(key, p); fetchPassage(targetFid, q, key); }
    const targetFile = S.files.get(targetFid);
    const memberName = M.isGroupRow(row) ? (q.fileName || loc.fileName || (targetFile && targetFile.name) || '') : '';
    const label = struck ? t('panel.src.old') : related ? t('panel.src.related') : '';
    const where = p.state === 'ok' ? M.clauseLabel(p.data) : (loc.page ? { page: loc.page } : '');
    const whereText = loc.cellAddress ? [loc.cellAddress, loc.formula].filter(Boolean).join(' · ') : M.whereText(where, t);
    const whereFull = [memberName, whereText].filter(Boolean).join(' · ');
    const para = h('p', { class: 'passage' });
    // PDF 文字层的硬换行接上再按句子截，引文后面至少接到句末（film r2 #16）
    const targetPath = (targetFile && targetFile.path) || (targetFid === row.fileId ? M.fileLabel(row, ctx()).path : '');
    const pdf = loc.type === 'pdf' || M.extOf(targetPath) === 'pdf';
    if (p.state === 'ok') {
      const c = M.passageParts(p.data, pdf);
      if (c.before) para.append((c.cutBefore ? '…' : '') + c.before);
      para.append(h('mark', { text: c.match }));
      if (c.after) para.append(c.after + (c.cutAfter ? '…' : ''));
    } else para.append(h('mark', { text: pdf ? M.joinBreaks(q.text || loc.quote || '') : q.text || loc.quote || '' }));
    return h('div', { class: 'src' + (struck ? ' old' : '') },
      label ? h('div', { class: 'src-label', text: label }) : null,
      h('div', { class: 'src-where' }, whereFull ? h('b', { class: 'ltr', text: whereFull }) : null,
        h('button', { class: 'open', data: { open: key }, text: t('panel.side.open') })),
      para);
  }
  async function fetchPassage(fileId, q, key) {
    const loc = q.locator || {};
    try {
      const params = { tableId: S.T.id, fileId, quote: loc.quote || q.text, before: PASSAGE_BEFORE, after: 200 };
      if (loc.occurrence) params.occurrence = loc.occurrence;
      passageTimes.push(Date.now());
      const data = await B.passage(params);
      S.passages.set(key, { state: 'ok', data, q });
    } catch (e) {
      // 只有“引文不存在”是定论；额度、网络错误这次先不显示，导出时会再取
      S.passages.set(key, { state: 'err', q, retry: !(e && e.code === 'not_found') });
    }
    if (S.panel === 'cell') renderSide();
    else if (S.viewMode === 'column' && CV) CV.render(cvApi);
  }
  function editBox(cc) {
    const { c, info } = cc;
    const cur = info.rv && info.rv.state === 'edited' ? info.rv : null;
    const btns = h('div', { class: 'edit-acts' },
      h('button', { class: 'btn sm primary', data: { act: 'saveEdit' } }, t('panel.btn.save'), ' ', h('kbd', { text: '⌘↵' })),
      h('button', { class: 'btn sm', data: { act: 'cancelEdit' } }, t('panel.btn.cancel'), ' ', h('kbd', { text: 'Esc' })));
    const note = h('textarea', { class: 'inp', attrs: { id: 'ed-note', placeholder: t('panel.side.note'), maxlength: '2000', 'aria-label': t('panel.side.note') } });
    note.value = draft('ed-note', cur ? cur.note || '' : '');
    if (c.type === 'yesno') {
      const s = S.draftShort || (cur && cur.short) || defaultShort(cc);
      return h('div', { class: 'edit-box' },
        h('div', { class: 'seg', attrs: { role: 'radiogroup' } }, ['yes', 'no', 'none'].map((k) =>
          h('button', { class: s === k ? 'on' : '', data: { short: k }, attrs: { role: 'radio', 'aria-checked': String(s === k) }, text: t('panel.v.' + k) }))),
        note, btns);
    }
    let v = cur ? cur.value : (info.d && !info.d.silent && !info.d.mismatch ? info.d.text : '');
    if (!cur && c.type === 'amount' && info.cell && info.cell.value && info.d && !info.d.silent && !info.d.mismatch) {
      v = M.formatAmountValue(info.cell.value.amount, info.cell.value.text, 'original', t) || v;
    }
    // 答案常是一整句：多行框，行数跟着内容走（film r1 #7）
    const ans = h('textarea', { class: 'inp ans-inp', attrs: { id: 'ed-v', maxlength: '2000', 'aria-label': t('panel.side.answer') } });
    ans.value = draft('ed-v', v || '');
    fitRows(ans);
    const picker = c.type === 'choice' ? AUTH.renderChoicePicker(c, ans.value, { h, t }) : null;
    return h('div', { class: 'edit-box' }, picker, ans, note, btns);
  }
  /** 多行框的行数：按内容估（每行约 26 个汉字 / 50 个西文字符），2 到 10 行 */
  function fitRows(el) {
    const lines = String(el.value || '').split('\n').reduce((n, ln) => {
      const w = [...ln].reduce((x, ch) => x + (/[\u0000-\u024f]/.test(ch) ? 1 : 2), 0);
      return n + Math.max(1, Math.ceil(w / 52));
    }, 0);
    el.rows = Math.max(2, Math.min(10, lines));
  }

  function advColBox(prefix, cols, curCol, overrideType) {
    const type = overrideType || (curCol && curCol.type) || 'text';
    if (type === 'manual') return null;
    const selfId = curCol ? curCol.id : '__new__';
    const draft = S.draftAdv[prefix];
    const curDeps = new Set(draft && Array.isArray(draft.deps) ? draft.deps : ((curCol && curCol.dependsOnColumnIds) || []));
    const curPb = draft && draft.pb !== undefined ? String(draft.pb || '') : ((curCol && curCol.playbookFileId) ? String(curCol.playbookFileId) : '');
    const curLang = draft && draft.outputLanguage !== undefined ? draft.outputLanguage : ((curCol && curCol.outputLanguage) || '');
    const hasAdv = curDeps.size > 0 || !!curPb || (!!curLang && curLang !== 'auto');
    const open = S.advColOpen || hasAdv;
    const depCandidates = (cols || []).filter((x) => x.id !== selfId && !M.wouldCreateCycle(cols, selfId, x.id));
    const btn = h('button', { class: 'adv-toggle', data: { act: 'toggleAdvCol' }, attrs: { type: 'button', 'aria-expanded': String(open) } },
      ic('chev', 'sm'), h('span', { text: t('panel.adv.title') }));
    if (!open) return btn;
    const parts = [];
    parts.push(AUTH.renderOutputLanguageField(prefix, curCol && curCol.outputLanguage, draft && draft.outputLanguage, { h, t, M }));
    if (depCandidates.length) {
      const checks = depCandidates.map((x) => {
        const cb = h('input', { attrs: { type: 'checkbox' }, value: x.id, data: { dep: prefix } });
        cb.checked = curDeps.has(x.id);
        return h('label', { class: 'adv-dep' }, cb, h('span', { text: x.title }));
      });
      parts.push(h('div', { class: 'adv-field' }, h('div', { class: 'adv-lbl', text: t('panel.dep.label') }), h('div', { class: 'adv-deps' }, checks)));
    }
    const allFiles = S.fileList || [];
    const pbOpts = [h('option', { attrs: { value: '' }, text: t('panel.pb.none') })];
    let matchedPb = !curPb;
    allFiles.forEach((f) => {
      const o = h('option', { attrs: { value: f.id }, text: f.path || f.name });
      if (curPb === f.id) { o.selected = true; matchedPb = true; }
      pbOpts.push(o);
    });
    if (curPb && !matchedPb) {
      const o = h('option', { attrs: { value: curPb }, text: (curCol && curCol.playbookFileName) || curPb });
      o.selected = true;
      pbOpts.push(o);
    }
    const pbSel = h('select', { class: 'sel', attrs: { id: prefix + '-pb', 'aria-label': t('panel.pb.label') } }, pbOpts);
    parts.push(h('div', { class: 'adv-field' }, h('div', { class: 'adv-lbl', text: t('panel.pb.label') }), pbSel));
    return h('div', null, btn, h('div', { class: 'adv-box' }, parts));
  }

  function drlContent(inSetup) {
    const drl = S.drl || { loading: false, sourceName: '', selectedFileId: '', items: [], error: '', inSetup };
    const parts = [];
    const fileSel = h('select', { class: 'sel', attrs: { id: 'drl-file', 'aria-label': t('panel.drl.pickFile') } },
      [h('option', { attrs: { value: '' }, text: t('panel.drl.pickFile') })].concat(
        (S.fileList || []).map((f) => {
          const opt = h('option', { attrs: { value: f.id }, text: f.path });
          if (drl.selectedFileId && String(f.id) === String(drl.selectedFileId)) opt.selected = true;
          return opt;
        })
      ));
    if (drl.selectedFileId) fileSel.value = String(drl.selectedFileId);
    parts.push(h('div', { class: 'drl-src' },
      fileSel,
      h('button', { class: 'btn sm', data: { act: 'drlParseFile' }, disabled: drl.loading || !S.ai.ready, text: t('panel.drl.parse') }),
      h('button', { class: 'btn sm ghost', data: { act: 'drlUploadBtn' }, disabled: drl.loading }, ic('upload', 'sm'), t('panel.drl.upload')),
      h('input', { attrs: { type: 'file', id: 'drl-upload', accept: '.docx,.xlsx,.pdf,.txt,.md,.csv,.yaml,.yml', multiple: '', hidden: '' } })));
    if (inSetup && drl.sourceName && drl.items.length) {
      parts.push(h('p', { class: 'ans-why', text: t('panel.drl.subSource', { f: drl.sourceName, n: drl.items.length }) }));
    }
    if (drl.loading) parts.push(h('div', { class: 'drl-st' }, h('span', { class: 'skel' }), h('span', { text: t('panel.drl.parsing') })));
    if (drl.error) parts.push(h('p', { class: 'ans-why', text: drl.error }));
    if (drl.items.length) {
      parts.push(h('div', { class: 'drl-list' }, drl.items.map((item, i) => {
        const cb = h('input', { attrs: { type: 'checkbox' }, data: { drlcheck: String(i) } });
        cb.checked = !!item.checked;
        const typeSel = h('select', { class: 'sel', data: { drltype: String(i) }, attrs: { 'aria-label': t('panel.q.type') } },
          M.TYPES.map((k) => { const o = h('option', { attrs: { value: k }, text: t('panel.type.' + k) }); if (item.type === k) o.selected = true; return o; }));
        const ta = h('textarea', { class: 'inp', data: { drlprompt: String(i) }, attrs: { rows: '2', maxlength: String(M.LIMITS.prompt), 'aria-label': t('panel.q.question') } });
        ta.value = item.prompt || '';
        return h('div', { class: 'drl-item' },
          h('div', { class: 'drl-item-h' },
            cb,
            h('input', { class: 'inp', data: { drltitle: String(i) }, attrs: { maxlength: String(M.LIMITS.title), 'aria-label': t('panel.q.name') }, value: item.title || '' }),
            typeSel,
            h('button', { class: 'icon-btn sm', data: { drldel: String(i) }, title: t('panel.menu.delete'), attrs: { 'aria-label': t('panel.menu.delete') } }, ic('x', 'sm'))),
          ta);
      })));
    }
    return h('div', { class: 'drl-box' }, parts);
  }

  function sideDrl() {
    const drl = S.drl || { loading: false, items: [], error: '' };
    const checked = drl.items.filter((x) => x.checked && x.title.trim() && x.prompt.trim()).length;
    const head = [h('div', { class: 'tt' }, h('h3', { text: t('panel.drl.title') }),
      h('p', { text: drl.sourceName ? t('panel.drl.subSource', { f: drl.sourceName, n: drl.items.length }) : t('panel.drl.sub') })), closeBtn()];
    const foot = [
      h('button', { class: 'btn sm', data: { act: 'drlClose' }, text: t('panel.btn.cancel') }),
      ...(checked && runnableRowCount() > 10 ? [h('button', { class: 'btn sm', data: { act: 'drlApplyDryRun' }, disabled: !S.ai.ready || drl.loading, text: t('panel.btn.dryRun') })] : []),
      h('button', { class: 'btn sm primary', data: { act: 'drlApply' }, disabled: !checked || drl.loading }, bl(t('panel.drl.apply', { n: checked })))
    ];
    return { head, body: [drlContent(false)], foot, label: t('panel.drl.title') };
  }

  function compactCiteLabel(rawLabel) {
    const full = String(rawLabel || '').trim();
    const sepIdx = full.indexOf(' · ');
    if (sepIdx < 0) {
      return full.length > 28 ? full.slice(0, 26).trim() + '…' : full;
    }
    let fPart = full.slice(0, sepIdx).trim();
    let cPart = full.slice(sepIdx + 3).trim();
    const slash = Math.max(fPart.lastIndexOf('/'), fPart.lastIndexOf('\\'));
    if (slash >= 0) fPart = fPart.slice(slash + 1).trim();
    if (fPart.length > 22) {
      const base = fPart.replace(/\.(docx?|pdf|xlsx?|pptx?|txt|md)$/i, '');
      fPart = (base.length > 18 ? base.slice(0, 17).trim() + '…' : base);
    }
    if (cPart.length > 14) cPart = cPart.slice(0, 12).trim() + '…';
    return fPart + ' · ' + cPart;
  }

  function appendInlineWithCites(parent, str) {
    const RE = /\[\[cell:([A-Za-z0-9._-]{1,64}):(\d{1,20}):([A-Za-z0-9._-]{1,64})(?:\\?\|([^\]\r\n]{1,240}))?\]\]|\*\*([^*\r\n]{1,200})\*\*|`([^`\r\n]{1,120})`/g;
    let last = 0; let m;
    while ((m = RE.exec(str)) !== null) {
      if (m.index > last) parent.append(str.slice(last, m.index));
      if (m[1]) {
        const fullLabel = (m[4] || (m[2] + ' · ' + m[3])).trim();
        const shortLabel = compactCiteLabel(fullLabel);
        const pf = S.files && S.files.get(String(m[2]));
        const fullPath = pf && pf.path ? pf.path : '';
        const tip = (fullPath && !fullLabel.includes(fullPath) ? fullPath + ' — ' : '')
          + fullLabel + ' · ' + t('panel.ask.citeJump');
        parent.append(h('button', {
          class: 'cite-pill',
          data: { cite: m[1] + '|' + m[2] + '|' + m[3] },
          title: tip,
          text: shortLabel
        }));
      } else if (m[5]) {
        parent.append(h('strong', { text: m[5] }));
      } else if (m[6]) {
        parent.append(h('code', { class: 'ask-code', text: m[6] }));
      }
      last = m.index + m[0].length;
    }
    if (last < str.length) parent.append(str.slice(last));
  }

  function splitPipeRow(line) {
    let s = String(line || '').trim();
    if (s.startsWith('|')) s = s.slice(1);
    if (s.endsWith('|')) s = s.slice(0, -1);
    const cells = [];
    let cur = '';
    let inBracket = 0;
    for (let i = 0; i < s.length; i++) {
      const ch = s[i];
      if (ch === '[' && s[i + 1] === '[') { inBracket++; cur += '[['; i++; continue; }
      if (ch === ']' && s[i + 1] === ']' && inBracket > 0) { inBracket--; cur += ']]'; i++; continue; }
      if (ch === '\\' && s[i + 1] === '|') { cur += '|'; i++; continue; }
      if (ch === '|' && inBracket === 0) { cells.push(cur.trim()); cur = ''; continue; }
      cur += ch;
    }
    cells.push(cur.trim());
    return cells;
  }

  function isPipeSep(line) {
    const s = String(line || '').trim();
    return /^\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?$/.test(s);
  }

  function renderCitedAnswer(text) {
    const out = [];
    const lines = String(text || '').replace(/\r\n?/g, '\n').split('\n');
    let i = 0;
    let buf = [];
    const flushBuf = () => {
      if (!buf.length) return;
      const joined = buf.join('\n').trim();
      buf = [];
      if (!joined) return;
      const isQuote = joined.startsWith('>');
      const clean = joined.split('\n').map((ln) => ln.replace(/^>\s?/, '')).join('\n');
      const p = h('p', { class: isQuote ? 'ask-para ask-note' : 'ask-para' });
      appendInlineWithCites(p, clean);
      out.push(p);
    };
    while (i < lines.length) {
      const raw = lines[i];
      const tr = raw.trim();
      if (!tr) { flushBuf(); i++; continue; }
      if (/^(?:[-*_]){3,}$/.test(tr)) {
        flushBuf();
        out.push(h('hr', { class: 'ask-hr' }));
        i++; continue;
      }
      if (/^#{1,4}\s+/.test(tr)) {
        flushBuf();
        const hd = h('div', { class: 'ask-h' });
        appendInlineWithCites(hd, tr.replace(/^#{1,4}\s+/, ''));
        out.push(hd);
        i++; continue;
      }
      if (tr.includes('|') && i + 1 < lines.length && isPipeSep(lines[i + 1])) {
        flushBuf();
        const headers = splitPipeRow(raw);
        i += 2;
        const bodyRows = [];
        while (i < lines.length && lines[i].trim() && lines[i].includes('|')) {
          bodyRows.push(splitPipeRow(lines[i]));
          i++;
        }
        const thead = h('thead', null, h('tr', null, headers.map((hc) => {
          const th = h('th');
          appendInlineWithCites(th, hc);
          return th;
        })));
        const tbody = h('tbody', null, bodyRows.map((row) => h('tr', null, headers.map((_, ci) => {
          const td = h('td');
          appendInlineWithCites(td, row[ci] || '');
          return td;
        }))));
        out.push(h('div', { class: 'ask-tbl-wrap' }, h('table', { class: 'ask-tbl' }, thead, tbody)));
        continue;
      }
      buf.push(raw);
      i++;
    }
    flushBuf();
    return out;
  }

  function sideAsk() {
    const tab = S.askTab === 'batch' ? 'batch' : 'ask';
    const wideLbl = S.askWide ? t('panel.ask.collapse') : t('panel.ask.expand');
    const head = [
      h('div', { class: 'tt' }, h('h3', { text: t('panel.ask.title') }), h('p', { text: S.T.name })),
      h('button', {
        class: 'btn xs ghost ask-wide-btn' + (S.askWide ? ' on' : ''),
        data: { act: 'toggleAskWide' },
        title: wideLbl,
        attrs: { 'aria-pressed': String(!!S.askWide), 'aria-label': wideLbl },
        text: wideLbl
      }),
      closeBtn()
    ];
    const body = [];
    const foot = [];
    body.push(h('div', { class: 'ask-tabs', attrs: { role: 'tablist' } },
      h('button', { class: tab === 'ask' ? 'on' : '', data: { asktab: 'ask' }, attrs: { role: 'tab', 'aria-selected': String(tab === 'ask') }, text: t('panel.ask.tabAsk') }),
      h('button', { class: tab === 'batch' ? 'on' : '', data: { asktab: 'batch' }, attrs: { role: 'tab', 'aria-selected': String(tab === 'batch') }, text: t('panel.ask.tabBatch') })));

    if (tab === 'ask') {
      const ta = h('textarea', { class: 'inp', attrs: { id: 'ask-q', rows: '3', maxlength: '4000', placeholder: t('panel.ask.placeholder'), 'aria-label': t('panel.ask.tabAsk') } });
      ta.value = draft('ask-q', '');
      const starters = [t('panel.ask.ex1'), t('panel.ask.ex2')];
      body.push(h('div', { class: 'ask-form' },
        ta,
        h('div', { class: 'ask-starters' }, starters.map((s) => h('button', { class: 'starter', data: { fillask: s }, text: s }))),
        h('div', { class: 'ask-act-row' },
          h('button', { class: 'btn sm primary', data: { act: 'askRun' }, disabled: S.askBusy || !S.ai.ready }, ic('ask', 'sm'), S.askBusy ? t('panel.ask.thinking') : t('panel.ask.send')),
          h('button', { class: 'btn sm ghost', data: { act: 'askHandoff' }, disabled: S.askBusy, text: t('panel.ask.toAssistant') }))));
      if (S.askBusy) body.push(h('div', { class: 'ask-res' }, h('span', { class: 'skel' }), h('span', { class: 'skel' })));
      else if (S.askError) body.push(h('div', { class: 'ask-res' }, h('div', { class: 'row-msg-side err', text: S.askError })));
      else if (S.askResult) {
        const res = S.askResult;
        const cov = res.coverage || {};
        const unread = (cov.unreadableFiles || 0) + (cov.failedFiles || 0) + (cov.missingFiles || 0) + (cov.queuedFiles || 0);
        const partialWarn = (res.truncatedRows > 0 || res.failedChunks > 0)
          ? h('div', {
              class: 'row-msg-side ask-warn',
              text: t('panel.ask.partialCoverage', {
                s: res.scannedRows != null ? res.scannedRows : (cov.totalFiles || 0),
                n: res.totalRows != null ? res.totalRows : (cov.totalFiles || 0),
                u: res.truncatedRows || 0,
                f: res.failedChunks || 0
              })
            })
          : null;
        const cellTruncWarn = (res.truncatedCells > 0)
          ? h('div', {
              class: 'row-msg-side ask-warn',
              text: t('panel.ask.truncatedCells', { c: res.truncatedCells })
            })
          : null;
        body.push(h('div', { class: 'ask-res' },
          h('div', { class: 'ask-cov', text: t('panel.ask.coverage', { r: cov.readableFiles || 0, n: cov.totalFiles || 0, u: unread }) }),
          partialWarn,
          cellTruncWarn,
          renderCitedAnswer(res.answer || '')));
      }
    } else {
      if (S.lastBatch && S.lastBatch.batchId) {
        body.push(h('div', { class: 'batch-undo-bar' },
          h('span', { text: t('panel.batch.lastDone', { n: S.lastBatch.appliedCells }) }),
          h('button', { class: 'btn xs', data: { act: 'batchUndo' }, disabled: S.batchBusy }, ic('undo', 'sm'), t('panel.batch.undo'))));
      }
      const ta = h('textarea', { class: 'inp', attrs: { id: 'batch-q', rows: '3', maxlength: '2000', placeholder: t('panel.batch.placeholder'), 'aria-label': t('panel.ask.tabBatch') } });
      ta.value = draft('batch-q', '');
      const exs = [t('panel.batch.ex1'), t('panel.batch.ex2'), t('panel.batch.ex3')];
      body.push(h('div', { class: 'ask-form' },
        ta,
        h('div', { class: 'ask-starters' }, exs.map((s) => h('button', { class: 'starter', data: { fillbatch: s }, text: s }))),
        h('div', { class: 'ask-act-row' },
          h('button', { class: 'btn sm primary', data: { act: 'batchPreview' }, disabled: S.batchBusy || !S.ai.ready }, ic('flag', 'sm'), S.batchBusy ? t('panel.batch.previewing') : t('panel.batch.preview')))));
      if (S.batchBusy && !S.batchPreview) body.push(h('div', { class: 'batch-box' }, h('span', { class: 'skel' }), h('span', { class: 'skel' })));
      if (S.batchPreview) {
        const pv = S.batchPreview;
        const failedCnt = pv.failedCount || (pv.filter && pv.filter.failedCount) || 0;
        const uninspectedCnt = pv.uninspectedCount || (pv.filter && pv.filter.uninspectedCount) || 0;
        const totalCand = pv.totalCandidates || (pv.filter && pv.filter.totalCandidates) || 0;
        const inspectedCnt = pv.inspectedCount || (pv.filter && pv.filter.inspectedCount) || 0;
        const scanCov = totalCand > 0
          ? h('div', { class: 'ask-cov', text: t('panel.batch.scanSummary', { i: inspectedCnt, n: totalCand }) })
          : null;
        const scanWarn = (failedCnt > 0 || uninspectedCnt > 0)
          ? h('div', { class: 'row-msg-side batch-warn', text: t('panel.batch.scanWarning', { f: failedCnt, u: uninspectedCnt, n: totalCand }) })
          : null;
        if (pv.operation === 'filter' && pv.filter) {
          body.push(h('div', { class: 'batch-box' },
            h('div', { class: 'batch-stat', text: t('panel.batch.filterPreview', { n: (pv.filter.matchingFileIds || []).length }) }),
            scanCov,
            failedCnt > 0 ? h('div', { class: 'row-msg-side batch-warn', text: t('panel.batch.filterUnknown', { f: failedCnt }) }) : scanWarn,
            pv.summary ? h('div', { class: 'ans-why', text: pv.summary }) : null,
            h('div', { class: 'ask-act-row' },
              h('button', { class: 'btn sm primary', data: { act: 'batchApply' }, text: t('panel.batch.applyFilter') }),
              h('button', { class: 'btn sm', data: { act: 'batchClear' }, text: t('panel.btn.cancel') }))));
        } else {
          const totalIfOverride = (pv.affectedCells || 0) + (pv.skippedLockedCount || 0);
          const willUpdate = S.batchOverride ? totalIfOverride : (pv.affectedCells || 0);
          const chk = h('input', { attrs: { type: 'checkbox' }, data: { batchoverride: '1' } });
          chk.checked = !!S.batchOverride;
          const samples = (pv.changes || []).slice(0, 12);
          const lockedSamples = (pv.skippedLockedSamples || []).slice(0, 6);
          body.push(h('div', { class: 'batch-box' },
            h('div', { class: 'batch-stat', text: t('panel.batch.willUpdate', { n: willUpdate, r: pv.affectedRows || 0 }) }),
            scanCov,
            scanWarn,
            pv.summary ? h('div', { class: 'ans-why', text: pv.summary }) : null,
            pv.skippedLockedCount > 0 ? h('div', { class: 'batch-skip', text: t('panel.batch.skippedLocked', { n: pv.skippedLockedCount }) }) : null,
            pv.skippedLockedCount > 0 ? h('label', { class: 'batch-chk' }, chk, h('span', { text: t('panel.batch.overrideOptIn') })) : null,
            pv.skippedLockedCount > 0 && lockedSamples.length ? h('div', { class: 'batch-list' }, lockedSamples.map((ch) =>
              h('div', { class: 'batch-item' },
                h('b', { text: ch.fileName + ' · ' + ch.colTitle }), ' ',
                h('span', { text: pv.operation === 'flag' ? t('panel.flag.' + (ch.afterFlag || 'none')) : (ch.beforeValue || '—') + ' → ' + ch.afterValue })))) : null,
            samples.length ? h('div', { class: 'batch-list' }, samples.map((ch) =>
              h('div', { class: 'batch-item' },
                h('b', { text: ch.fileName + ' · ' + ch.colTitle }), ' ',
                h('span', { text: pv.operation === 'flag' ? t('panel.flag.' + (ch.afterFlag || 'none')) + (ch.reason ? ' — ' + ch.reason : '') : (ch.beforeValue || '—') + ' → ' + ch.afterValue })))) : null,
            h('div', { class: 'ask-act-row' },
              h('button', { class: 'btn sm primary', data: { act: 'batchApply' }, disabled: S.batchBusy || willUpdate <= 0, text: S.batchBusy ? t('panel.batch.applying') : t('panel.batch.apply') }),
              h('button', { class: 'btn sm', data: { act: 'batchClear' }, disabled: S.batchBusy, text: t('panel.btn.cancel') }))));
        }
      }
    }
    return { head, body, foot, label: t('panel.ask.title') };
  }

  function sideDdReport() {
    const head = [h('div', { class: 'tt' }, h('h3', { text: t('panel.dd.title') }), h('p', { text: S.T.name })), closeBtn()];
    const hasFilter = S.rows.length !== M.activeRows(ctx()).length;
    const scope = S.ddScope || 'all';
    const lang = S.ddLang || (isZh() ? 'zh-CN' : 'en-US');
    const folderInp = h('input', { class: 'inp', attrs: { id: 'dd-folder', maxlength: '60', placeholder: t('panel.dd.folder'), 'aria-label': t('panel.dd.folder') }, value: draft('dd-folder', '') });
    const scopes = [
      ['all', t('panel.dd.scopeAll')],
      ['red_flags', t('panel.dd.scopeFlags')]
    ];
    if (hasFilter) scopes.push(['filtered', t('panel.dd.scopeFiltered', { n: S.rows.length })]);
    const body = [
      h('div', { class: 'dd-form' },
        h('div', { class: 'dd-field' },
          h('span', { class: 'lbl', text: t('panel.dd.scope') }),
          h('div', { class: 'seg', attrs: { role: 'radiogroup' } }, scopes.map(([k, lbl]) =>
            h('button', { class: scope === k ? 'on' : '', data: { ddscope: k }, attrs: { role: 'radio', 'aria-checked': String(scope === k) }, text: lbl })))),
        h('div', { class: 'dd-field' },
          h('span', { class: 'lbl', text: t('panel.dd.language') }),
          h('div', { class: 'seg', attrs: { role: 'radiogroup' } }, [
            ['zh-CN', t('panel.dd.langZh')],
            ['en-US', t('panel.dd.langEn')]
          ].map(([k, lbl]) =>
            h('button', { class: lang === k ? 'on' : '', data: { ddlang: k }, attrs: { role: 'radio', 'aria-checked': String(lang === k) }, text: lbl })))),
        h('div', { class: 'dd-field' },
          h('span', { class: 'lbl', text: t('panel.dd.folder') }),
          folderInp),
        S.ddBusy ? h('div', null, h('span', { class: 'skel' }), h('span', { class: 'skel' })) : null,
        S.ddResult ? h('div', { class: 'dd-done' },
          h('div', { text: t('panel.dd.doneSummary', { path: S.ddResult.filePath, n: S.ddResult.includedFiles, r: S.ddResult.redFlagCount, u: S.ddResult.unreadableCount }) }),
          h('div', { class: 'ask-act-row' },
            h('button', { class: 'btn sm primary', data: { act: 'ddOpen' }, text: t('panel.dd.open') }))) : null)
    ];
    const foot = [
      h('button', { class: 'btn sm primary', data: { act: 'ddGenerate' }, disabled: S.ddBusy }, ic('dl', 'sm'), S.ddBusy ? t('panel.dd.generating') : t('panel.dd.generate')),
      h('button', { class: 'btn sm', data: { act: 'closeSide' }, text: t('panel.btn.cancel') })
    ];
    return { head, body, foot, label: t('panel.dd.title') };
  }

  function sideQuestions() {
    const head = [h('div', { class: 'tt' }, h('h3', { text: t('panel.q.title') }), h('p', { text: t('panel.q.sub', { n: S.T.cols.length }) })), closeBtn()];
    const body = [];
    body.push(AUTH.renderTableInstructionsBox({
      value: (S.T.meta && S.T.meta.tableInstructions) || '',
      open: S.tableInstOpen,
      draft: S.drafts['tbl-tinst'],
      inSetup: false
    }, { h, t, M }));
    const stale = staleCols();
    const colTitleMap = new Map(S.T.cols.map((x) => [x.id, x.title]));
    S.T.cols.forEach((c, k) => {
      if (S.editQ === c.id) {
        const isManual = M.isManualCol(c);
        const ta = isManual ? null : h('textarea', { class: 'inp', attrs: { id: 'eq-q', maxlength: String(M.LIMITS.prompt), 'aria-label': t('panel.q.question') } });
        if (ta) ta.value = draft('eq-q', c.prompt);
        const impBar = AUTH.renderImproveBar('eq', c.type, S.improveState.eq, { h, ic, t, aiReady: S.ai.ready });
        const typeExt = AUTH.renderTypeExtras('eq', c.type, S.colTypeDraft.eq, c, { h, t, M });
        body.push(h('div', { class: 'q' }, h('div', { class: 'edit-box flush' },
          h('input', { class: 'inp', attrs: { id: 'eq-name', maxlength: String(M.LIMITS.title), 'aria-label': t('panel.q.name') }, value: draft('eq-name', c.title) }),
          ta, impBar, typeExt,
          advColBox('eq', S.T.cols, c, c.type),
          h('div', { class: 'edit-acts' }, h('button', { class: 'btn sm primary', data: { act: 'saveQ', col: c.id }, text: t('panel.btn.save') }), h('button', { class: 'btn sm', data: { act: 'cancelQ' }, text: t('panel.btn.cancel') })),
          !isManual ? h('p', { class: 'ans-q flush', text: t('panel.q.editHint') }) : null)));
        return;
      }
      const busy = M.isActiveRun(S.run);
      const isManual = M.isManualCol(c);
      const metas = [];
      if (c.type === 'choice' && Array.isArray(c.choices) && c.choices.length) {
        metas.push(h('span', { class: 'tag mute', text: c.choices.join(' / ') }));
      }
      const fmtLbl = AUTH.formatLabel(c, t);
      if (fmtLbl) metas.push(h('span', { class: 'tag mute', text: fmtLbl }));
      if (c.outputLanguage && c.outputLanguage !== 'auto') {
        metas.push(h('span', { class: 'tag mute', text: AUTH.langLabel(c.outputLanguage, t) }));
      }
      if (c.dependsOnColumnIds && c.dependsOnColumnIds.length) {
        const sep = isZh() ? '、' : ', ';
        const names = c.dependsOnColumnIds.map((id) => colTitleMap.get(id) || id).join(sep);
        metas.push(h('span', { class: 'tag mute', text: t('panel.dep.tag', { cols: names }) }));
      }
      if (c.playbookFileId) {
        const pf = S.files.get(String(c.playbookFileId));
        metas.push(h('span', { class: 'tag mute', text: t('panel.pb.tag', { f: (pf && pf.name) || c.playbookFileName || c.playbookFileId }) }));
      }
      body.push(h('div', { class: 'q' },
        h('div', { class: 'q-h' }, h('b', { text: c.title }), h('span', { class: 'q-t', text: t('panel.type.' + c.type) })),
        c.prompt ? h('p', { text: c.prompt }) : null,
        metas.length ? h('div', { class: 'q-meta' }, metas) : null,
        stale.has(c.id) ? h('p', { class: 'q-stale', text: t('panel.tag.stale') }) : null,
        h('div', { class: 'q-acts' },
          h('button', { class: 'btn xs ghost', data: { act: 'editQ', col: c.id }, text: t('panel.btn.edit') }),
          !isManual ? h('button', { class: 'btn xs ghost', data: { act: 'rerunCol', col: c.id }, disabled: !S.ai.ready || busy, text: t('panel.menu.rerunCol') }) : null,
          h('button', { class: 'btn xs ghost', data: { act: 'moveCol', col: c.id, d: -1 }, disabled: k === 0, text: t('panel.q.up') }),
          h('button', { class: 'btn xs ghost', data: { act: 'moveCol', col: c.id, d: 1 }, disabled: k === S.T.cols.length - 1, text: t('panel.q.down') }),
          h('button', { class: 'btn xs ghost danger', data: { act: 'delCol', col: c.id }, text: t('panel.menu.delete') }))));
    });
    // 「加一列」放在栏底（不随问题清单滚动）：任何窗口高度下表单和「加入并运行这一列」都看得见、点得到（film r2 #14）
    const foot = S.addingCol
      ? [addColForm('addCol', t('panel.q.addRun'), true)]
      : [h('button', { class: 'btn sm', data: { act: 'addColOpen' } }, bl(t('panel.q.add'))),
        h('button', { class: 'btn sm ghost', data: { act: 'openGuided' } }, ic('spark', 'sm'), bl(t('panel.guided.btn'))),
        h('button', { class: 'btn sm ghost', data: { act: 'openDrl' } }, ic('upload', 'sm'), bl(t('panel.drl.btn'))),
        h('button', { class: 'btn sm ghost', data: { act: 'openTemplates' } }, ic('bookmark', 'sm'), bl(t('panel.tpl.tabTeam')))];
    return { head, body, foot, footCls: S.addingCol ? 'stack' : '', label: t('panel.q.title') };
  }
  function addColForm(act, label, play) {
    const d = S.draftCol || {};
    const curType = d.type || 'text';
    const isManual = curType === 'manual';
    const q = isManual ? null : h('textarea', { class: 'inp', attrs: { id: 'nc-q', placeholder: t('panel.q.question'), maxlength: String(M.LIMITS.prompt), 'aria-label': t('panel.q.question') } });
    if (q) q.value = d.prompt || '';
    const impBar = AUTH.renderImproveBar('nc', curType, S.improveState.nc, { h, ic, t, aiReady: S.ai.ready });
    const typeExt = AUTH.renderTypeExtras('nc', curType, S.colTypeDraft.nc, null, { h, t, M });
    const sel = h('select', { class: 'sel', attrs: { id: 'nc-type', 'aria-label': t('panel.q.type') } },
      M.TYPES.map((k) => { const o = h('option', { attrs: { value: k }, text: t('panel.type.' + k) }); if (curType === k) o.selected = true; return o; }));
    const goLabel = play && isManual ? t('panel.q.add') : label;
    const go = h('button', { class: 'btn sm primary', data: { act }, disabled: play && !isManual && !S.ai.ready }, play && !isManual ? ic('play', 'sm') : null, goLabel);
    const dryBtn = play && !isManual && runnableRowCount() > 10
      ? h('button', { class: 'btn sm', data: { act: 'addColDryRun' }, disabled: !S.ai.ready, text: t('panel.btn.dryRun') })
      : null;
    const colsForAdv = play && S.T ? S.T.cols : (S.setup ? S.setup.cols : []);
    const adv = !isManual ? advColBox('nc', colsForAdv, null, curType) : null;
    return h('div', { class: 'add-col' }, h('div', { class: 'lbl', text: t('panel.q.add') }),
      h('input', { class: 'inp', attrs: { id: 'nc-name', placeholder: t('panel.q.name'), maxlength: String(M.LIMITS.title), 'aria-label': t('panel.q.name') }, value: d.title || '' }),
      q, impBar, typeExt, adv, h('div', { class: 'add-row' }, sel, h('span', { class: 'grow' }), h('span', { class: 'add-btns' },
        play ? h('button', { class: 'btn sm', data: { act: 'addColClose' }, text: t('panel.btn.cancel') }) : null, dryBtn, go)));
  }

  function sideFiles() {
    const groups = new Map();
    S.T.rows.forEach((r) => { const g = folderOf(r); if (!groups.has(g)) groups.set(g, []); groups.get(g).push(r); });
    const n = M.activeRows(ctx()).length;
    const lastAt = S.T.meta && S.T.meta.lastSyncedAt ? when(S.T.meta.lastSyncedAt) : '';
    const subTxt = lastAt ? t('panel.f.sub', { n }) + ' · ' + t('panel.sync.last', { d: lastAt }) : t('panel.f.sub', { n });
    const head = [h('div', { class: 'tt' }, h('h3', { text: t('panel.f.title') }), h('p', { text: subTxt })), closeBtn()];
    const c = ctx();
    const body = [];
    const { newFiles } = M.detectNewFiles(S.T, S.fileList);
    if (newFiles.length) {
      body.push(h('div', { class: 'grp-bar' },
        h('span', { text: t('panel.sync.found', { n: newFiles.length }) }),
        h('button', { class: 'btn xs primary', data: { act: 'syncNew' }, disabled: M.isActiveRun(S.run) || S.busy }, ic('sync', 'sm'), t('panel.sync.btn'))));
    }
    const list = h('div', { class: 'list' }, [...groups.entries()].sort((a, b) => a[0].localeCompare(b[0], locale, { numeric: true })).map(([g, rs]) => {
      const nb = { bad: 0, partial: 0, failed: 0 };
      rs.forEach((r) => { const k = M.fileState(r, c).cat; if (k in nb) nb[k]++; if (k === 'missing') nb.bad++; });
      const probs = Object.keys(nb).filter((k) => nb[k]).map((k) => t('panel.fc.' + k) + ' ' + nb[k]).join(' · ');
      const on = rs.some((r) => !r.off);
      const box = h('input', { attrs: { type: 'checkbox' }, data: { folder: g } }); box.checked = on;
      return h('label', { class: 'li' }, box, h('span', { class: 'grow' }, h('span', { class: 'nm', text: g ? prettyFolder(g) : t('panel.setup.root') }), probs ? h('span', { class: 'sub warn', text: probs }) : null), h('span', { class: 'sub num', text: String(rs.length) }));
    }));
    body.push(list);
    // 文件组管理（按子文件夹分组 / 手动合并 / 拆分）
    const busy = M.isActiveRun(S.run);
    const existingGroups = S.T.rows.filter((r) => M.isGroupRow(r));
    const singleRows = S.T.rows.filter((r) => !r.off && !M.isGroupRow(r));
    const grpBtns = [
      h('button', { class: 'btn xs', data: { act: 'autoGroup' }, disabled: busy }, ic('layers', 'sm'), t('panel.grp.auto')),
      ...(singleRows.length >= 2 ? [h('button', { class: 'btn xs ghost', data: { act: 'toggleGrpManual' }, text: t('panel.grp.manual') })] : []),
      ...(S.grpSel.size >= 2 ? [h('button', { class: 'btn xs primary', data: { act: 'mergeGroup' }, disabled: busy, text: t('panel.grp.merge', { n: S.grpSel.size }) })] : [])
    ];
    body.push(h('div', { class: 'mh', text: t('panel.grp.title') }), h('div', { class: 'grp-bar' }, grpBtns));
    if (existingGroups.length) {
      body.push(h('div', { class: 'list' }, existingGroups.map((r) => {
        const lab = M.fileLabel(r, c);
        return h('div', { class: 'li grp-row' },
          h('span', { class: 'grow' },
            h('span', { class: 'nm', text: lab.name + ' · ' + t('panel.grp.badge', { n: lab.groupCount }) }),
            h('span', { class: 'grp-members', text: (lab.memberNames || []).join(' · ') })),
          h('button', { class: 'btn xs ghost', data: { act: 'ungroup', row: r.fileId }, disabled: busy, text: t('panel.grp.ungroup') }));
      })));
    }
    if (S.grpManualOpen && singleRows.length >= 2) {
      const q = (S.grpSearch || '').trim().toLowerCase();
      const matched = q ? singleRows.filter((r) => M.fileLabel(r, c).path.toLowerCase().includes(q)) : singleRows;
      const shown = matched.slice(0, S.grpLimit || 100);
      if (singleRows.length > 20) {
        body.push(h('input', { class: 'inp', attrs: { id: 'grp-search', type: 'search', placeholder: t('panel.count.search'), 'aria-label': t('panel.count.search') }, value: S.grpSearch || '' }));
      }
      body.push(h('div', { class: 'list' }, shown.map((r) => {
        const lab = M.fileLabel(r, c);
        const cb = h('input', { attrs: { type: 'checkbox' }, data: { grpsel: r.fileId } });
        cb.checked = S.grpSel.has(r.fileId);
        return h('label', { class: 'li' }, cb, h('span', { class: 'grow' }, h('span', { class: 'nm', title: lab.path, text: lab.name })));
      })));
      if (matched.length > shown.length) {
        const rem = Math.min(100, matched.length - shown.length);
        body.push(h('button', { class: 'btn xs ghost', data: { act: 'grpMore' }, text: t('panel.grp.more', { n: rem }) }));
      }
    }
    return { head, body, foot: [h('button', { class: 'btn sm', data: { act: 'addFiles' } }, ic('folder', 'sm'), t('panel.f.add'))], label: t('panel.f.title') };
  }
  function sideAdd() {
    const have = new Set(S.T.rows.map((r) => r.fileId));
    const avail = (S.fileList || []).filter((f) => !have.has(f.id));
    S.addSel = S.addSel || new Set();
    const head = [h('div', { class: 'tt' }, h('h3', { text: t('panel.f.add') }), h('p', { text: t('panel.setup.selected', { n: S.addSel.size }) })), closeBtn()];
    const body = [];
    if (!avail.length) body.push(h('p', { class: 'src-none', text: t('panel.f.none') }));
    const groups = new Map();
    avail.forEach((f) => { const parts = f.path.split('/'); const g = parts.length > 1 ? parts.slice(0, -1).join('/') : ''; if (!groups.has(g)) groups.set(g, []); groups.get(g).push(f); });
    [...groups.entries()].sort((a, b) => a[0].localeCompare(b[0], locale, { numeric: true })).forEach(([g, fs]) => {
      body.push(h('div', { class: 'mh', text: g ? prettyFolder(g) : t('panel.setup.root') }));
      fs.forEach((f) => {
        const box = h('input', { attrs: { type: 'checkbox' }, data: { addfile: f.id } }); box.checked = S.addSel.has(f.id);
        body.push(h('label', { class: 'li' }, box, h('span', { class: 'grow' }, h('span', { class: 'nm', title: f.path, text: f.name }))));
      });
    });
    const foot = [h('button', { class: 'btn sm primary', data: { act: 'addRun' }, disabled: !S.addSel.size || !S.ai.ready }, ic('play', 'sm'), t('panel.f.addRun', { n: S.addSel.size })),
      h('button', { class: 'btn sm', data: { act: 'files' }, text: t('panel.btn.cancel') })];
    return { head, body: [h('div', { class: 'list' }, body)], foot, label: t('panel.f.add') };
  }

  // ---------------------------------------------------------------- 首次设置页
  function renderSetup() {
    const box = $('.setup'); if (!box) return;
    box.textContent = '';
    const st = S.setup;
    const total = (S.fileList || []).length;
    const groups = setupGroups();
    const filesSec = h('section', null, h('h2', null, t('panel.setup.files'), st.sel.size ? h('span', { class: 'n', text: t('panel.setup.selected', { n: st.sel.size }) }) : null));
    if (!total) filesSec.append(h('div', { class: 'drop', text: t('panel.setup.noFiles') }));
    else {
      const all = h('input', { attrs: { type: 'checkbox' }, data: { sall: '1' } }); all.checked = st.sel.size === total; all.indeterminate = st.sel.size > 0 && st.sel.size < total;
      const tree = h('div', { class: 'tree' }, h('label', { class: 'li' }, all, h('span', { class: 'grow' }, h('b', { text: t('panel.setup.all') })), h('span', { class: 'sub num', text: String(total) })));
      groups.forEach(([g, ids]) => {
        const k = ids.filter((id) => st.sel.has(id)).length;
        const cb = h('input', { attrs: { type: 'checkbox' }, data: { sgroup: g } }); cb.checked = k === ids.length; cb.indeterminate = k > 0 && k < ids.length;
        tree.append(h('label', { class: 'li sub-li' }, cb, h('span', { class: 'grow nm', text: g || t('panel.setup.root') }), h('span', { class: 'sub num', text: (k ? k + ' / ' : '') + ids.length })));
      });
      filesSec.append(tree);
    }
    const qSec = h('section', null, h('h2', null, t('panel.setup.questions'), st.cols.length ? h('span', { class: 'n', text: t('panel.q.sub', { n: st.cols.length }) }) : null));
    AUTH.renderSetupTemplatePicker(st, S.teamTemplates, S.tplLoading, S.tplDelId, { h, ic, t, when, TPL }).forEach((node) => qSec.append(node));
    qSec.append(AUTH.renderTableInstructionsBox({
      value: st.tableInstructions || '',
      open: !!st.instOpen,
      draft: st.tableInstructions || '',
      inSetup: true
    }, { h, t, M }));
    if (st.cols.length) {
      qSec.append(h('div', { class: 'qlist' }, st.cols.map((c) => {
        const metas = [];
        if (c.type === 'choice' && Array.isArray(c.choices) && c.choices.length) metas.push(h('span', { class: 'tag mute', text: c.choices.join(' / ') }));
        const fmtLbl = AUTH.formatLabel(c, t);
        if (fmtLbl) metas.push(h('span', { class: 'tag mute', text: fmtLbl }));
        if (c.outputLanguage && c.outputLanguage !== 'auto') metas.push(h('span', { class: 'tag mute', text: AUTH.langLabel(c.outputLanguage, t) }));
        return h('div', { class: 'q' },
          h('div', { class: 'q-h' }, h('b', { text: c.title }), h('span', { class: 'q-t', text: t('panel.type.' + c.type) }),
            h('button', { class: 'icon-btn sm', data: { act: 'setupDel', col: c.id }, title: t('panel.menu.delete'), attrs: { 'aria-label': t('panel.menu.delete') } }, ic('x', 'sm'))),
          c.prompt ? h('p', { text: c.prompt }) : null,
          metas.length ? h('div', { class: 'q-meta' }, metas) : null);
      })));
    }
    if (st.adding || (st.tpl === 'blank' && !st.cols.length) || !st.cols.length) {
      qSec.append(addColForm('setupAdd', t('panel.q.add'), false));
      const extras = [];
      if (!(S.guided && S.guided.inSetup)) extras.push(h('button', { class: 'btn sm ghost', data: { act: 'openSetupGuided' } }, ic('spark', 'sm'), t('panel.guided.btn')));
      if (!(S.drl && S.drl.inSetup)) extras.push(h('button', { class: 'btn sm ghost', data: { act: 'openSetupDrl' } }, ic('upload', 'sm'), t('panel.drl.btn')));
      if (extras.length) qSec.append(h('div', { class: 'add-more' }, extras));
    } else qSec.append(h('div', { class: 'add-more' },
      h('button', { class: 'btn sm ghost', data: { act: 'setupAddOpen' }, text: t('panel.q.add') }),
      h('button', { class: 'btn sm ghost', data: { act: 'openSetupGuided' } }, ic('spark', 'sm'), t('panel.guided.btn')),
      h('button', { class: 'btn sm ghost', data: { act: 'openSetupDrl' } }, ic('upload', 'sm'), t('panel.drl.btn'))));
    if (S.guided && S.guided.inSetup) {
      const picked = S.guided.items.filter((x) => x.checked && x.title.trim() && (x.type === 'manual' || x.prompt.trim())).length;
      qSec.append(AUTH.renderGuidedContent(S.guided, Object.assign(authoringHelpers(), { aiReady: S.ai.ready, hasFiles: (S.fileList || []).length > 0, inSetup: true })),
        h('div', { class: 'edit-acts' },
          h('button', { class: 'btn sm primary', data: { act: 'guidedApply' }, disabled: !picked || S.guided.loading, text: t('panel.guided.applyOnly', { n: picked }) }),
          h('button', { class: 'btn sm', data: { act: 'guidedClose' }, text: t('panel.btn.cancel') })));
    }
    if (S.drl && S.drl.inSetup) {
      const checked = S.drl.items.filter((x) => x.checked && x.title.trim() && x.prompt.trim()).length;
      qSec.append(drlContent(true), h('div', { class: 'edit-acts' },
        S.drl.items.length ? h('button', { class: 'btn sm primary', data: { act: 'drlApply' }, disabled: !checked || S.drl.loading, text: t('panel.drl.apply', { n: checked }) }) : null,
        h('button', { class: 'btn sm', data: { act: 'drlClose' }, text: t('panel.btn.cancel') })));
    }
    // 一个标题、一句话说明这页做什么（film r2 #4）
    const intro = h('header', { class: 'setup-h' }, h('h1', { text: t('panel.menu.newTable') }), h('p', { text: t('panel.setup.lede') }));
    box.append(h('div', { class: 'setup-in' }, intro, filesSec, qSec, h('div', { class: 'setup-foot' })));
    renderSetupFoot();
  }
  function renderSetupFoot() {
    const foot = $('.setup-foot'); const st = S.setup;
    if (!foot || !st) return;
    foot.textContent = '';
    const curKey = setupEstKey();
    if (EST.failedKey && EST.failedKey !== curKey) EST.failedKey = null;
    if (EST.pendingKey && EST.pendingKey !== curKey) resetEst(false);
    const n = st.sel.size; const c = st.cols.length;
    const aiCols = st.cols.filter((col) => !M.isManualCol(col));
    let msg; let ok = n && c && (!aiCols.length || S.ai.ready) && !S.busy;
    if (!n || !c) msg = t('panel.setup.estNone');
    else if (n > M.LIMITS.files) { msg = t('panel.err.limit.files', { n: M.LIMITS.files }); ok = false; }
    else if (n * aiCols.length > M.LIMITS.cells) { msg = t('panel.err.limit.cells', { n: M.LIMITS.cells }); ok = false; }
    else if (!aiCols.length) { msg = t('panel.manual.setupOnly', { n, c }); }
    else {
      // 宿主有 extract.estimate 时运行前就写钱（与运行时同一套估算，film r2 #5）；估算中明确说「正在估算花费…」（film r3 #2）；
      // 没问到就说开始后显示。上次记下的单价只给没有 extract.estimate 的老宿主用：模型可能已经换了（dev-board#2837）
      const he = hostEstimate();
      const e = M.estimate(n, aiCols.length, EST.off ? lastRate() : null);
      // 宿主答了、但不知道实际所用模型的价：明说无法估算，不拿上次的单价凑一个数（dev-board#2837）
      if (he.state === 'done' && he.res && he.res.unknown) msg = t(he.res.own ? 'panel.setup.estOwn' : 'panel.setup.estUnknown', { n, c: aiCols.length, calls: he.res.calls, min: Math.max(1, Math.round((he.res.calls * 7) / 4 / 60)) });
      else if (he.state === 'done' && he.res) msg = t('panel.setup.est', { n, c: aiCols.length, calls: he.res.calls, cost: money(he.res.cents, he.res.currency), min: Math.max(1, Math.round((he.res.calls * 7) / 4 / 60)) });
      else if (e.cents != null) msg = t('panel.setup.est', { n, c: aiCols.length, calls: e.calls, cost: money(e.cents, e.currency), min: e.minutes });
      else if (he.state === 'pending') msg = t('panel.setup.estLoading', { n, c: aiCols.length, calls: e.calls, min: e.minutes });
      else msg = t('panel.setup.estCostLater', { n, c: aiCols.length, calls: e.calls, min: e.minutes });
    }
    foot.append(h('span', { class: 'est', text: msg }));
    if (S.tables.length && S.setup.prev) foot.append(h('button', { class: 'btn', data: { act: 'setupCancel' }, text: t('panel.btn.cancel') }));
    if (n > 10 && aiCols.length && ok) foot.append(h('button', { class: 'btn', data: { act: 'startDryRun' }, text: t('panel.btn.dryRun') }));
    foot.append(h('button', { class: 'btn primary', data: { act: 'startRun' }, disabled: !ok }, aiCols.length ? ic('play', 'sm') : null, t(aiCols.length ? 'panel.btn.run' : 'panel.manual.createTable')));
  }
  /**
   * 设置页的预估问宿主（extract.estimate {fileIds, columns, language} → {calls, cents, currency}，只读、不花钱）。
   * 选择变了 300 ms 后再问；老宿主回 unknown_method 以后不再问；临时错误这次回退到「开始后显示」，下次改选择或重进再问。
   */
  const EST = { key: null, res: null, pendingKey: null, failedKey: null, timer: 0, seq: 0, off: false };
  function resetEst(clearFailed) {
    clearTimeout(EST.timer);
    EST.timer = 0;
    EST.pendingKey = null;
    EST.seq++;
    if (clearFailed) EST.failedKey = null;
  }
  function setupEstKey() {
    const st = S.setup; if (!st) return '';
    const aiCols = st.cols.filter((c) => !M.isManualCol(c));
    if (!aiCols.length) return '';
    const ti = M.normTableInstructions(st.tableInstructions);
    return [...st.sel].sort().join(',') + '|' + aiCols.map((c) => M.promptHash(c, ti)).join(',') + '|' + locale;
  }
  function hostEstimate() {
    const key = setupEstKey();
    if (EST.failedKey && EST.failedKey !== key) EST.failedKey = null;
    if (EST.off || !key) return { state: 'off', res: null };
    if (EST.key === key) return { state: 'done', res: EST.res };
    if (S.busy) return { state: 'off', res: null };
    if (EST.failedKey === key) return { state: 'failed', res: null };
    if (EST.pendingKey === key) return { state: 'pending', res: null };
    resetEst(false);
    EST.pendingKey = key;
    const seq = EST.seq;
    EST.timer = setTimeout(() => askEstimate(key, seq), 300);
    return { state: 'pending', res: null };
  }
  async function askEstimate(key, seq) {
    const st = S.setup;
    if (EST.off || seq !== EST.seq || !st || setupEstKey() !== key) return;
    const aiCols = st.cols.filter((c) => !M.isManualCol(c));
    if (!aiCols.length) return;
    const ti = M.normTableInstructions(st.tableInstructions);
    const params = { fileIds: [...st.sel], columns: aiCols.map((c) => M.columnSpec(c)), language: locale };
    if (ti) params.tableInstructions = ti;
    if (st.table) params.tableId = st.table.id;
    let res = null;
    try {
      const r = await window.awd.call('extract.estimate', params);
      if (r && r.calls > 0 && r.cents != null && isFinite(r.cents) && r.currency) res = { calls: +r.calls, cents: +r.cents, currency: r.currency };
      else if (r && r.calls > 0 && r.cents == null) res = { calls: +r.calls, unknown: true, own: r.channel === 'own' };
    } catch (e) {
      if (e && e.code === 'unknown_method') {
        EST.off = true;
        resetEst(false);
        if (S.phase === 'setup' && S.setup) renderSetupFoot();
        return;
      }
      if (seq !== EST.seq || !S.setup || setupEstKey() !== key) return;
      // 只有参数 / 权限错才记成这组选择没有预估；超时、额度等临时错误记成当次失败避免死循环，下次改选择或重进再问（review-2414 #4）
      if (!e || (e.code !== 'invalid_params' && e.code !== 'permission_denied')) {
        EST.pendingKey = null;
        EST.failedKey = key;
        if (S.phase === 'setup' && S.setup && setupEstKey() === key) renderSetupFoot();
        return;
      }
    }
    if (seq !== EST.seq || !S.setup || setupEstKey() !== key) return;
    EST.pendingKey = null;
    EST.failedKey = null;
    EST.key = key; EST.res = res;
    if (S.phase === 'setup' && S.setup && setupEstKey() === key) renderSetupFoot();
  }
  /** 每次调用约多少钱：这张表最近一次运行的，没有就用上次任何一张表记下的（storage 'rate'）；都没有返回 null */
  function lastRate() {
    const R = S.run;
    if (R && R.cost && R.estimate && R.estimate.calls > 0) {
      // 没结算时 runCents 已按发出的调用折算，除以同一个调用数（取消的运行不能用整次估算除以已发的几次）
      const calls = (R.counts && R.counts.calls) || 0;
      const cents = M.runCents(R);
      if (cents != null && cents > 0) return { centsPerCall: cents / (calls || R.estimate.calls), currency: R.cost.currency || R.estimate.currency };
    }
    return S.rate && S.rate.centsPerCall > 0 && S.rate.currency ? S.rate : null;
  }

  // ---------------------------------------------------------------- 浮层
  function openMenu(type, anchor, extra) {
    S.menu = Object.assign({ type, anchor }, extra || {});
    renderMenu();
    if (type === 'col' && grid) grid.refreshHead();
  }
  function closeMenu() {
    if (!S.menu) return;
    const wasCol = S.menu.type === 'col';
    S.menu = null;
    renderMenu();
    if (wasCol && grid) grid.refreshHead();
  }
  function renderMenu() {
    const old = document.getElementById('menu'); if (old) old.remove();
    if (!S.menu) return;
    const m = S.menu; const items = [];
    const mi = (attrs, ...kids) => h('button', Object.assign({ class: 'mi' }, attrs), kids);
    if (m.type === 'col') {
      const c = S.T.cols.find((x) => x.id === m.col); if (!c) { S.menu = null; return; }
      const k = S.T.cols.indexOf(c);
      const cnt = {};
      M.activeRows(ctx()).forEach((r) => { const v = M.filterVal(r, c, ctx(), t); cnt[v] = (cnt[v] || 0) + 1; });
      let vals = Object.keys(cnt);
      if (c.type === 'yesno') vals = ['yes', 'no', 'check', 'none', M.NORES].filter((v) => cnt[v]);
      else if (c.type === 'choice' && Array.isArray(c.choices) && c.choices.length) {
        const order = new Map(c.choices.map((ch, idx) => [ch, idx]));
        vals.sort((a, b) => (a === M.NORES) - (b === M.NORES) || ((order.has(a) ? order.get(a) : 999) - (order.has(b) ? order.get(b) : 999)) || cnt[b] - cnt[a]);
      } else if (c.type === 'date') vals.sort((a, b) => (a === M.NORES) - (b === M.NORES) || b.localeCompare(a));
      else vals.sort((a, b) => (a === M.NORES) - (b === M.NORES) || cnt[b] - cnt[a]);
      const sel = new Set(S.ui.filters[c.id] || []);
      const sorted = S.ui.sort && S.ui.sort.col === c.id ? S.ui.sort.dir : null;
      items.push(mi({ class: 'mi' + (sorted === 'asc' ? ' cur' : ''), data: { m: 'sort', dir: 'asc' } }, ic('arrUp', 'sm'), t('panel.menu.asc')),
        mi({ class: 'mi' + (sorted === 'desc' ? ' cur' : ''), data: { m: 'sort', dir: 'desc' } }, ic('arrDown', 'sm'), t('panel.menu.desc')), h('hr'),
        h('div', { class: 'mh', text: t('panel.menu.filterBy') }));
      vals.slice(0, 12).forEach((v) => {
        const box = h('input', { attrs: { type: 'checkbox' }, data: { fv: v } }); box.checked = sel.has(v);
        items.push(h('label', { class: 'mi' }, box, h('span', { class: 'mv', text: filterLabel(c, v) }), h('span', { class: 'r', text: String(cnt[v]) })));
      });
      if (sel.size) items.push(mi({ data: { m: 'clearVf' } }, t('panel.menu.clearFilter')));
      const isManual = M.isManualCol(c);
      items.push(h('hr'),
        ...(CV ? [mi({ data: { m: 'colView' } }, ic('columns', 'sm'), t('panel.colView.menuOpen'))] : []),
        mi({ data: { m: 'editQ' } }, t('panel.menu.editQ')),
        ...(!isManual ? [mi({ data: { m: 'rerunCol' }, disabled: !S.ai.ready || M.isActiveRun(S.run) }, t('panel.menu.rerunCol'))] : []),
        ...(!isManual && runnableRowCount() > 10 ? [mi({ data: { m: 'dryRunCol' }, disabled: !S.ai.ready || M.isActiveRun(S.run) }, t('panel.btn.dryRun'))] : []),
        mi({ data: { m: 'move', d: -1 }, disabled: k === 0 }, t('panel.menu.left')),
        mi({ data: { m: 'move', d: 1 }, disabled: k === S.T.cols.length - 1 }, t('panel.menu.right')), h('hr'),
        mi({ class: 'mi danger', data: { m: 'del' } }, t('panel.menu.delete')));
    } else if (m.type === 'notifications') {
      items.push(h('div', { class: 'mh', text: t('panel.notify.title') }));
      if (S.notificationBusy) items.push(h('p', { class: 'mh', text: t('panel.notify.loading'), attrs: { role: 'status' } }));
      if (S.notificationError) items.push(h('p', { class: 'mh', text: S.notificationError, attrs: { role: 'alert' } }), mi({ data: { m: 'notifyRefresh' } }, t('panel.btn.retry')));
      if (!S.notificationBusy && !S.notificationError && !S.notifications.length) items.push(h('p', { class: 'mh', text: t('panel.notify.empty') }));
      S.notifications.forEach(n => items.push(h('div', { class: 'notification-row' + (n.read ? ' read' : '') },
        mi({ data: { m: 'notifyOpen', id: n.id } }, t('panel.notify.' + n.kind, { count: n.target && n.target.rowCount || 1 })),
        n.read ? null : mi({ data: { m: 'notifyRead', id: n.id }, attrs: { 'aria-label': t('panel.notify.read') } }, ic('check', 'sm')))));
      if (S.notificationMore) items.push(mi({ disabled: S.notificationBusy, data: { m: 'notifyMore' } }, t('panel.notify.more')));
    } else if (m.type === 'export') {
      const vis = S.rows.length; const all = M.activeRows(ctx()).length;
      items.push(mi({ data: { m: 'ddReport' } }, t('panel.dd.menuItem')), h('hr'));
      if (S.collabOk) {
        const cb = h('input', { attrs: { type: 'checkbox' }, data: { excomments: '1' } });
        cb.checked = !!S.exportIncludeComments;
        items.push(h('label', { class: 'mi chk-mi' }, cb, h('span', { text: t('panel.export.includeComments') })), h('hr'));
        const audit = h('input', { attrs: { type: 'checkbox' }, data: { exaudit: '1' } }); audit.checked = !!S.exportIncludeAudit;
        items.push(h('label', { class: 'mi chk-mi' }, audit, h('span', { text: t('panel.audit.include') })),
          mi({ data: { m: 'auditExport', f: 'csv' } }, t('panel.audit.csv')), mi({ data: { m: 'auditExport', f: 'json' } }, t('panel.audit.json')), h('hr'));
      }
      items.push(mi({ data: { m: 'ex', f: 'xlsx' } }, t('panel.export.xlsx')), mi({ data: { m: 'ex', f: 'docx' } }, t('panel.export.docx')));
      // 单位写明：导出的是文件（行），筛选用的是格子计数时一并写出格子数（film r2 #17）
      const ch = S.ui.chip && S.ui.chip.k === 'c' ? S.ui.chip.v : null;
      const k = ch ? S.rows.reduce((n, r) => { const fs = M.fileState(r, ctx()); return n + S.T.cols.filter((c) => M.cellInfo(r, c, ctx(), t, fs).cat === ch).length; }, 0) : 0;
      const head = ch ? t('panel.export.filteredCells', { n: vis, c: t('panel.cc.' + ch), k }) : t('panel.export.filteredFiles', { n: vis });
      if (vis !== all) items.push(h('hr'), h('div', { class: 'mh', text: head }),
        mi({ data: { m: 'ex', f: 'xlsx', filtered: '1' } }, t('panel.export.xlsx')), mi({ data: { m: 'ex', f: 'docx', filtered: '1' } }, t('panel.export.docx')));
    } else if (m.type === 'assigneeFilter') {
      const cur = S.ui.assignee || 'all';
      items.push(
        mi({ class: 'mi' + (cur === 'all' ? ' cur' : ''), data: { m: 'af', v: 'all' } }, t('panel.assign.filterAll')),
        mi({ class: 'mi' + (cur === 'mine' ? ' cur' : ''), data: { m: 'af', v: 'mine' } }, t('panel.assign.filterMine')),
        mi({ class: 'mi' + (cur === 'unassigned' ? ' cur' : ''), data: { m: 'af', v: 'unassigned' } }, t('panel.assign.filterUnassigned')));
      if (S.members.length) {
        items.push(h('hr'), h('div', { class: 'mh', text: t('panel.assign.filterMember') }));
        S.members.forEach((mem) => {
          const val = 'user:' + mem.userId;
          items.push(mi({ class: 'mi' + (cur === val ? ' cur' : ''), data: { m: 'af', v: val } }, mem.displayName));
        });
      }
    } else if (m.type === 'assignRow' || m.type === 'batchAssign') {
      const curAssign = m.type === 'assignRow' ? S.assignments.get(String(m.row)) : null;
      items.push(h('div', { class: 'mh', text: t('panel.assign.chooseMember') }));
      S.members.forEach((mem) => {
        const isCur = curAssign && String(curAssign.assigneeUserId) === String(mem.userId);
        items.push(mi({ class: 'mi' + (isCur ? ' cur' : ''), data: { m: m.type === 'assignRow' ? 'setRowAssign' : 'setBatchAssign', uid: String(mem.userId) } }, mem.displayName, isCur ? ic('check', 'sm') : null));
      });
      items.push(h('hr'), mi({ data: { m: m.type === 'assignRow' ? 'setRowAssign' : 'setBatchAssign', uid: '' } }, t('panel.assign.clear')));
    } else if (m.type === 'tables') {
      S.tables.forEach((d) => {
        const cur = S.T && d.id === S.T.id;
        const sub = cur ? t('panel.menu.tableSub', { n: S.T.rows.length, c: S.T.cols.length, d: when(d.updatedAt) }) : when(d.updatedAt);
        items.push(mi({ class: 'mi' + (cur ? ' cur' : ''), data: { m: 'table', id: d.id } }, h('span', { class: 'tbl' }, h('span', { class: 'tbl-name', text: d.name }), h('span', { class: 'tbl-sub', text: sub })), cur ? ic('check', 'sm') : null));
      });
      items.push(h('hr'),
        mi({ data: { m: 'newTable' } }, t('panel.menu.newTable')),
        mi({ data: { m: 'rename' } }, t('panel.menu.rename')),
        h('hr'),
        mi({ data: { m: 'saveTemplate' } }, t('panel.tpl.saveBtn')),
        mi({ data: { m: 'browseTemplates' } }, t('panel.tpl.tabTeam')));
    } else if (m.type === 'cellMore') {
      const cc = curCell();
      items.push(mi({ data: { m: 'rerunRow' }, disabled: !S.ai.ready || M.isActiveRun(S.run) || !cc }, t('panel.menu.rerunRow')), mi({ data: { m: 'editQ2' } }, t('panel.menu.editQ')));
    }
    const menu = h('div', { class: 'menu', attrs: { id: 'menu', role: 'menu' } }, items);
    document.body.appendChild(menu);
    positionMenu(menu);
  }
  function filterLabel(c, v) {
    if (v === M.NORES) return t('panel.cc.nores');
    if (c.type === 'yesno' || v === 'none' || v === 'check') return ['yes', 'no', 'none', 'check'].indexOf(v) >= 0 ? t('panel.v.' + v) : v;
    return v;
  }
  function positionMenu(menu) {
    const a = S.menu.anchor && document.querySelector(S.menu.anchor);
    if (!a || !a.getBoundingClientRect) return;
    const r = a.getBoundingClientRect(); const mw = menu.offsetWidth; const mh = menu.offsetHeight;
    const rtl = document.documentElement.dir === 'rtl';
    const alignEnd = rtl ? !S.menu.alignEnd : S.menu.alignEnd;
    let left = alignEnd ? r.right - mw : r.left;
    left = Math.max(8, Math.min(left, innerWidth - mw - 8));
    let top = r.bottom + 4; if (top + mh > innerHeight - 8) top = Math.max(8, r.top - mh - 4);
    menu.style.left = left + 'px'; menu.style.top = top + 'px';
  }
  function renderToast() {
    const old = document.getElementById('toast'); if (old) old.remove();
    if (!S.toast) return;
    document.body.appendChild(h('div', { class: 'toast', attrs: { id: 'toast', role: 'status' } }, h('span', { text: S.toast.text }),
      S.toast.act ? h('button', { class: 'btn', data: { toastact: '1' }, text: S.toast.act }) : null));
  }

  // ---------------------------------------------------------------- 事件
  document.addEventListener('click', (e) => {
    const el = e.target.closest('button, label, input, [data-cell]');
    const inMenu = e.target.closest('#menu');
    if (S.menu && !inMenu) {
      const opener = el && (el.dataset.colmenu || el.dataset.assignrow || el.dataset.act === 'export' || el.dataset.act === 'tables' || el.dataset.act === 'cellMore' || el.dataset.act === 'assigneeFilter' || el.dataset.act === 'batchAssignMenu');
      if (!opener) { closeMenu(); if (!el) return; }
    }
    if (!el || el.disabled) return;
    const d = el.dataset;
    if (d.toastact) { const f = S.toast && S.toast.fn; S.toast = null; renderToast(); if (f) f(); return; }
    if (CV && CV.handleClick(cvApi, el, d)) return;
    if (d.chip) {
      const [k, v] = d.chip.split(':');
      const turningOn = !(S.ui.chip && S.ui.chip.k === k && S.ui.chip.v === v);
      S.ui.chip = turningOn ? { k, v } : null;
      const w = $('.grid-wrap'); if (w) w.scrollTop = 0;
      renderGridRows(turningOn && k === 'c');
      if (turningOn && k === 'c' && !S.editing && S.rows.length) {
        const targetRow = (S.sel && S.rows.find((r) => r.fileId === S.sel.row)) || S.rows[0];
        const hitCol = matchingColForChip(targetRow, S.sel && S.sel.row === targetRow.fileId ? S.sel.col : null);
        if (hitCol) ensureColVisible(hitCol, targetRow.fileId);
      }
      renderCount(); return;
    }
    if (d.sort) {
      const s = S.ui.sort && S.ui.sort.col === d.sort ? S.ui.sort : null;
      S.ui.sort = !s ? { col: d.sort, dir: 'asc' } : s.dir === 'asc' ? { col: d.sort, dir: 'desc' } : null;
      saveView(); renderGridRows(); return;
    }
    if (d.colmenu) {
      if (S.menu && S.menu.type === 'col' && S.menu.col === d.colmenu) return closeMenu();
      return openMenu('col', '[data-colmenu="' + cssEsc(d.colmenu) + '"]', { col: d.colmenu, alignEnd: true });
    }
    if (d.cell && (el.tagName === 'BUTTON' || el.classList.contains('rowmsg'))) { const [rk, cid] = d.cell.split('|'); return select(rk, cid, true); }
    if (d.rowact) { if (d.rowact === 'retry' || d.rowact === 'reread') rerunRow(d.row); return; }
    if (d.m) return menuAct(el);
    if (d.short) {
      // 就地改选中态，不重画修改框（film r2 #12）
      S.draftShort = d.short;
      el.parentNode.querySelectorAll('[data-short]').forEach((b) => { const on = b.dataset.short === d.short; b.classList.toggle('on', on); b.setAttribute('aria-checked', String(on)); });
      return;
    }
    if (d.tpl) {
      const st = S.setup;
      st.tpl = d.tpl; st.teamTplId = null; st.cols = TPL.columnsOf(d.tpl, t); st.adding = false;
      return renderSetup();
    }
    if (d.tpltab && S.setup) {
      S.setup.tplTab = d.tpltab;
      if (d.tpltab === 'team' && !S.teamTemplates.length && !S.tplLoading) loadTeamTemplates();
      return renderSetup();
    }
    if (d.teamtpl && S.setup) {
      const found = S.teamTemplates.find((x) => x.id === d.teamtpl);
      if (!found) return;
      S.setup.tpl = null;
      S.setup.teamTplId = found.id;
      S.setup.cols = (found.columns || []).map((c, i) => Object.assign({}, c, { order: i }));
      S.setup.tableInstructions = found.tableInstructions || '';
      S.setup.instOpen = !!found.tableInstructions;
      S.setup.adding = false;
      return renderSetup();
    }
    if (d.tplmode) {
      S.tplPanelMode = d.tplmode;
      S.tplDelId = null;
      if (d.tplmode === 'browse') loadTeamTemplates();
      return renderSide();
    }
    if (d.tplscope) {
      S.tplDraft = Object.assign({ name: S.T ? S.T.name : '', description: '', scope: 'team' }, S.tplDraft || {}, { scope: d.tplscope });
      return renderSide();
    }
    if (d.fmtdate && d.prefix) {
      S.colTypeDraft[d.prefix] = Object.assign({}, S.colTypeDraft[d.prefix] || {}, { dateFormat: d.fmtdate });
      return S.phase === 'setup' ? renderSetup() : renderSide();
    }
    if (d.fmtamt && d.prefix) {
      S.colTypeDraft[d.prefix] = Object.assign({}, S.colTypeDraft[d.prefix] || {}, { amountFormat: d.fmtamt });
      return S.phase === 'setup' ? renderSetup() : renderSide();
    }
    if (d.pickchoice != null) {
      const vEl = $('#ed-v');
      if (vEl) { vEl.value = d.pickchoice; fitRows(vEl); }
      S.drafts['ed-v'] = d.pickchoice;
      el.parentNode.querySelectorAll('[data-pickchoice]').forEach((b) => {
        const on = b.dataset.pickchoice === d.pickchoice;
        b.classList.toggle('on', on);
        b.setAttribute('aria-checked', String(on));
      });
      return;
    }
    if (d.fillguided && S.guided) {
      S.guided.goal = d.fillguided;
      S.drafts['guided-goal'] = d.fillguided;
      const ta = $('#guided-goal'); if (ta) ta.value = d.fillguided;
      return runGuidedSuggest();
    }
    if (d.guideddel != null && S.guided) {
      const idx = +d.guideddel;
      if (idx >= 0 && idx < S.guided.items.length) S.guided.items.splice(idx, 1);
      return S.guided.inSetup ? renderSetup() : renderSide();
    }
    if (d.open) { const p = S.passages.get(d.open); return openInDoc(p && p.q ? p.q : findQuote(d.open)); }
    if (d.drldel != null && S.drl) {
      const idx = +d.drldel;
      if (idx >= 0 && idx < S.drl.items.length) S.drl.items.splice(idx, 1);
      return S.drl.inSetup ? renderSetup() : renderSide();
    }
    if (d.setflag) return setCellFlag(d.setflag);
    if (d.cite) { const [tid, fid, cid] = d.cite.split('|'); return focusCellFromCitation(tid, fid, cid); }
    if (d.asktab) { S.askTab = d.asktab; return renderSide(); }
    if (d.fillask) { S.drafts['ask-q'] = d.fillask; const ta = $('#ask-q'); if (ta) ta.value = d.fillask; return submitAsk(); }
    if (d.fillbatch) { S.drafts['batch-q'] = d.fillbatch; const ta = $('#batch-q'); if (ta) ta.value = d.fillbatch; return renderSide(); }
    if (d.ddscope) { S.ddScope = d.ddscope; return renderSide(); }
    if (d.ddlang) { S.ddLang = d.ddlang; return renderSide(); }
    if (d.assignrow) {
      if (S.menu && S.menu.type === 'assignRow' && S.menu.row === d.assignrow) return closeMenu();
      return openMenu('assignRow', '[data-assignrow="' + cssEsc(d.assignrow) + '"]', { row: d.assignrow });
    }
    if (d.celltab) {
      S.cellTab = d.celltab;
      const cc = curCell();
      if (cc && d.celltab === 'comments') loadCellComments(cc.r.fileId, cc.c.id);
      if (cc && d.celltab === 'audit') loadCellAudit(cc.r.fileId, cc.c.id);
      return renderSide();
    }
    if (d.cmreply) { S.replyTo = d.cmreply; S.focusAfter = '#cm-body'; return renderSide(); }
    if (d.cmresolve) { return toggleCommentResolve(d.cmresolve, d.next === '1'); }
    if (d.shmode) { if (!S.shareDraft) S.shareDraft = defaultShareDraft(); S.shareDraft.viewMode = d.shmode; return renderSide(); }
    if (d.revokeshare) { return revokeShareAction(d.revokeshare); }
    switch (d.act) {
      case 'ask': S.panel = S.panel === 'ask' ? null : 'ask'; renderTop(); return renderSide();
      case 'toggleAskWide': S.askWide = !S.askWide; S.focusAfter = '[data-act="toggleAskWide"]'; return renderSide();
      case 'askRun': return submitAsk();
      case 'askHandoff': return sendAskToAssistant();
      case 'batchPreview': return submitBatchPreview();
      case 'batchApply': return applyBatchEdit();
      case 'batchUndo': return undoBatchEdit();
      case 'batchClear': S.batchPreview = null; S.batchOverride = false; return renderSide();
      case 'clearNlFilter': S.ui.nlFilter = null; renderGridRows(); renderCount(); return;
      case 'ddGenerate': return submitDdReport();
      case 'ddOpen': return openGeneratedReport(S.ddResult);
      case 'tables': return S.menu && S.menu.type === 'tables' ? closeMenu() : openMenu('tables', '[data-act="tables"]');
      case 'export': return S.menu && S.menu.type === 'export' ? closeMenu() : openMenu('export', '[data-act="export"]', { alignEnd: true });
      case 'cellMore': return S.menu && S.menu.type === 'cellMore' ? closeMenu() : openMenu('cellMore', '[data-act="cellMore"]', { alignEnd: true });
      case 'assigneeFilter': return S.menu && S.menu.type === 'assigneeFilter' ? closeMenu() : openMenu('assigneeFilter', '[data-act="assigneeFilter"]', { alignEnd: true });
      case 'batchAssignMenu': return S.menu && S.menu.type === 'batchAssign' ? closeMenu() : openMenu('batchAssign', '[data-act="batchAssignMenu"]');
      case 'batchUnassign': return assignRowsAction([...S.selRows], null);
      case 'clearRowSel': S.selRows.clear(); renderBatchBar(); if (grid) grid.refreshBody(); return;
      case 'share': S.panel = S.panel === 'share' ? null : 'share'; S.lastCreatedShare = null; renderTop(); if (S.panel === 'share') loadShares(); else renderSide(); return;
      case 'createShare': return createShareAction();
      case 'dismissCreatedShare': S.lastCreatedShare = null; return renderSide();
      case 'copyShareUrl': {
        const url = S.lastCreatedShare && (S.lastCreatedShare.shareUrl || S.lastCreatedShare.sharePath);
        if (!url) return;
        const inp = $('#sh-created-url');
        const fallbackCopy = () => {
          if (inp && typeof inp.focus === 'function' && typeof inp.select === 'function') {
            inp.focus();
            inp.select();
            try {
              if (typeof document.execCommand === 'function' && document.execCommand('copy')) {
                toast(t('panel.share.copied'));
                return;
              }
            } catch (_) { /* sandbox may block execCommand */ }
          }
          toast(t('panel.share.oneTimeHint'));
        };
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(url).then(() => toast(t('panel.share.copied')), fallbackCopy);
        } else {
          fallbackCopy();
        }
        return;
      }
      case 'toggleLock': return toggleCellLock();
      case 'postComment': return submitComment();
      case 'cancelReply': S.replyTo = null; return renderSide();
      case 'files': S.panel = S.panel === 'files' ? null : 'files'; S.addSel = null; S.editQ = null; renderTop(); renderSide(); if (S.panel === 'files' && S.refreshFilesForSync) S.refreshFilesForSync(true); return;
      case 'questions': S.panel = S.panel === 'questions' ? null : 'questions'; S.editQ = null; S.addingCol = false; S.advColOpen = false; renderTop(); return renderSide();
      case 'closeSide': S.panel = null; S.editing = false; S.drl = null; renderTop(); renderSide(); return focusGrid();
      case 'prevRow': return move(-1, 0);
      case 'nextRow': return move(1, 0);
      case 'confirm': return confirmCell(true);
      case 'unconfirm': {
        const cc = curCell();
        if (cc && M.isExplicitLocked(cc.info.rv)) { toast(t('panel.lock.lockedHint')); return; }
        if (cc) {
          const oldVal = cc.info.d ? cc.info.d.text : '';
          const prev = cc.info.rv || {};
          const next = Object.assign({}, prev);
          // 取消确认仅解除确认状态，保留 AI 批量归类结果（batchValue/batchShort/batchNote/batch）与正交风险旗标
          delete next.state; delete next.at; delete next.aiSeq; delete next.aiHash; delete next.scopeSeq;
          delete next.confirmedValue; delete next.confirmedShort; delete next.confirmedFrom; delete next.confirmedBatchId;
          const meaningful = next.flag || next.risk || next.locked
            || next.batchValue != null || next.batchShort != null || next.batchNote != null || next.batch != null;
          const preservedVal = next.batchValue != null ? String(next.batchValue)
            : (next.batchShort != null ? t('panel.v.' + next.batchShort) : null);
          const tid = S.T && S.T.id;
          const fileId = cc.r.fileId; const colId = cc.c.id;
          writeRv(M.cellKey(fileId, colId), meaningful ? next : null).then((ok) => {
            if (ok) recordAuditSafe(fileId, colId, 'LAWYER_UNCONFIRMED', oldVal, preservedVal, null, tid);
          });
        }
        return renderSide();
      }
      case 'restore': {
        const cc = curCell();
        if (cc && M.isExplicitLocked(cc.info.rv)) { toast(t('panel.lock.lockedHint')); return; }
        if (cc) {
          const oldVal = cc.info.d ? cc.info.d.text : '';
          const prev = cc.info.rv || {};
          const next = Object.assign({}, prev);
          delete next.state; delete next.short; delete next.value; delete next.note; delete next.at;
          delete next.aiSeq; delete next.aiHash; delete next.scopeSeq;
          delete next.confirmedValue; delete next.confirmedShort; delete next.confirmedFrom; delete next.confirmedBatchId;
          delete next.batchValue; delete next.batchShort; delete next.batchNote; delete next.batch;
          const meaningful = next.flag || next.risk || next.locked;
          const tid = S.T && S.T.id;
          const fileId = cc.r.fileId; const colId = cc.c.id;
          writeRv(M.cellKey(fileId, colId), meaningful ? next : null).then((ok) => {
            if (ok) recordAuditSafe(fileId, colId, 'LAWYER_UNCONFIRMED', oldVal, null, null, tid);
          });
        }
        return renderSide();
      }
      case 'edit': {
        const cc = curCell();
        if (cc && M.isExplicitLocked(cc.info.rv)) { toast(t('panel.lock.lockedHint')); return; }
        S.editing = true; S.drafts = {}; S.focusAfter = '#ed-v, #ed-note'; return renderSide();
      }
      case 'cancelEdit': S.editing = false; S.draftShort = null; renderSide(); return S.viewMode === 'column' ? (cvApi.slotEl() && cvApi.slotEl().focus({ preventScroll: true })) : focusGrid();
      case 'saveEdit': return saveEdit();
      case 'rerunCell': return rerunCell();
      case 'stop': return stopRun();
      case 'resume': return resumeRun();
      case 'runPending': return runPending();
      case 'signin': return signIn();
      case 'rerunCol': return rerunCol(d.col);
      case 'editQ': {
        const curCol = S.T.cols.find((x) => x.id === d.col);
        S.editQ = d.col; S.drafts = {}; delete S.draftAdv.eq; S.advColOpen = false;
        S.colTypeDraft.eq = curCol ? {
          choices: Array.isArray(curCol.choices) ? curCol.choices.slice() : [],
          dateFormat: curCol.dateFormat || 'iso',
          amountFormat: curCol.amountFormat || 'original'
        } : {};
        S.improveState.eq = {}; S.improveSeq++;
        S.focusAfter = curCol && M.isManualCol(curCol) ? '#eq-name' : '#eq-q';
        return renderSide();
      }
      case 'cancelQ': S.editQ = null; delete S.draftAdv.eq; S.colTypeDraft.eq = {}; S.improveState.eq = {}; S.improveSeq++; S.advColOpen = false; return renderSide();
      case 'saveQ': return saveQ(d.col);
      case 'moveCol': return moveCol(d.col, +d.d);
      case 'delCol': return delCol(d.col);
      case 'addCol': return addCol(false);
      case 'addColDryRun': return addCol(true);
      case 'addColOpen': S.addingCol = true; delete S.draftAdv.nc; S.colTypeDraft.nc = {}; S.improveState.nc = {}; S.improveSeq++; S.advColOpen = false; S.focusAfter = '#nc-name'; return renderSide();
      case 'addColClose': S.addingCol = false; delete S.draftAdv.nc; S.colTypeDraft.nc = {}; S.improveState.nc = {}; S.improveSeq++; S.advColOpen = false; S.focusAfter = '[data-act="addColOpen"]'; return renderSide();
      case 'choiceAdd': return addChoiceChip(d.prefix);
      case 'choiceDel': return removeChoiceChip(d.prefix, +d.idx);
      case 'improvePrompt': return improvePromptAction(d.prefix);
      case 'revertImprove': return revertImproveAction(d.prefix);
      case 'clearManual': return clearManualCell();
      case 'toggleTableInst': S.tableInstOpen = !S.tableInstOpen; if (S.tableInstOpen) S.drafts['tbl-tinst'] = (S.T && S.T.meta && S.T.meta.tableInstructions) || ''; return renderSide();
      case 'cancelTableInst': S.tableInstOpen = false; delete S.drafts['tbl-tinst']; return renderSide();
      case 'saveTableInst': return saveTableInstructions();
      case 'toggleSetupInst': if (S.setup) { S.setup.instOpen = !S.setup.instOpen; renderSetup(); } return;
      case 'openGuided': return openGuided(false);
      case 'openSetupGuided': return openGuided(true);
      case 'guidedSuggest': return runGuidedSuggest();
      case 'guidedApply': return guidedApply(false);
      case 'guidedApplyDryRun': return guidedApply(true);
      case 'guidedClose': { const wasSetup = S.guided && S.guided.inSetup; S.guided = null; if (wasSetup) return renderSetup(); S.panel = 'questions'; renderTop(); return renderSide(); }
      case 'openTemplates': return openTemplatesPanel('browse');
      case 'tplSaveSubmit': return saveTemplateAction();
      case 'tplApplyToTable': return applyTemplateToTable(d.tplid);
      case 'tplDelAsk': S.tplDelId = d.tplid; return S.phase === 'setup' ? renderSetup() : renderSide();
      case 'tplDelCancel': S.tplDelId = null; return S.phase === 'setup' ? renderSetup() : renderSide();
      case 'tplDelConfirm': return deleteTemplateAction(d.tplid);
      case 'toggleAdvCol': S.advColOpen = !S.advColOpen; return S.phase === 'setup' ? renderSetup() : renderSide();
      case 'openPlaybook': return openPlaybookFile(d.fid);
      case 'notifications': openMenu('notifications', '[data-act="notifications"]', { alignEnd: true }); return loadNotifications();
      case 'jumpDep': return select(d.row, d.col, true);
      case 'syncNew': return syncNewFiles();
      case 'autoGroup': return autoGroupFiles();
      case 'toggleGrpManual': S.grpManualOpen = !S.grpManualOpen; S.grpLimit = 100; return renderSide();
      case 'grpMore': S.grpLimit = (S.grpLimit || 100) + 100; return renderSide();
      case 'mergeGroup': return mergeSelectedFiles();
      case 'ungroup': return ungroupFileRow(d.row);
      case 'openDrl': return openDrl(false);
      case 'openSetupDrl': return openDrl(true);
      case 'drlClose': { const wasSetup = S.drl && S.drl.inSetup; S.drl = null; if (wasSetup) return renderSetup(); S.panel = 'questions'; renderTop(); return renderSide(); }
      case 'drlParseFile': { const sel = $('#drl-file'); const fid = sel && sel.value; if (!fid) { toast(t('panel.drl.pickFile')); return; } return runDrlParse({ fileId: fid }); }
      case 'drlUploadBtn': { const inp = $('#drl-upload'); if (inp) inp.click(); return; }
      case 'drlApply': return drlApply(false);
      case 'drlApplyDryRun': return drlApply(true);
      case 'addFiles': S.panel = 'add'; S.addSel = new Set(); renderTop(); return renderSide();
      case 'addRun': return addFiles([...(S.addSel || [])]);
      case 'openOcr': return openOcrSettings();
      case 'refreshView': renderGridRows(); renderCount(); return;
      case 'clearFilters': S.ui.chip = null; S.ui.assignee = 'all'; S.ui.filters = {}; S.ui.search = ''; S.ui.nlFilter = null; saveView(); renderCount(); renderGridRows(); grid && grid.refreshHead(); return;
      case 'startRun': return runFromSetup(false);
      case 'startDryRun': return runFromSetup(true);
      case 'setupCancel': { const prev = S.setup && S.setup.prev; resetEst(true); S.setup = null; S.drl = null; return openTable(prev); }
      case 'setupAddOpen': S.setup.adding = true; S.improveState.nc = {}; S.improveSeq++; S.focusAfterSetup = '#nc-name'; renderSetup(); { const i = $('#nc-name'); if (i) i.focus(); } return;
      case 'setupAdd': return setupAddCol();
      case 'setupDel': S.setup.cols = S.setup.cols.filter((c) => c.id !== d.col); S.setup.tpl = S.setup.tpl === 'blank' ? 'blank' : null; return renderSetup();
    }
  });
  function findQuote(key) {
    const cc = curCell(); if (!cc || !cc.info.cell) return null;
    const all = (cc.info.cell.quotes || []).concat(M.oldQuotes(cc.info.cell));
    return all.find((q) => {
      const targetFid = String((q.locator && q.locator.fileId) || q.fileId || cc.r.fileId);
      return passageKey(targetFid, q) === key;
    }) || all[0];
  }
  function authoringHelpers() {
    return { h, ic, t, M, TPL, when, bl, closeBtn, runnableRowCount };
  }
  function addChoiceChip(prefix) {
    const inp = document.getElementById(prefix + '-choice-in');
    if (!inp) return;
    const raw = inp.value || '';
    if (!raw.trim()) return;
    const curCol = prefix === 'eq' && S.T ? S.T.cols.find((x) => x.id === S.editQ) : null;
    const td = S.colTypeDraft[prefix] || {};
    const existing = Array.isArray(td.choices) ? td.choices : ((curCol && Array.isArray(curCol.choices)) ? curCol.choices : []);
    const next = AUTH.splitChoiceInput(raw, existing, M);
    S.colTypeDraft[prefix] = Object.assign({}, td, { choices: next, choiceInput: '' });
    delete S.drafts[prefix + '-choice-in'];
    S.focusAfter = '#' + prefix + '-choice-in';
    if (S.phase === 'setup') { renderSetup(); const el = document.getElementById(prefix + '-choice-in'); if (el) el.focus(); }
    else renderSide();
  }
  function removeChoiceChip(prefix, idx) {
    const curCol = prefix === 'eq' && S.T ? S.T.cols.find((x) => x.id === S.editQ) : null;
    const td = S.colTypeDraft[prefix] || {};
    const existing = Array.isArray(td.choices) ? td.choices.slice() : ((curCol && Array.isArray(curCol.choices)) ? curCol.choices.slice() : []);
    if (idx >= 0 && idx < existing.length) existing.splice(idx, 1);
    S.colTypeDraft[prefix] = Object.assign({}, td, { choices: existing });
    if (S.phase === 'setup') renderSetup();
    else renderSide();
  }
  async function improvePromptAction(prefix) {
    if (!S.ai.ready) { toast(t('panel.err.aiUnavailable')); return; }
    const nameEl = document.getElementById(prefix + '-name');
    const qEl = document.getElementById(prefix + '-q');
    const title = ((nameEl && nameEl.value) || '').trim();
    const draftPrompt = ((qEl && qEl.value) || '').trim();
    if (!draftPrompt && !title) { toast(t('panel.imp.needDraft')); return; }
    const curCol = prefix === 'eq' && S.T ? S.T.cols.find((x) => x.id === S.editQ) : null;
    const type = prefix === 'eq' ? ((curCol && curCol.type) || 'text') : ((document.getElementById('nc-type') || {}).value || 'text');
    const typeExtras = readTypeExtras(prefix, type, curCol);
    const tableInstructions = S.phase === 'setup' ? ((S.setup && S.setup.tableInstructions) || '') : ((S.T && S.T.meta && S.T.meta.tableInstructions) || '');
    const adv = readAdvFields(prefix, S.T ? S.T.cols : (S.setup ? S.setup.cols : []), curCol ? curCol.id : '__new__', curCol);
    const reqSeq = ++S.improveSeq;
    const reqPhase = S.phase;
    const reqTableId = S.T ? S.T.id : null;
    const reqEditQ = prefix === 'eq' ? S.editQ : null;
    const st = S.improveState[prefix] || {};
    S.improveState[prefix] = Object.assign({}, st, { loading: true });
    if (S.phase === 'setup') renderSetup(); else renderSide();
    const isSameContext = () => S.improveSeq === reqSeq
      && S.phase === reqPhase
      && (S.T ? S.T.id : null) === reqTableId
      && (prefix === 'eq' ? S.editQ === reqEditQ : (reqPhase === 'setup' ? !!(S.setup && (S.setup.adding || !S.setup.cols.length)) : !!S.addingCol));
    try {
      const res = await B.improvePrompt({
        title, prompt: draftPrompt || title, type,
        choices: typeExtras.choices, tableInstructions,
        outputLanguage: adv.outputLanguage, language: locale
      });
      if (!isSameContext()) return;
      const liveQEl = document.getElementById(prefix + '-q');
      const livePrompt = liveQEl ? liveQEl.value.trim() : draftPrompt;
      if (livePrompt !== draftPrompt) {
        S.improveState[prefix] = { loading: false };
        if (S.phase === 'setup') renderSetup(); else renderSide();
        return;
      }
      const improved = (res && res.prompt ? String(res.prompt) : '').trim().slice(0, M.LIMITS.prompt);
      if (improved) {
        S.improveState[prefix] = { loading: false, prevPrompt: draftPrompt, prevChoices: typeExtras.choices ? typeExtras.choices.slice() : null };
        if (prefix === 'nc') S.draftCol = Object.assign({}, S.draftCol || {}, { title, prompt: improved, type });
        else S.drafts['eq-q'] = improved;
        if (type === 'choice' && (!typeExtras.choices || !typeExtras.choices.length) && Array.isArray(res && res.suggestedChoices) && res.suggestedChoices.length) {
          S.colTypeDraft[prefix] = Object.assign({}, S.colTypeDraft[prefix] || {}, { choices: M.cleanChoices(res.suggestedChoices) });
        }
        toast(t('panel.imp.done'));
      } else {
        S.improveState[prefix] = { loading: false };
      }
    } catch (e) {
      if (!isSameContext()) return;
      S.improveState[prefix] = { loading: false };
      toast(errText(e));
    }
    if (S.phase === 'setup') renderSetup(); else renderSide();
  }
  function revertImproveAction(prefix) {
    const st = S.improveState[prefix];
    if (!st || st.prevPrompt == null) return;
    if (prefix === 'nc') {
      S.draftCol = Object.assign({}, S.draftCol || {}, { prompt: st.prevPrompt });
    } else {
      S.drafts['eq-q'] = st.prevPrompt;
    }
    if (st.prevChoices) {
      S.colTypeDraft[prefix] = Object.assign({}, S.colTypeDraft[prefix] || {}, { choices: st.prevChoices });
    }
    S.improveState[prefix] = {};
    if (S.phase === 'setup') renderSetup(); else renderSide();
  }
  async function saveTableInstructions() {
    if (!S.T) return;
    const raw = (($('#tbl-tinst') || {}).value ?? S.drafts['tbl-tinst'] ?? '');
    const clean = M.normTableInstructions(raw);
    S.T.meta = Object.assign({}, S.T.meta || {});
    if (clean) S.T.meta.tableInstructions = clean;
    else delete S.T.meta.tableInstructions;
    S.tableInstOpen = false;
    delete S.drafts['tbl-tinst'];
    await writeEntries({ meta: S.T.meta });
    render();
    toast(t('panel.tinst.saved'));
  }
  function clearManualCell() {
    const cc = curCell();
    if (!cc || !M.isManualCol(cc.c)) return;
    if (M.isExplicitLocked(cc.info.rv)) { toast(t('panel.lock.lockedHint')); return; }
    const oldVal = cc.info.d ? cc.info.d.text : '';
    const prev = cc.info.rv || {};
    const next = Object.assign({}, prev, {
      state: 'cleared',
      clearedAt: new Date().toISOString(),
      editSeq: S.seq || 0
    });
    delete next.value; delete next.note;
    const tid = S.T && S.T.id;
    delete S.drafts['ed-v'];
    delete S.drafts['ed-note'];
    writeRv(M.cellKey(cc.r.fileId, cc.c.id), next).then((ok) => {
      if (ok) recordAuditSafe(cc.r.fileId, cc.c.id, 'LAWYER_EDITED', oldVal, '', null, tid);
    });
    renderSide();
    if (S.viewMode === 'column' && cvApi.slotEl()) cvApi.slotEl().focus({ preventScroll: true });
  }
  function openGuided(inSetup) {
    S.guided = { goal: '', useSampleFiles: true, loading: false, error: '', items: [], tableInstructions: '', applyInst: true, inSetup: !!inSetup };
    if (inSetup) { S.drl = null; renderSetup(); }
    else { S.panel = 'guided'; renderTop(); renderSide(); }
  }
  async function runGuidedSuggest() {
    const g = S.guided;
    if (!g || g.loading) return;
    const goal = String((($('#guided-goal') || {}).value ?? g.goal) || '').trim();
    if (!goal) { toast(t('panel.guided.needGoal')); return; }
    if (!S.ai.ready) { toast(t('panel.err.aiUnavailable')); return; }
    g.goal = goal; g.loading = true; g.error = '';
    const seq = ++S.guidedSeq;
    if (g.inSetup) renderSetup(); else renderSide();
    try {
      const params = { goal, language: locale, maxColumns: 8 };
      if (g.useSampleFiles !== false) {
        const srcIds = g.inSetup && S.setup ? [...S.setup.sel] : (S.T ? S.T.rows.map((r) => r.fileId) : (S.fileList || []).map((f) => f.id));
        if (srcIds.length) params.sampleFileIds = srcIds.slice(0, 8);
      }
      const curCols = g.inSetup && S.setup ? S.setup.cols : (S.T ? S.T.cols : []);
      if (curCols.length) params.existingColumns = curCols.map((c) => ({ id: c.id, title: c.title }));
      const res = await B.suggestColumns(params);
      if (seq !== S.guidedSeq || !S.guided) return;
      g.tableInstructions = (res && res.tableInstructions) ? String(res.tableInstructions) : '';
      g.applyInst = !!g.tableInstructions;
      g.items = ((res && res.columns) || []).map((c, idx) => Object.assign({}, c, {
        id: c.id || ('sug_' + (idx + 1)),
        checked: true
      }));
      if (!g.items.length) g.error = t('panel.guided.empty');
    } catch (e) {
      if (seq !== S.guidedSeq || !S.guided) return;
      g.error = errText(e);
    } finally {
      if (seq === S.guidedSeq && S.guided) {
        g.loading = false;
        if (g.inSetup) renderSetup(); else renderSide();
      }
    }
  }
  async function guidedApply(dryRun) {
    const g = S.guided;
    if (!g) return;
    const picked = (g.items || []).filter((x) => x.checked && x.title.trim() && (x.type === 'manual' || x.prompt.trim()));
    if (!picked.length) return;
    if (g.inSetup && S.setup) {
      const merged = M.mergeTemplateColumns(S.setup.cols, picked);
      S.setup.cols = merged.cols;
      if (g.tableInstructions && g.applyInst !== false) {
        S.setup.tableInstructions = M.normTableInstructions(g.tableInstructions);
        S.setup.instOpen = true;
      }
      if (S.setup.tpl !== 'blank') S.setup.tpl = null;
      S.guided = null;
      if (merged.overLimit) toast(t('panel.err.limit.columns', { n: M.LIMITS.columns }));
      renderSetup();
      return;
    }
    if (!S.T) return;
    const merged = M.mergeTemplateColumns(S.T.cols, picked);
    if (!merged.added.length) { toast(t('panel.err.limit.columns', { n: M.LIMITS.columns })); return; }
    S.T.cols = merged.cols;
    const set = {};
    merged.added.forEach((col) => { set['col:' + col.id] = M.colEntry(col); });
    if (g.tableInstructions && g.applyInst !== false) {
      S.T.meta = Object.assign({}, S.T.meta || {}, { tableInstructions: M.normTableInstructions(g.tableInstructions) });
      set.meta = S.T.meta;
    }
    S.guided = null; S.panel = null;
    let targets = merged.added.reduce((out, c) => out.concat(M.columnTargets(c.id, ctx())), []);
    if (dryRun) targets = M.dryRunTargets(targets, ctx(), 10).sampleTargets;
    const optSnap = S.ai.ready && !M.isActiveRun(S.run) && targets.length ? beginOptimistic(targets, merged.added.length === 1 ? merged.added[0].title : null) : null;
    render();
    if (await writeEntries(set)) {
      if (optSnap && optSnap.cancelled) return;
      if (targets.length) startRun(targets, merged.added.length === 1 ? merged.added[0].title : null, null, optSnap);
      else if (optSnap) { rollbackOptimistic(optSnap); renderChrome(); }
    } else if (optSnap && !optSnap.cancelled) {
      rollbackOptimistic(optSnap);
      renderChrome();
    }
  }
  async function loadTeamTemplates() {
    S.tplLoading = true;
    if (S.panel === 'templates') renderSide();
    else if (S.phase === 'setup') renderSetup();
    try {
      const res = await B.listTemplates();
      S.teamTemplates = (res && Array.isArray(res.templates)) ? res.templates : [];
    } catch (e) {
      if (!(e && e.code === 'unknown_method')) S.teamTemplates = S.teamTemplates || [];
    } finally {
      S.tplLoading = false;
      if (S.panel === 'templates') renderSide();
      else if (S.phase === 'setup') renderSetup();
    }
  }
  function openTemplatesPanel(mode) {
    S.tplPanelMode = mode === 'save' ? 'save' : 'browse';
    S.tplDelId = null;
    if (S.tplPanelMode === 'save' && S.T) {
      S.tplDraft = { name: S.T.name || '', description: '', scope: 'team' };
    }
    S.panel = 'templates';
    renderTop();
    renderSide();
    loadTeamTemplates();
  }
  async function saveTemplateAction() {
    if (!S.T || S.tplBusy) return;
    const name = (($('#tpl-name') || {}).value ?? (S.tplDraft && S.tplDraft.name) ?? '').trim().slice(0, M.LIMITS.templateName);
    const description = (($('#tpl-desc') || {}).value ?? (S.tplDraft && S.tplDraft.description) ?? '').trim().slice(0, M.LIMITS.templateDesc);
    const scope = (S.tplDraft && S.tplDraft.scope) || 'team';
    if (!name) { toast(t('panel.tpl.needName')); return; }
    if (!S.T.cols.length) { toast(t('panel.tpl.needCols')); return; }
    S.tplBusy = true;
    renderSide();
    try {
      const columns = S.T.cols.map((c) => M.columnSpec(c));
      const tableInstructions = M.normTableInstructions(S.T.meta && S.T.meta.tableInstructions);
      const res = await B.saveTemplate({ name, description, scope, tableInstructions, columns });
      if (res && res.template) {
        S.teamTemplates = [res.template].concat(S.teamTemplates.filter((x) => x.id !== res.template.id));
      }
      S.tplPanelMode = 'browse';
      S.tplDraft = null;
      toast(t('panel.tpl.saved'));
    } catch (e) {
      toast(errText(e));
    } finally {
      S.tplBusy = false;
      renderSide();
    }
  }
  async function applyTemplateToTable(templateId) {
    if (!S.T || S.tplBusy) return;
    const tpl = S.teamTemplates.find((x) => x.id === templateId);
    if (!tpl) return;
    const merged = M.mergeTemplateColumns(S.T.cols, tpl.columns || []);
    if (!merged.added.length) { toast(t('panel.err.limit.columns', { n: M.LIMITS.columns })); return; }
    S.T.cols = merged.cols;
    const set = {};
    merged.added.forEach((c) => { set['col:' + c.id] = M.colEntry(c); });
    if (S.tplApplyInst !== false && tpl.tableInstructions) {
      S.T.meta = Object.assign({}, S.T.meta || {}, { tableInstructions: M.normTableInstructions(tpl.tableInstructions) });
      set.meta = S.T.meta;
    }
    S.panel = null;
    render();
    if (await writeEntries(set)) {
      toast(t('panel.tpl.applied', { n: merged.added.length }));
    }
  }
  async function deleteTemplateAction(templateId) {
    if (!templateId || S.tplBusy) return;
    S.tplBusy = true;
    try {
      await B.deleteTemplate(templateId);
      S.teamTemplates = S.teamTemplates.filter((x) => x.id !== templateId);
      if (S.setup && S.setup.teamTplId === templateId) S.setup.teamTplId = null;
      S.tplDelId = null;
      toast(t('panel.tpl.deleted'));
    } catch (e) {
      toast(errText(e));
    } finally {
      S.tplBusy = false;
      if (S.phase === 'setup') renderSetup(); else renderSide();
    }
  }

  function setupAddCol() {
    const title = ($('#nc-name').value || '').trim().slice(0, M.LIMITS.title);
    const type = $('#nc-type').value || 'text';
    const isManual = type === 'manual';
    const prompt = isManual ? '' : (($('#nc-q') || {}).value || '').trim().slice(0, M.LIMITS.prompt);
    if (!title || (!isManual && !prompt)) { toast(t('panel.err.colIncomplete')); return; }
    const typeExtras = readTypeExtras('nc', type, null);
    if (type === 'choice' && (!typeExtras.choices || !typeExtras.choices.length)) {
      toast(t('panel.choice.needOne'));
      return;
    }
    if (S.setup.cols.length >= M.LIMITS.columns) { toast(t('panel.err.limit.columns', { n: M.LIMITS.columns })); return; }
    const newId = M.newColumnId(S.setup.cols);
    const adv = isManual ? {} : readAdvFields('nc', S.setup.cols, newId, null);
    S.setup.cols.push(Object.assign({ id: newId, title, prompt, type, order: S.setup.cols.length }, typeExtras, adv));
    if (S.setup.tpl !== 'blank') S.setup.tpl = null;
    S.setup.adding = false; S.draftCol = null;
    delete S.draftAdv.nc; S.colTypeDraft.nc = {}; S.improveState.nc = {}; S.improveSeq++; S.advColOpen = false;
    renderSetup();
  }
  /** 宿主握手给的能力表（宿主升级后通常会变）：记下的「没有 ui.openSettings」只对同一份能力表有效 */
  function hostCaps() { return JSON.stringify((window.awd.context && window.awd.context.capabilities) || []); }
  /** 打开宿主设置里的扫描件识别（OCR）一项；宿主没有 ui.openSettings 时收起按钮，只留说明（film r2 #7） */
  async function openOcrSettings() {
    try { await window.awd.call('ui.openSettings', { section: 'ocr' }); }
    catch (e) {
      if (e && e.code === 'unknown_method') {
        S.noOpenSettings = true; if (grid) grid.setRows(S.rows); renderSide(); toast(t('panel.file.ocrHint'));
        try { window.awd.storage.set('noOpenSettings', { caps: hostCaps() }).then(null, () => {}); } catch (x) { /* 存不下就只管这次 */ }
      }
      else toast(errText(e));
    }
  }
  async function signIn() {
    try {
      const res = await B.signIn();
      if (res && res.connected) { await refreshAi(); render(); }
    } catch (e) { toast(errText(e)); }
  }
  function menuAct(el) {
    const d = el.dataset; const m = S.menu;
    if (d.m === 'sort') { S.ui.sort = { col: m.col, dir: d.dir }; closeMenu(); saveView(); return renderGridRows(); }
    if (d.m === 'clearVf') { delete S.ui.filters[m.col]; closeMenu(); saveView(); renderGridRows(); return; }
    if (d.m === 'colView') { const cid = m.col; closeMenu(); if (CV) CV.enter(cvApi, cid); return; }
    if (d.m === 'editQ' || d.m === 'editQ2') {
      const col = d.m === 'editQ' ? m.col : S.sel && S.sel.col;
      const curCol = S.T.cols.find((x) => x.id === col);
      closeMenu(); S.panel = 'questions'; S.editQ = col; S.drafts = {};
      delete S.draftAdv.eq; S.advColOpen = false;
      S.colTypeDraft.eq = curCol ? {
        choices: Array.isArray(curCol.choices) ? curCol.choices.slice() : [],
        dateFormat: curCol.dateFormat || 'iso',
        amountFormat: curCol.amountFormat || 'original'
      } : {};
      S.improveState.eq = {}; S.improveSeq++;
      S.focusAfter = curCol && M.isManualCol(curCol) ? '#eq-name' : '#eq-q';
      renderTop(); return renderSide();
    }
    if (d.m === 'saveTemplate') { closeMenu(); return openTemplatesPanel('save'); }
    if (d.m === 'browseTemplates') { closeMenu(); return openTemplatesPanel('browse'); }
    if (d.m === 'rerunCol') { closeMenu(); return rerunCol(m.col, false); }
    if (d.m === 'dryRunCol') { closeMenu(); return rerunCol(m.col, true); }
    if (d.m === 'move') { closeMenu(); return moveCol(m.col, +d.d); }
    if (d.m === 'del') { closeMenu(); return delCol(m.col); }
    if (d.m === 'ddReport') { closeMenu(); S.panel = 'ddReport'; S.ddResult = null; S.ddLang = S.ddLang || (isZh() ? 'zh-CN' : 'en-US'); renderTop(); return renderSide(); }
    if (d.m === 'notifyOpen' || d.m === 'notifyRead') return openNotification(d.id, d.m === 'notifyOpen');
    if (d.m === 'notifyRefresh' || d.m === 'notifyMore') return loadNotifications(d.m === 'notifyMore');
    if (d.m === 'auditExport') { closeMenu(); return exportAudit(d.f); }
    if (d.m === 'ex') { closeMenu(); return exportAs(d.f, !!d.filtered); }
    if (d.m === 'table') { closeMenu(); if (!S.T || d.id !== S.T.id) openTable(d.id).catch((e) => toast(errText(e))); return; }
    if (d.m === 'newTable') { closeMenu(); return openSetup(null); }
    if (d.m === 'rename') { closeMenu(); S.renaming = true; S.drafts = {}; return renderTop(); }
    if (d.m === 'rerunRow') { closeMenu(); const cc = curCell(); if (cc) rerunRow(cc.r.fileId); return; }
    if (d.m === 'af') { S.ui.assignee = d.v || 'all'; closeMenu(); const w = $('.grid-wrap'); if (w) w.scrollTop = 0; renderGridRows(); renderCount(); return; }
    if (d.m === 'setRowAssign') { const row = m.row; closeMenu(); return assignRowsAction([row], d.uid ? Number(d.uid) : null); }
    if (d.m === 'setBatchAssign') { closeMenu(); return assignRowsAction([...S.selRows], d.uid ? Number(d.uid) : null); }
  }
  document.addEventListener('change', (e) => {
    const el = e.target; const d = el.dataset || {};
    if (CV && CV.handleChange(cvApi, el, d)) return;
    if (d.selrow != null) {
      if (el.checked) S.selRows.add(String(d.selrow)); else S.selRows.delete(String(d.selrow));
      renderBatchBar(); return;
    }
    if (d.cellrisk != null) return setCellRisk(el.value);
    if (d.excomments != null) { S.exportIncludeComments = !!el.checked; return; }
    if (d.exaudit != null) { S.exportIncludeAudit = !!el.checked; return; }
    if (d.mention != null) {
      const member = S.members.find(m => String(m.userId) === el.value); const input = $('#cm-body');
      if (member && input) { input.value += '@[' + member.displayName + '](' + member.userId + ') '; S.drafts['cm-body'] = input.value; input.focus(); }
      el.value = ''; return;
    }
    if (d.shcol != null) {
      if (!S.shareDraft) S.shareDraft = defaultShareDraft();
      if (el.checked) S.shareDraft.cols.add(d.shcol); else S.shareDraft.cols.delete(d.shcol);
      return;
    }
    if (d.shexp != null) { if (!S.shareDraft) S.shareDraft = defaultShareDraft(); S.shareDraft.expiresInDays = Number(el.value) || 7; return; }
    if (d.shopt != null) { if (!S.shareDraft) S.shareDraft = defaultShareDraft(); S.shareDraft[d.shopt] = !!el.checked; return; }
    if (d.fv != null && S.menu) {
      const cid = S.menu.col; const set = new Set(S.ui.filters[cid] || []);
      if (el.checked) set.add(d.fv); else set.delete(d.fv);
      if (set.size) S.ui.filters[cid] = [...set]; else delete S.ui.filters[cid];
      saveView(); renderGridRows(); renderMenu(); grid && grid.refreshHead(); return;
    }
    if (d.folder != null) return toggleFolder(d.folder, el.checked);
    if (d.dep) {
      const prefix = d.dep;
      const deps = [...document.querySelectorAll('input[data-dep="' + prefix + '"]:checked')].map((b) => b.value);
      S.draftAdv[prefix] = Object.assign({}, S.draftAdv[prefix] || {}, { deps });
      return;
    }
    if (el.id === 'eq-pb' || el.id === 'nc-pb') {
      const prefix = el.id === 'eq-pb' ? 'eq' : 'nc';
      S.draftAdv[prefix] = Object.assign({}, S.draftAdv[prefix] || {}, { pb: el.value });
      return;
    }
    if (el.id === 'eq-lang' || el.id === 'nc-lang') {
      const prefix = el.id === 'eq-lang' ? 'eq' : 'nc';
      S.draftAdv[prefix] = Object.assign({}, S.draftAdv[prefix] || {}, { outputLanguage: el.value });
      return S.phase === 'setup' ? renderSetup() : renderSide();
    }
    if (d.guidedsample != null && S.guided) { S.guided.useSampleFiles = !!el.checked; return; }
    if (d.guidedinst != null && S.guided) { S.guided.applyInst = !!el.checked; return; }
    if (d.guidedcheck != null && S.guided) { const item = S.guided.items[+d.guidedcheck]; if (item) item.checked = el.checked; return S.guided.inSetup ? renderSetup() : renderSide(); }
    if (d.guidedtype != null && S.guided) { const item = S.guided.items[+d.guidedtype]; if (item) { item.type = el.value; if (S.guided.inSetup) renderSetup(); else renderSide(); } return; }
    if (d.tplapplyinst != null) { S.tplApplyInst = !!el.checked; return; }
    if (d.grpsel != null) { if (el.checked) S.grpSel.add(d.grpsel); else S.grpSel.delete(d.grpsel); return renderSide(); }
    if (el.id === 'drl-file' && S.drl) { S.drl.selectedFileId = String(el.value || ''); return; }
    if (d.drlcheck != null && S.drl) { const item = S.drl.items[+d.drlcheck]; if (item) item.checked = el.checked; return S.drl.inSetup ? renderSetup() : renderSide(); }
    if (d.drltype != null && S.drl) { const item = S.drl.items[+d.drltype]; if (item) item.type = el.value; return; }
    if (el.id === 'drl-upload' && el.files && el.files.length) { const fs = Array.from(el.files); el.value = ''; return drlParseLocalFiles(fs); }
    if (d.addfile != null) { if (el.checked) S.addSel.add(d.addfile); else S.addSel.delete(d.addfile); return renderSide(); }
    if (d.batchoverride != null) { S.batchOverride = !!el.checked; return renderSide(); }
    if (d.sall != null) { S.setup.sel = el.checked ? new Set(S.fileList.map((f) => f.id)) : new Set(); return renderSetup(); }
    if (d.sgroup != null) {
      setupGroups().forEach(([g, ids]) => { if (g === d.sgroup) ids.forEach((id) => { if (el.checked) S.setup.sel.add(id); else S.setup.sel.delete(id); }); });
      return renderSetup();
    }
    if (el.id === 'nc-type') {
      S.draftCol = Object.assign(S.draftCol || {}, { type: el.value });
      return S.phase === 'setup' ? renderSetup() : renderSide();
    }
  });
  document.addEventListener('input', (e) => {
    const el = e.target;
    if (el.id === 'search') {
      S.ui.search = el.value;
      const w = $('.grid-wrap'); if (w) w.scrollTop = 0;
      renderGridRows(); return;
    }
    if (el.id === 'grp-search') { S.grpSearch = el.value; S.grpLimit = 100; renderSide(); return; }
    if (DRAFT_IDS.indexOf(el.id) >= 0) S.drafts[el.id] = el.value;
    if (el.dataset && el.dataset.drltitle != null && S.drl) { const item = S.drl.items[+el.dataset.drltitle]; if (item) item.title = el.value; }
    if (el.dataset && el.dataset.drlprompt != null && S.drl) { const item = S.drl.items[+el.dataset.drlprompt]; if (item) item.prompt = el.value; }
    if (el.dataset && el.dataset.guidedtitle != null && S.guided) { const item = S.guided.items[+el.dataset.guidedtitle]; if (item) item.title = el.value; }
    if (el.dataset && el.dataset.guidedprompt != null && S.guided) { const item = S.guided.items[+el.dataset.guidedprompt]; if (item) item.prompt = el.value; }
    if (el.id === 'guided-goal' && S.guided) S.guided.goal = el.value;
    if (el.id === 'setup-tinst' && S.setup) { S.setup.tableInstructions = el.value; renderSetupFoot(); }
    if (el.id === 'nc-choice-in' || el.id === 'eq-choice-in') {
      const prefix = el.id.slice(0, 2);
      S.colTypeDraft[prefix] = Object.assign({}, S.colTypeDraft[prefix] || {}, { choiceInput: el.value });
    }
    if (el.id === 'nc-lang-custom' || el.id === 'eq-lang-custom') {
      const prefix = el.id.slice(0, 2);
      S.draftAdv[prefix] = Object.assign({}, S.draftAdv[prefix] || {}, { outputLanguage: el.value });
    }
    if (el.id === 'tpl-name') S.tplDraft = Object.assign({ name: '', description: '', scope: 'team' }, S.tplDraft || {}, { name: el.value });
    if (el.id === 'tpl-desc') S.tplDraft = Object.assign({ name: '', description: '', scope: 'team' }, S.tplDraft || {}, { description: el.value });
    if (el.id === 'ed-v') fitRows(el);
    if (el.id === 'nc-name' || el.id === 'nc-q') S.draftCol = Object.assign(S.draftCol || {}, { title: ($('#nc-name') || {}).value, prompt: (($('#nc-q') || {}).value || '') });
  });
  document.addEventListener('keydown', (e) => {
    const typing = isTyping();
    if (e.key === 'Escape') {
      if (S.menu) { closeMenu(); return; }
      if (S.editing) { S.editing = false; S.draftShort = null; renderSide(); return S.viewMode === 'column' ? (cvApi.slotEl() && cvApi.slotEl().focus({ preventScroll: true })) : focusGrid(); }
      if (S.editQ) { S.editQ = null; return renderSide(); }
      if (S.addingCol && S.panel === 'questions') { S.addingCol = false; S.focusAfter = '[data-act="addColOpen"]'; return renderSide(); }
      if (S.renaming) { S.renaming = false; return renderTop(); }
      if (S.panel) { S.panel = null; renderTop(); renderSide(); return focusGrid(); }
      if (CV && CV.handleKeydown(cvApi, e)) return;
      return;
    }
    if ((e.target.id === 'nc-choice-in' || e.target.id === 'eq-choice-in') && e.key === 'Enter') {
      e.preventDefault();
      return addChoiceChip(e.target.id.slice(0, 2));
    }
    if (e.target.id === 'guided-goal' && e.key === 'Enter' && (e.metaKey || e.ctrlKey)) { e.preventDefault(); return runGuidedSuggest(); }
    if (e.target.id === 'rename' && e.key === 'Enter') { e.preventDefault(); return renameTable(e.target.value); }
    if ((S.editing || (e.target && (e.target.id === 'ed-v' || e.target.id === 'ed-note'))) && e.key === 'Enter' && (e.metaKey || e.ctrlKey)) { e.preventDefault(); return saveEdit(); }
    if (e.target.id === 'ask-q' && e.key === 'Enter' && (e.metaKey || e.ctrlKey)) { e.preventDefault(); return submitAsk(); }
    if (e.target.id === 'batch-q' && e.key === 'Enter' && (e.metaKey || e.ctrlKey)) { e.preventDefault(); return submitBatchPreview(); }
    if (CV && CV.handleKeydown(cvApi, e)) return;
    if (typing || S.phase !== 'grid' || e.metaKey || e.ctrlKey || e.altKey) return;
    if (e.target.closest && e.target.closest('#menu')) return;
    const k = e.key;
    if (k === 'ArrowDown') { e.preventDefault(); return move(1, 0); }
    if (k === 'ArrowUp') { e.preventDefault(); return move(-1, 0); }
    if (k === 'ArrowRight') { e.preventDefault(); return move(0, 1); }
    if (k === 'ArrowLeft') { e.preventDefault(); return move(0, -1); }
    if (!S.sel) return;
    if (e.target.tagName === 'BUTTON' && !e.target.classList.contains('cell') && (k === 'Enter' || k === ' ')) return;
    if (k === 'Enter') { e.preventDefault(); if (S.panel !== 'cell') { S.panel = 'cell'; renderTop(); renderSide(); return ensureColVisible(S.sel.col); } return confirmCell(true); }
    if (k === ' ') { e.preventDefault(); S.panel = S.panel === 'cell' ? null : 'cell'; renderTop(); renderSide(); return ensureColVisible(S.sel.col); }
    if (k === 'e' || k === 'E') { e.preventDefault(); const cc = curCell(); if (cc && M.isExplicitLocked(cc.info.rv)) { toast(t('panel.lock.lockedHint')); return; } if (canReview(cc) || (cc && (cc.info.kind === 'answer' || cc.info.kind === 'manualEmpty'))) { S.panel = 'cell'; S.cellTab = 'details'; S.editing = !M.isManualCol(cc.c); S.drafts = {}; S.focusAfter = cc.c.type === 'yesno' ? '#ed-note' : '#ed-v'; renderSide(); } return; }
    if (k === 'r' || k === 'R') { e.preventDefault(); return rerunCell(); }
    if (k === 'o' || k === 'O') { const cc = curCell(); const q = cc && cc.info.cell && cc.info.cell.quotes && cc.info.cell.quotes[0]; if (q) openInDoc(q); }
  });
  document.addEventListener('focusout', (e) => {
    if (e.target.id === 'rename' && S.renaming) setTimeout(() => { if (S.renaming && e.target.isConnected && document.activeElement !== e.target) renameTable(e.target.value); }, 0);
  });
  // 修改框的「保存」「取消」与是 / 否三段：按下鼠标时焦点留在输入框里，输入框不失焦、版面不变，松开时还在按钮上（film r2 #12）
  document.addEventListener('mousedown', (e) => {
    if (e.button === 0 && e.target.closest && e.target.closest('.edit-box .edit-acts button, .edit-box .seg button, .manual-editor .edit-acts button')) e.preventDefault();
  });
  // 拖右侧栏左缘改宽；拖列头右缘改列宽（存 view.widths）
  document.addEventListener('pointerdown', (e) => {
    const sg = e.target.closest('[data-sidegrip]');
    const cg = e.target.closest('[data-grip]');
    if (!sg && !cg) return;
    e.preventDefault();
    const rtl = document.documentElement.dir === 'rtl';
    const startX = e.clientX;
    if (sg) {
      const side = sg.parentElement; const startW = S.panelW;
      sg.classList.add('drag');
      const mv = (ev) => { S.panelW = Math.max(340, Math.min(560, startW + (rtl ? 1 : -1) * (ev.clientX - startX))); side.style.setProperty('--side-w', S.panelW + 'px'); };
      const up = () => { sg.classList.remove('drag'); removeEventListener('pointermove', mv); removeEventListener('pointerup', up); };
      addEventListener('pointermove', mv); addEventListener('pointerup', up);
      return;
    }
    const id = cg.dataset.grip;
    const col = grid && grid.table.querySelector('col[data-col="' + cssEsc(id) + '"]');
    if (!col) return;
    const startW = parseFloat(col.style.width) || 220;
    const startT = parseFloat(grid.table.style.width) || 0;
    const mv = (ev) => {
      const w = Math.max(110, Math.min(560, startW + (rtl ? -1 : 1) * (ev.clientX - startX)));
      col.style.width = w + 'px';
      if (startT) grid.table.style.width = (startT - startW + w) + 'px';
    };
    const up = () => {
      removeEventListener('pointermove', mv); removeEventListener('pointerup', up);
      const widths = Object.assign({}, (S.T.view && S.T.view.widths) || {});
      widths[id] = Math.round(parseFloat(col.style.width));
      S.T.view = Object.assign({}, S.T.view || {}, { widths });
      saveView();
    };
    addEventListener('pointermove', mv); addEventListener('pointerup', up);
  });
  addEventListener('resize', () => {
    if (S.menu) renderMenu();
    // 跨过窄屏断点时文件列变宽变窄，表宽跟着重算
    clearTimeout(onResizeTimer); onResizeTimer = setTimeout(() => { if (grid && S.phase === 'grid') grid.refreshHead(); }, 150);
  });

  const cvApi = {
    M, UI: window.AWD_TR_UI, S, t, ctx,
    get grid() { return grid; },
    slotEl: () => $('.cv-slot'),
    storageGet: (k) => window.awd.storage.get(k),
    storageSet: (k, v) => window.awd.storage.set(k, v),
    renderCount, renderSide, focusGrid, ensureColVisible, keepFocus, isTyping, toast, curCell,
    writeRv, recordAuditSafe, editBox, openInDoc, passageKey, prettyFolder, fileTag, fileCls,
    renderManualCellBody: (cc) => AUTH.renderManualCellBody(cc, draft, { h, t, M }),
    ensurePassage(fileId, q, key) {
      let p = S.passages.get(key);
      if (!p) { p = { state: 'loading' }; S.passages.set(key, p); fetchPassage(fileId, q, key); }
      return p;
    },
    applyVerificationClass() {
      const w = $('.grid-wrap');
      if (w) w.classList.toggle('tr-verify-heat', !!S.showVerification);
    },
    syncBodyMode() {
      const w = $('.grid-wrap'); const slot = $('.cv-slot');
      const colMode = S.viewMode === 'column';
      if (w) w.hidden = colMode;
      if (slot) slot.hidden = !colMode;
    }
  };

  start().catch((e) => { S.phase = 'message'; S.fatal = errText(e); render(); });
  // 测试与截图用的只读窗口：不改状态
  window.__TR_STATE__ = S;
})();
