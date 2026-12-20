// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Column View（单列连续审阅）与 Show Verification（核验热图视图）模块。
// 独立于主网格渲染，与 panel.js 仅通过最小契约协作，降低并行改动冲突面。
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_TR_COLVIEW = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  /** 格子在「显示核验状态」热图下的语义类（与红/黄/绿风险旗标严格正交） */
  function verifyClass(info) {
    if (!info || info.kind !== 'answer') return '';
    if (info.cat === 'confirmed') return 'vh-verified';
    if (info.cat === 'edited') return 'vh-edited';
    if (info.cat === 'check') return 'vh-check';
    if (info.cat === 'todo' || info.cat === 'none' || info.cat === 'stale') return 'vh-unverified';
    return '';
  }

  /** 是否为当前列可核验但尚未核验的格（律师确认或修改或显式锁定后即退出待核验；人工列空白格也视为待处理） */
  function isUnverified(info) {
    if (!info || info.locked) return false;
    if (info.kind === 'manualEmpty') return true;
    return info.kind === 'answer' && info.cat !== 'confirmed' && info.cat !== 'edited';
  }

  function isVerified(info) {
    return !!(info && info.kind === 'answer' && (info.cat === 'confirmed' || info.cat === 'edited'));
  }

  /** 单列列表项的状态标签（textKey + CSS class） */
  function statusBadge(info) {
    if (!info) return { key: 'panel.cc.pending', cls: 'mute' };
    if (info.kind === 'rowmsg') return { key: 'panel.fc.bad', cls: 'warn' };
    if (info.kind === 'manualEmpty') return { key: 'panel.type.manual', cls: 'mute' };
    if (info.kind === 'running' || info.kind === 'queued' || info.kind === 'notRun') return { key: 'panel.cc.pending', cls: 'mute' };
    if (info.kind === 'depSkipped') return { key: 'panel.v.depSkipped', cls: 'mute' };
    if (info.kind === 'notReached') return { key: info.failed ? 'panel.v.notRead' : 'panel.v.notReached', cls: 'warn' };
    if (info.cat === 'confirmed') return { key: 'panel.cc.confirmed', cls: 'ok' };
    if (info.cat === 'edited') return { key: 'panel.cc.edited', cls: 'ed' };
    if (info.cat === 'check') return { key: 'panel.cc.check', cls: 'warn' };
    if (info.cat === 'none') return { key: 'panel.cc.none', cls: 'mute' };
    if (info.cat === 'stale') return { key: 'panel.cc.stale', cls: 'mute' };
    return { key: 'panel.cc.todo', cls: 'mute' };
  }

  /** 读取当前选定的列（若无则回退选中格的列或第一列） */
  function activeCol(api) {
    const T = api.S.T;
    if (!T || !T.cols || !T.cols.length) return null;
    const want = api.S.colViewColId || (api.S.sel && api.S.sel.col) || T.cols[0].id;
    const hit = T.cols.find((c) => c.id === want);
    if (hit) {
      api.S.colViewColId = hit.id;
      return hit;
    }
    api.S.colViewColId = T.cols[0].id;
    return T.cols[0];
  }

  /** 构造当前列在当前筛选与文件夹顺序下的所有行信息 */
  function columnEntries(api, col) {
    if (!col) return [];
    const M = api.M;
    const c = api.ctx();
    const rows = api.S.rows || [];
    return rows.map((row) => {
      const fs = M.fileState(row, c);
      const info = M.cellInfo(row, col, c, api.t, fs);
      return { row, fs, info };
    });
  }

  /** 应用左栏快捷筛选（全部 / 仅待核验 / 需核对） */
  function filterEntries(entries, filter) {
    if (filter === 'unverified') return entries.filter((e) => isUnverified(e.info));
    if (filter === 'check') return entries.filter((e) => e.info.kind === 'answer' && e.info.cat === 'check');
    return entries;
  }

  /** 查找当前行之后的下一条待核验文档（到底后从头回绕） */
  function findNextUnverified(entries, currentFileId, excludeCurrent) {
    if (!entries.length) return null;
    const curIdx = currentFileId != null ? entries.findIndex((e) => e.row.fileId === currentFileId) : -1;
    const start = curIdx >= 0 ? curIdx + 1 : 0;
    for (let step = 0; step < entries.length; step++) {
      const idx = (start + step) % entries.length;
      const e = entries[idx];
      if (excludeCurrent && e.row.fileId === currentFileId) continue;
      if (isUnverified(e.info)) return e.row.fileId;
    }
    return null;
  }

  /** 渲染计数行工具栏中的视图切换（表格视图 / 单列审阅）与「显示核验状态」开关 */
  function renderToolbarControls(api) {
    const { h, ic } = api.UI;
    const t = api.t;
    const S = api.S;
    const isCol = S.viewMode === 'column';
    const heatOn = !!S.showVerification;
    return h('span', { class: 'tr-view-ctl' },
      h('span', { class: 'view-seg', attrs: { role: 'group', 'aria-label': t('panel.view.switcher') } },
        h('button', {
          class: !isCol ? 'on' : '',
          data: { viewmode: 'grid' },
          attrs: { type: 'button', 'aria-pressed': String(!isCol) }
        }, ic('grid', 'sm'), h('span', { text: t('panel.view.grid') })),
        h('button', {
          class: isCol ? 'on' : '',
          data: { viewmode: 'column' },
          attrs: { type: 'button', 'aria-pressed': String(isCol) }
        }, ic('columns', 'sm'), h('span', { text: t('panel.view.column') }))),
      !isCol ? h('button', {
        class: 'verify-toggle' + (heatOn ? ' on' : ''),
        data: { act: 'toggleVerification' },
        title: t('panel.verify.toggleTip'),
        attrs: { type: 'button', 'aria-pressed': String(heatOn) }
      }, h('i', { class: 'vt-dot', attrs: { 'aria-hidden': 'true' } }),
        h('span', { class: 'vt-lbl', text: t('panel.verify.toggle') })) : null);
  }

  /** 读取并恢复「显示核验状态」开关的持久化偏好 */
  async function loadVerificationPref(api) {
    const S = api.S;
    const tid = S.T && S.T.id;
    try {
      if (tid) {
        const perTable = await api.storageGet('showVerification:' + tid);
        if (typeof perTable === 'boolean') { S.showVerification = perTable; return; }
      }
      const globalPref = await api.storageGet('showVerification');
      if (typeof globalPref === 'boolean') S.showVerification = globalPref;
    } catch (e) { /* 存储不可用时沿用当前状态 */ }
  }

  function saveVerificationPref(api) {
    const S = api.S;
    const val = !!S.showVerification;
    try {
      api.storageSet('showVerification', val);
      if (S.T && S.T.id) api.storageSet('showVerification:' + S.T.id, val);
    } catch (e) { /* 静默降级 */ }
  }

  function toggleVerification(api) {
    api.S.showVerification = !api.S.showVerification;
    saveVerificationPref(api);
    api.applyVerificationClass();
    api.renderCount();
    if (api.S.viewMode === 'column') render(api);
  }

  /** 进入单列审阅模式 */
  function enter(api, colId) {
    const S = api.S;
    if (!S.T || !S.T.cols.length) return;
    S.viewMode = 'column';
    S.colViewColId = colId || S.colViewColId || (S.sel && S.sel.col) || S.T.cols[0].id;
    if (!S.colViewFilter) S.colViewFilter = 'all';
    if (S.panel === 'cell') S.panel = null;
    S.editing = false; S.draftShort = null; S.drafts = {};
    const col = activeCol(api);
    const all = columnEntries(api, col);
    const visible = filterEntries(all, S.colViewFilter);
    const curRow = S.sel && visible.some((e) => e.row.fileId === S.sel.row) ? S.sel.row : null;
    const pick = curRow || findNextUnverified(visible, null, false) || (visible[0] && visible[0].row.fileId) || (all[0] && all[0].row.fileId) || null;
    if (pick && col) S.sel = { row: pick, col: col.id };
    api.syncBodyMode();
    api.renderCount();
    api.renderSide();
    render(api);
    focusColumnView(api);
  }

  /** 返回表格视图，保持当前选中格并销毁单列 DOM（避免隐藏的 #ed-v/#ed-note 干扰表格侧栏编辑） */
  function exit(api) {
    const S = api.S;
    if (S.viewMode === 'grid') return;
    S.viewMode = 'grid';
    S.editing = false; S.draftShort = null; S.drafts = {};
    const slot = api.slotEl();
    if (slot) slot.textContent = '';
    api.syncBodyMode();
    api.renderCount();
    if (api.grid) {
      api.grid.refreshBody();
      if (S.sel) {
        const idx = S.rows.findIndex((r) => r.fileId === S.sel.row);
        if (idx >= 0) api.grid.ensureRowVisible(idx);
        api.ensureColVisible(S.sel.col, S.sel.row);
      }
    }
    api.focusGrid();
  }

  function focusColumnView(api) {
    const slot = api.slotEl();
    if (slot && document.activeElement !== slot && !api.isTyping()) slot.focus({ preventScroll: true });
  }

  /** 选中单列审阅中的某一行 */
  function selectRow(api, fileId, scrollList) {
    const col = activeCol(api);
    if (!col || !fileId) return;
    const changed = !api.S.sel || api.S.sel.row !== String(fileId) || api.S.sel.col !== col.id;
    api.S.sel = { row: String(fileId), col: col.id };
    if (changed) {
      api.S.editing = false;
      api.S.draftShort = null;
      api.S.drafts = {};
    }
    if (api.S.panel === 'cell') {
      api.S.panel = null;
      api.renderSide();
    }
    render(api, { scrollActive: !!scrollList });
  }

  /** 在单列审阅中上下移动 */
  function moveRow(api, delta) {
    const col = activeCol(api);
    if (!col) return;
    const all = columnEntries(api, col);
    const visible = filterEntries(all, api.S.colViewFilter || 'all');
    if (!visible.length) return;
    const curId = api.S.sel && api.S.sel.row;
    let idx = visible.findIndex((e) => e.row.fileId === curId);
    if (idx < 0) idx = 0;
    else idx = Math.max(0, Math.min(visible.length - 1, idx + delta));
    selectRow(api, visible[idx].row.fileId, true);
  }

  /** 跳到下一条待核验文档 */
  function jumpNextUnverified(api) {
    const col = activeCol(api);
    if (!col) return false;
    const all = columnEntries(api, col);
    const curId = api.S.sel && api.S.sel.row;
    const visible = filterEntries(all, api.S.colViewFilter || 'all');
    let nextId = findNextUnverified(visible, curId, true);
    if (!nextId && api.S.colViewFilter !== 'all') {
      nextId = findNextUnverified(all, curId, true);
      if (nextId) api.S.colViewFilter = 'all';
    }
    if (!nextId) {
      // 检查当前这一条本身是否就是唯一的待核验项（此时绝不误报“本列已全部核验”）
      const selfUnv = findNextUnverified(all, null, false);
      if (selfUnv && selfUnv !== curId) {
        api.S.colViewFilter = 'all';
        selectRow(api, selfUnv, true);
        return true;
      }
      if (selfUnv && selfUnv === curId) {
        render(api, { scrollActive: true });
        return false;
      }
      api.toast(api.t('panel.colView.allDone'));
      return false;
    }
    selectRow(api, nextId, true);
    return true;
  }

  /**
   * 确认当前格并立刻跳到下一条待核验文档。
   * 严格保留当前有效值（含 batchValue / batchShort / batchNote），绝不清空 AI 批量归类值（P0-6）。
   */
  function confirmAndAdvance(api) {
    const S = api.S;
    const M = api.M;
    const col = activeCol(api);
    if (!col) return;
    const all = columnEntries(api, col);
    const visible = filterEntries(all, S.colViewFilter || 'all');
    const curId = S.sel && S.sel.row;
    const curEntry = visible.find((e) => e.row.fileId === curId);
    // 空态或当前选中行不在可见列表中时，绝不确认不可见的旧单元格
    if (!curEntry) return;

    // 预先算好下一条待核验文档（在状态改变前基于当前位置寻找，避免过滤列表变化导致漏跳）
    const nextInVisible = findNextUnverified(visible, curId, true);
    const nextInAll = nextInVisible || findNextUnverified(all, curId, true);

    if (curEntry) {
      const { row, info } = curEntry;
      if (M.isExplicitLocked(info.rv)) {
        if (nextInAll) { selectRow(api, nextInAll, true); return; }
        api.toast(api.t('panel.lock.lockedHint'));
        return;
      }
      if (M.isManualCol(col) && info.kind === 'manualEmpty') {
        const el = api.slotEl() && api.slotEl().querySelector('#ed-v');
        if (el) el.focus();
        return;
      }
      const confirmable = info.kind === 'answer' && (!!info.cell || info.batchEdited) && !info.locked;
      if (confirmable) {
        const prev = info.rv || {};
        const hasBatch = prev.batchValue != null || prev.batchShort != null;
        const next = Object.assign({}, prev, {
          state: 'confirmed',
          at: new Date().toISOString(),
          aiSeq: (info.cell && info.cell.seq) || 0,
          aiHash: info.cell ? M.answerHash(info.cell) : (prev.aiHash || ''),
          scopeSeq: row.scopeSeq || 0
        });
        if (hasBatch) {
          // 冻结当前展示的批量归类结果及其来源，绝不清空 batchValue 回退到旧 AI 原抽取（与 panel.js:confirmCell 严格对齐）
          if (col.type === 'yesno' && prev.batchShort != null) next.confirmedShort = prev.batchShort;
          if (prev.batchValue != null) next.confirmedValue = prev.batchValue;
          next.confirmedFrom = 'batch';
          if (prev.batch && prev.batch.batchId) next.confirmedBatchId = prev.batch.batchId;
        }
        // 严禁删除 prev.batchValue / prev.batchShort / prev.batchNote：确认的是律师眼前看到的有效值
        const tid = S.T && S.T.id;
        const fileId = row.fileId;
        const colId = col.id;
        const persistedText = M.display(info.cell, col, next, api.t).text;
        api.writeRv(M.cellKey(fileId, colId), next).then((ok) => {
          if (ok) api.recordAuditSafe(fileId, colId, 'LAWYER_CONFIRMED', null, persistedText, null, tid);
        });
      }
    }

    if (nextInAll) {
      if (!nextInVisible && S.colViewFilter === 'check') S.colViewFilter = 'unverified';
      S.sel = { row: nextInAll, col: col.id };
      S.editing = false;
      S.draftShort = null;
      S.drafts = {};
      render(api, { scrollActive: true });
    } else {
      S.editing = false;
      S.draftShort = null;
      S.drafts = {};
      render(api);
      api.toast(api.t('panel.colView.allDone'));
    }
  }

  /** 渲染单列审阅中的单处出处（含文件组成员标识徽章与「在原文中打开」） */
  function renderSourceBlock(api, row, q, struck, related) {
    const { h, ic } = api.UI;
    const M = api.M;
    const t = api.t;
    const loc = q.locator || {};
    const targetFid = String(loc.fileId || q.fileId || row.fileId);
    const key = api.passageKey(targetFid, q);
    const p = api.ensurePassage(targetFid, q, key);
    const targetFile = api.S.files.get(targetFid);
    const isGroup = M.isGroupRow(row);
    const memberName = (isGroup || targetFid !== String(row.fileId))
      ? (q.fileName || loc.fileName || (targetFile && targetFile.name) || '')
      : '';
    const label = struck ? t('panel.src.old') : related ? t('panel.src.related') : '';
    const where = p.state === 'ok' ? M.clauseLabel(p.data) : (loc.page ? { page: loc.page } : '');
    const whereText = M.whereText(where, t);
    const para = h('p', { class: 'passage' });
    const targetPath = (targetFile && targetFile.path) || (targetFid === row.fileId ? M.fileLabel(row, api.ctx()).path : '');
    const pdf = loc.type === 'pdf' || M.extOf(targetPath) === 'pdf';
    if (p.state === 'ok') {
      const c = M.passageParts(p.data, pdf);
      if (c.before) para.append((c.cutBefore ? '…' : '') + c.before);
      para.append(h('mark', { text: c.match }));
      if (c.after) para.append(c.after + (c.cutAfter ? '…' : ''));
    } else {
      para.append(h('mark', { text: pdf ? M.joinBreaks(q.text || loc.quote || '') : q.text || loc.quote || '' }));
    }
    return h('div', { class: 'src' + (struck ? ' old' : '') },
      label ? h('div', { class: 'src-label', text: label }) : null,
      h('div', { class: 'src-where' },
        memberName ? h('span', { class: 'cv-member-badge', title: t('panel.colView.memberSource', { f: memberName }) }, ic('file', 'sm'), h('span', { text: memberName })) : null,
        whereText ? h('b', { class: 'ltr', text: whereText }) : null,
        h('button', { class: 'open', data: { open: key }, text: t('panel.side.open') })),
      para);
  }

  /** 渲染整个单列审阅分栏工作区 */
  function render(api, opts) {
    const slot = api.slotEl();
    if (!slot || api.S.phase !== 'grid' || api.S.viewMode !== 'column') return;
    const { h, ic } = api.UI;
    const M = api.M;
    const S = api.S;
    const t = api.t;
    const c = api.ctx();
    const col = activeCol(api);
    if (!col) { slot.textContent = ''; return; }

    const prevList = slot.querySelector('.cv-list');
    const prevDetail = slot.querySelector('.cv-detail-body');
    const listScroll = prevList ? prevList.scrollTop : 0;
    const detailScroll = prevDetail ? prevDetail.scrollTop : 0;
    const prevRowKey = render._lastKey;
    const prevManualKey = render._lastManualKey;
    const restore = api.keepFocus(slot);
    const keptEdit = S.editing ? slot.querySelector('.edit-box') : null;
    const prevManual = slot.querySelector('.manual-editor');
    const manualActive = !!(prevManual && (prevManual.contains(document.activeElement) || S.drafts['ed-v'] != null || S.drafts['ed-note'] != null));

    const all = columnEntries(api, col);
    const filter = S.colViewFilter || 'all';
    const visible = filterEntries(all, filter);
    const unverifiedCount = all.filter((e) => isUnverified(e.info)).length;
    const checkCount = all.filter((e) => e.info.kind === 'answer' && e.info.cat === 'check').length;
    const verifiedCount = all.filter((e) => isVerified(e.info)).length;
    const reviewableCount = all.filter((e) => e.info.kind === 'answer' || e.info.kind === 'manualEmpty').length;
    const progPct = reviewableCount > 0 ? Math.round((verifiedCount / reviewableCount) * 100) : 0;

    // 保证始终有一条有效选中行，且 S.sel.col 始终与当前单列视图所展示的 col.id 严格一致；
    // 若当前筛选下为空，清理编辑态与草稿以避免隐式操作不可见行
    let activeEntry = visible.find((e) => S.sel && e.row.fileId === S.sel.row) || null;
    if (!activeEntry && visible.length) {
      activeEntry = visible[0];
    }
    if (activeEntry) {
      const selChanged = !S.sel || S.sel.row !== activeEntry.row.fileId || S.sel.col !== col.id;
      if (selChanged) {
        S.sel = { row: activeEntry.row.fileId, col: col.id };
        S.editing = false;
        S.draftShort = null;
        S.drafts = {};
      }
    } else if (S.editing || S.drafts['ed-v'] != null || S.drafts['ed-note'] != null) {
      S.editing = false;
      S.draftShort = null;
      S.drafts = {};
    }
    const activeIdx = activeEntry ? visible.indexOf(activeEntry) : -1;
    const curRowKey = col.id + '|' + (activeEntry ? activeEntry.row.fileId : '');
    const curManualKey = (activeEntry && M.isManualCol(col))
      ? curRowKey + '|' + (M.isExplicitLocked(activeEntry.info.rv) ? '1' : '0') + '|' + (activeEntry.info.kind === 'answer' ? '1' : '0')
      : '';
    const sameRow = prevRowKey === curRowKey;
    const hasOtherUnverified = !!findNextUnverified(all, activeEntry ? activeEntry.row.fileId : null, true);

    // 顶栏：列选择器 + 问题摘要 + 核验进度 + 下一条待核验按钮
    const colSel = h('select', {
      class: 'sel cv-col-sel',
      data: { cvcol: '1' },
      attrs: { 'aria-label': t('panel.colView.selectCol') }
    }, S.T.cols.map((x) => {
      const o = h('option', { attrs: { value: x.id }, text: x.title });
      if (x.id === col.id) o.selected = true;
      return o;
    }));
    const nextUnvBtn = h('button', {
      class: 'btn sm' + (unverifiedCount > 0 && hasOtherUnverified ? ' primary' : ''),
      data: { act: 'cvNextUnverified' },
      disabled: unverifiedCount === 0 || !hasOtherUnverified,
      attrs: { type: 'button' }
    }, unverifiedCount > 0
      ? t('panel.colView.nextUnverifiedN', { n: unverifiedCount })
      : t('panel.colView.allDone'));

    const topBar = h('div', { class: 'cv-bar' },
      h('div', { class: 'cv-col-pick' },
        h('span', { class: 'cv-sel-wrap' }, colSel, ic('chev', 'sm')),
        col.prompt ? h('span', { class: 'cv-prompt', title: col.prompt, text: col.prompt }) : null),
      h('div', { class: 'cv-progress' },
        h('span', { text: t('panel.colView.progress', { d: verifiedCount, n: reviewableCount || all.length }) }),
        h('span', { class: 'cv-prog-track', attrs: { 'aria-hidden': 'true' } },
          h('i', { class: 'cv-prog-fill', style: { width: progPct + '%' } }))),
      nextUnvBtn);

    // 左栏：快捷筛选 + 垂直文档列表
    const filterSeg = h('div', { class: 'cv-filter-seg', attrs: { role: 'tablist' } }, [
      ['all', t('panel.colView.filterAll'), all.length],
      ['unverified', t('panel.colView.filterUnverified'), unverifiedCount],
      ['check', t('panel.colView.filterCheck'), checkCount]
    ].map(([k, lbl, cnt]) => h('button', {
      class: filter === k ? 'on' : '',
      data: { cvfilter: k },
      attrs: { type: 'button', role: 'tab', 'aria-selected': String(filter === k) }
    }, lbl, ' ', h('b', { text: String(cnt) }))));

    const ITEM_H = 60;
    const OVERSCAN = 10;
    const viewH = (prevList && prevList.clientHeight) || 640;
    let targetScroll = listScroll;
    if (opts && opts.scrollActive && activeIdx >= 0) {
      const top = activeIdx * ITEM_H;
      if (top < targetScroll) targetScroll = top;
      else if (top + ITEM_H > targetScroll + viewH) targetScroll = top + ITEM_H - viewH;
    }
    const maxScroll = Math.max(0, visible.length * ITEM_H - viewH);
    if (targetScroll > maxScroll) targetScroll = maxScroll;

    const buildItem = ({ row, fs, info }) => {
      const lab = M.fileLabel(row, c);
      const active = !!(activeEntry && activeEntry.row.fileId === row.fileId);
      const sb = statusBadge(info);
      const vCls = verifyClass(info);
      const assign = S.collabOk ? S.assignments.get(String(row.fileId)) : null;
      let shortText = '—';
      let muted = false;
      if (info.kind === 'rowmsg') { shortText = M.fileReason(fs, t); muted = true; }
      else if (info.kind === 'manualEmpty') { shortText = t('panel.manual.clickToEnter'); muted = true; }
      else if (info.kind === 'answer' && info.d) {
        shortText = info.d.mismatch && !info.d.edited ? info.d.why : (col.type === 'yesno' && info.d.short === 'check' && !info.d.edited ? t('panel.cc.check') : (info.d.text || '—'));
        muted = !!(info.d.silent && !info.d.edited);
      } else if (info.kind === 'depSkipped') { shortText = t('panel.v.depSkipped'); muted = true; }
      else if (info.kind === 'notReached') { shortText = info.failed ? t('panel.v.notRead') : t('panel.v.notReached'); muted = true; }
      else { muted = true; }

      const badge = lab.groupCount > 1
        ? h('span', { class: 'ft grp', text: t('panel.grp.badge', { n: lab.groupCount }) })
        : h('span', { class: 'ft ' + api.fileCls(lab.ext), text: api.fileTag(lab.ext) });
      const fdot = info.flag ? h('i', { class: 'fdot ' + info.flag, title: info.flagReason || t('panel.flag.' + info.flag) }) : null;
      const expLock = M.isExplicitLocked(info.rv);
      const mk = expLock
        ? ic('lock', 'mk lk')
        : (info.cat === 'confirmed' ? ic('check', 'mk ok') : info.cat === 'edited' ? ic('pen', 'mk ed') : null);

      return h('button', {
        class: ['cv-item', active ? 'active' : '', vCls, info.cat === 'check' ? 'is-check' : ''].filter(Boolean).join(' '),
        data: { cvrow: row.fileId },
        attrs: { type: 'button', role: 'option', 'aria-selected': String(active) }
      },
        h('div', { class: 'cv-item-top' },
          badge,
          h('span', { class: 'cv-item-name', title: lab.path || lab.name, text: lab.name }),
          fdot,
          assign ? h('span', { class: 'cv-item-assign', title: t('panel.assign.assignedTo', { who: assign.assigneeName }), text: assign.assigneeName }) : null),
        h('div', { class: 'cv-item-bot' },
          mk,
          h('span', { class: 'cv-item-ans num' + (muted ? ' muted' : ''), text: shortText }),
          h('span', { class: 'tag ' + sb.cls, text: t(sb.key) })));
    };

    const listEl = h('div', { class: 'cv-list', attrs: { role: 'listbox', 'aria-label': col.title } });
    let lastWinStart = -1;
    let lastWinEnd = -1;
    const renderVirtualWindow = (el, scrollTopVal) => {
      if (!visible.length) return;
      const vh = el.clientHeight || viewH;
      const first = Math.max(0, Math.floor(scrollTopVal / ITEM_H) - OVERSCAN);
      const end = Math.min(visible.length, Math.ceil((scrollTopVal + vh) / ITEM_H) + OVERSCAN + 1);
      if (first === lastWinStart && end === lastWinEnd) return;
      lastWinStart = first;
      lastWinEnd = end;
      const frag = document.createDocumentFragment();
      if (first > 0) frag.appendChild(h('div', { class: 'cv-spacer', style: { height: (first * ITEM_H) + 'px' }, attrs: { 'aria-hidden': 'true' } }));
      for (let i = first; i < end; i++) frag.appendChild(buildItem(visible[i]));
      if (end < visible.length) frag.appendChild(h('div', { class: 'cv-spacer', style: { height: ((visible.length - end) * ITEM_H) + 'px' }, attrs: { 'aria-hidden': 'true' } }));
      el.textContent = '';
      el.appendChild(frag);
    };

    if (!visible.length) {
      listEl.appendChild(h('div', { class: 'cv-empty' },
        h('span', { text: filter === 'unverified' && all.length ? t('panel.colView.allDone') : t('panel.colView.emptyFilter') }),
        filter !== 'all' ? h('button', { class: 'btn xs', data: { cvfilter: 'all' }, text: t('panel.colView.showAll') }) : null));
    } else {
      renderVirtualWindow(listEl, targetScroll);
      let scrollRaf = 0;
      const sched = (fn) => (typeof requestAnimationFrame === 'function' ? requestAnimationFrame(fn) : setTimeout(fn, 0));
      listEl.addEventListener('scroll', () => {
        if (scrollRaf) return;
        scrollRaf = sched(() => { scrollRaf = 0; renderVirtualWindow(listEl, listEl.scrollTop || 0); });
      }, { passive: true });
    }

    const leftPane = h('div', { class: 'cv-list-pane' },
      h('div', { class: 'cv-list-head' }, filterSeg),
      listEl);

    // 右栏：聚焦审阅详情卡（答案 + 理由 + 高亮原文 + 原地操作）
    const rightPane = renderDetailPane(api, col, activeEntry, activeIdx, visible.length, unverifiedCount);

    slot.textContent = '';
    slot.append(topBar, h('div', { class: 'cv-split' }, leftPane, rightPane));

    if (keptEdit && sameRow) {
      const fresh = slot.querySelector('.edit-box');
      if (fresh) fresh.replaceWith(keptEdit);
    }
    if (prevManual && manualActive && curManualKey && prevManualKey === curManualKey) {
      const freshManual = slot.querySelector('.manual-editor');
      if (freshManual) freshManual.replaceWith(prevManual);
    }

    const nextList = slot.querySelector('.cv-list');
    const nextDetail = slot.querySelector('.cv-detail-body');
    if (nextList) {
      nextList.scrollTop = targetScroll;
    }
    if (nextDetail && sameRow) nextDetail.scrollTop = detailScroll;

    render._lastKey = curRowKey;
    render._lastManualKey = curManualKey;
    restore();
    if (S.focusAfter) {
      const el = slot.querySelector(S.focusAfter);
      S.focusAfter = null;
      if (el) { el.focus(); if (el.select && el.tagName === 'INPUT') el.select(); }
    }
  }

  function renderDetailPane(api, col, entry, idx, total, unverifiedCount) {
    const { h, ic } = api.UI;
    const M = api.M;
    const S = api.S;
    const t = api.t;
    const c = api.ctx();

    if (!entry) {
      return h('div', { class: 'cv-detail-pane' },
        h('div', { class: 'cv-empty' },
          h('span', { text: t('panel.colView.emptyFilter') }),
          h('button', { class: 'btn sm', data: { viewmode: 'grid' }, text: t('panel.colView.backGrid') })));
    }

    const { row, fs, info } = entry;
    const lab = M.fileLabel(row, c);
    const assign = S.collabOk ? S.assignments.get(String(row.fileId)) : null;
    const subParts = [];
    if (lab.groupCount > 1) subParts.push(t('panel.grp.badge', { n: lab.groupCount }));
    if (lab.folder) subParts.push(api.prettyFolder(lab.folder));
    if (assign) subParts.push(t('panel.assign.assignedTo', { who: assign.assigneeName }));

    const head = h('div', { class: 'cv-detail-head' },
      h('div', { class: 'cv-detail-title' },
        h('h3', { title: lab.path || lab.name, text: lab.name }),
        subParts.length ? h('div', { class: 'cv-detail-meta' }, h('span', { text: subParts.join(' · ') })) : null),
      h('div', { class: 'cv-detail-nav' },
        h('span', { class: 'cv-pos', text: t('panel.colView.pos', { i: idx + 1, n: total }) }),
        h('button', { class: 'icon-btn', data: { act: 'cvPrev' }, title: t('panel.side.prev'), attrs: { 'aria-label': t('panel.side.prev') }, disabled: idx <= 0 }, ic('up')),
        h('button', { class: 'icon-btn', data: { act: 'cvNext' }, title: t('panel.side.next'), attrs: { 'aria-label': t('panel.side.next') }, disabled: idx < 0 || idx >= total - 1 }, ic('down'))));

    const inner = [];
    const foot = [];
    const pbBar = () => {
      if (!col.playbookFileId) return null;
      const pf = S.files.get(String(col.playbookFileId));
      const pname = (pf && pf.name) || col.playbookFileName || String(col.playbookFileId);
      return h('div', { class: 'pb-bar' },
        h('span', { text: t('panel.pb.attached', { f: pname }) }),
        h('button', { class: 'lnk', data: { act: 'openPlaybook', fid: String(col.playbookFileId) }, text: t('panel.pb.open') }));
    };

    if (info.kind === 'rowmsg') {
      inner.push(h('div', { class: 'row-msg-side' + (fs.cat === 'failed' ? '' : ' err'), text: M.fileReason(fs, t) }));
      const busy = M.isActiveRun(S.run);
      if (fs.cat === 'failed') foot.push(h('button', { class: 'btn sm primary', data: { rowact: 'retry', row: row.fileId }, disabled: !S.ai.ready || busy }, ic('redo', 'sm'), t('panel.btn.retry')));
      else if (M.ocrOff(fs)) {
        inner.push(h('p', { class: 'row-msg-hint', text: t('panel.file.ocrHint') }));
        if (!S.noOpenSettings) foot.push(h('button', { class: 'btn sm primary', data: { act: 'openOcr' } }, t('panel.btn.ocrSettings')));
        foot.push(h('button', { class: 'btn sm', data: { rowact: 'retry', row: row.fileId }, disabled: !S.ai.ready || busy }, ic('redo', 'sm'), t('panel.btn.rereadOcr')));
      } else if (fs.cls === 'no_text_layer') {
        foot.push(h('button', { class: 'btn sm', data: { rowact: 'retry', row: row.fileId }, disabled: !S.ai.ready || busy }, ic('redo', 'sm'), t('panel.btn.reread')));
      }
    } else if (info.kind === 'running' || (info.kind === 'queued' && !info.old)) {
      inner.push(h('span', { class: 'skel' }), h('span', { class: 'skel' }));
    } else if (info.kind === 'depSkipped') {
      inner.push(h('div', { class: 'ans' }, h('span', { class: 'big none', text: t('panel.v.depSkipped') })));
      if (info.detail) inner.push(h('div', { class: 'ans-why', text: info.detail }));
      const pb = pbBar(); if (pb) inner.push(pb);
    } else if (info.kind === 'notRun') {
      inner.push(h('div', { class: 'ans' }, h('span', { class: 'big none', text: '—' })), h('div', { class: 'ans-why', text: t('panel.side.notRun') }));
      const pb = pbBar(); if (pb) inner.push(pb);
      foot.push(h('button', { class: 'btn sm primary', data: { act: 'rerunCell' }, disabled: !S.ai.ready || M.isActiveRun(S.run) }, ic('play', 'sm'), t('panel.btn.runCell')));
    } else if (info.kind === 'notReached') {
      const pct = info.fs.pct != null ? info.fs.pct : (info.cell && info.cell.looked && M.parseChars(info.cell.looked.chars) ? M.pctOf(M.parseChars(info.cell.looked.chars).read, M.parseChars(info.cell.looked.chars).total) : 0);
      inner.push(h('div', { class: 'ans' }, h('span', { class: 'big warn', text: info.failed ? t('panel.v.notRead') : t('panel.v.notReached') })));
      inner.push(h('div', { class: 'ans-why', text: info.failed ? t('panel.side.notReadWhy') : t('panel.side.partial', { p: pct }) }));
      const pb = pbBar(); if (pb) inner.push(pb);
      if (info.failed || info.fs.retryable) foot.push(h('button', { class: 'btn sm primary', data: { rowact: 'reread', row: row.fileId }, disabled: !S.ai.ready || M.isActiveRun(S.run) }, ic('redo', 'sm'), t(info.failed ? 'panel.btn.retry' : 'panel.btn.reread')));
    } else if (M.isManualCol(col) || info.kind === 'manualEmpty') {
      const expLocked = M.isExplicitLocked(info.rv);
      const hasVal = info.kind === 'answer' && info.d && String(info.d.text || '').trim() !== '';
      const sb = statusBadge(info);
      inner.push(h('div', { class: 'ans' },
        h('span', { class: 'big' + (hasVal ? '' : ' none'), text: hasVal ? info.d.text : '—' }),
        h('span', { class: 'tag ' + sb.cls, text: t(sb.key) }),
        expLocked ? h('span', { class: 'tag mute' }, ic('lock', 'sm'), ' ', t('panel.lock.locked')) : null));
      if (expLocked) inner.push(h('div', { class: 'lock-bar' }, ic('lock', 'sm'), h('span', { text: t('panel.lock.lockedHint') })));
      inner.push(h('div', { class: 'flag-row' },
        M.FLAGS.map((fk) => h('button', { class: 'flag-btn ' + fk + (info.flag === fk ? ' on' : ''), data: { setflag: fk }, attrs: { 'aria-pressed': String(info.flag === fk) } },
          h('i', { class: 'fdot ' + fk }), t('panel.flag.' + fk))),
        info.flag ? h('button', { class: 'btn xs ghost', data: { setflag: 'none' }, text: t('panel.flag.clear') }) : null));
      if (info.flagReason) inner.push(h('div', { class: 'flag-note', text: info.flagReason }));
      if (api.renderManualCellBody) inner.push(api.renderManualCellBody({ r: row, c: col, info }));
      if (expLocked) {
        foot.push(h('button', { class: 'btn sm', data: { act: 'toggleLock' } }, ic('unlock', 'sm'), t('panel.lock.unlock')));
      } else if (S.canWrite) {
        foot.push(h('button', { class: 'btn sm ghost', data: { act: 'toggleLock' } }, ic('lock', 'sm'), t('panel.lock.lock')));
      }
      if (unverifiedCount > 0 && (hasVal || expLocked)) {
        foot.push(h('span', { class: 'grow' }),
          h('button', { class: 'btn sm', data: { act: 'cvNextUnverified' } }, t('panel.colView.nextUnverified')));
      }
    } else {
      const d = info.kind === 'queued' ? info.old : info.d;
      if (!d) {
        inner.push(h('div', { class: 'ans' }, h('span', { class: 'big none', text: '—' })));
      } else {
        const cell = info.cell;
        const sb = statusBadge(info);
        const big = d.mismatch && !d.edited ? d.why : (col.type === 'yesno' && d.short === 'check' && !d.edited ? t('panel.cc.check') : d.text);
        const expLocked = M.isExplicitLocked(info.rv);
        const sbText = t(sb.key);
        const showStatusTag = !(info.cat === 'none' && big === sbText);
        inner.push(h('div', { class: 'ans' },
          h('span', { class: 'big' + (d.silent && !d.edited ? ' none' : ''), text: big || '—' }),
          showStatusTag ? h('span', { class: 'tag ' + sb.cls, text: sbText }) : null,
          d.batchEdited ? h('span', { class: 'tag mute', text: t('panel.tag.reclassified') }) : null,
          expLocked ? h('span', { class: 'tag mute' }, ic('lock', 'sm'), ' ', t('panel.lock.locked')) : null));
        if (expLocked) inner.push(h('div', { class: 'lock-bar' }, ic('lock', 'sm'), h('span', { text: t('panel.lock.lockedHint') })));
        if (info.reconfirm) inner.push(h('div', { class: 'ans-edit-was', text: t('panel.side.reconfirm') }));
        const why = d.mismatch && !d.edited ? '' : d.why;
        if (why) inner.push(h('div', { class: 'ans-why', text: why }));
        if (info.cat === 'check' && d.check) inner.push(h('div', { class: 'ans-why ans-check', text: d.check }));
        if ((d.edited || d.batchEdited) && cell) {
          inner.push(h('div', { class: 'ans-edit-was', text: t('panel.side.aiWas', { v: M.display(cell, col, null, t).text || '—' }) }));
        }
        // 风险旗标（锁定按钮统一放在底部操作栏，避免重复控件）
        inner.push(h('div', { class: 'flag-row' },
          M.FLAGS.map((fk) => h('button', { class: 'flag-btn ' + fk + (info.flag === fk ? ' on' : ''), data: { setflag: fk }, attrs: { 'aria-pressed': String(info.flag === fk) } },
            h('i', { class: 'fdot ' + fk }), t('panel.flag.' + fk))),
          info.flag ? h('button', { class: 'btn xs ghost', data: { setflag: 'none' }, text: t('panel.flag.clear') }) : null));
        if (info.flagReason) inner.push(h('div', { class: 'flag-note', text: info.flagReason }));
        if (S.editing && !expLocked) inner.push(api.editBox({ r: row, c: col, info }));

        const quotes = (cell && cell.quotes) || [];
        const old = M.oldQuotes(cell);
        const n = quotes.length + old.length;
        inner.push(h('div', { class: 'src-h', text: n > 1 ? t('panel.side.srcN', { n }) : t('panel.side.src') }));
        if (!n) inner.push(h('p', { class: 'src-none', text: cell && cell.basis === 'silent' ? t('panel.side.noSrc') : (cell ? t('panel.side.noQuote') : t('panel.side.legacy')) }));
        quotes.forEach((q) => inner.push(renderSourceBlock(api, row, q, false, false)));
        old.forEach((q) => inner.push(renderSourceBlock(api, row, q, true, false)));
        if (cell && cell.basis === 'silent' && cell.looked && cell.looked.related) {
          inner.push(renderSourceBlock(api, row, cell.looked.related, false, true));
        }
        const pb = pbBar(); if (pb) inner.push(pb);

        if (!S.editing && info.kind === 'answer') {
          const busy = M.isActiveRun(S.run);
          if (expLocked) {
            foot.push(h('button', { class: 'btn sm', data: { act: 'toggleLock' } }, ic('unlock', 'sm'), t('panel.lock.unlock')));
          } else {
            if ((cell || info.batchEdited) && info.rv && info.rv.state === 'confirmed') {
              foot.push(h('button', { class: 'btn sm', data: { act: 'unconfirm' } }, t('panel.btn.unconfirm')));
            } else if ((cell || info.batchEdited) && !(info.rv && info.rv.state === 'edited')) {
              foot.push(h('button', { class: 'btn sm primary', data: { act: 'cvConfirmNext' } }, ic('check', 'sm'), t('panel.colView.confirmNext'), ' ', h('kbd', { text: 'Enter' })));
            }
            foot.push(h('button', { class: 'btn sm', data: { act: 'edit' } }, t('panel.btn.edit'), ' ', h('kbd', { text: 'E' })));
            if (S.canWrite) {
              foot.push(h('button', { class: 'btn sm ghost', data: { act: 'toggleLock' } }, ic('lock', 'sm'), t('panel.lock.lock')));
            }
            if (info.rv && (info.rv.state === 'edited' || info.batchEdited) && cell) {
              foot.push(h('button', { class: 'btn sm ghost', data: { act: 'restore' } }, t('panel.btn.restore')));
            }
            if (!info.locked) {
              foot.push(h('button', { class: 'btn sm ghost', data: { act: 'rerunCell' }, disabled: !S.ai.ready || busy }, ic('redo', 'sm'), t('panel.btn.rerunCell')));
            }
          }
          if (quotes.length) {
            const q0 = quotes[0];
            const fid0 = String((q0.locator && q0.locator.fileId) || q0.fileId || row.fileId);
            foot.push(h('span', { class: 'grow' }),
              h('button', { class: 'btn sm ghost', data: { open: api.passageKey(fid0, q0) } }, t('panel.side.open')));
          } else if (unverifiedCount > 0 && info.locked) {
            foot.push(h('span', { class: 'grow' }),
              h('button', { class: 'btn sm', data: { act: 'cvNextUnverified' } }, t('panel.colView.nextUnverified')));
          }
        }
      }
    }

    return h('div', { class: 'cv-detail-pane' },
      head,
      h('div', { class: 'cv-detail-body' }, h('div', { class: 'cv-detail-inner' }, inner)),
      foot.length ? h('div', { class: 'cv-detail-foot' }, foot) : null);
  }

  /** 处理单列视图与核验开关相关的点击事件；返回 true 表示已消费 */
  function handleClick(api, el, d) {
    if (d.viewmode === 'column') { enter(api, api.S.colViewColId); return true; }
    if (d.viewmode === 'grid') { exit(api); return true; }
    if (d.cvrow != null) { selectRow(api, d.cvrow, false); return true; }
    if (d.cvfilter) {
      api.S.colViewFilter = d.cvfilter;
      const col = activeCol(api);
      const visible = filterEntries(columnEntries(api, col), d.cvfilter);
      if (visible.length && (!api.S.sel || !visible.some((e) => e.row.fileId === api.S.sel.row))) {
        api.S.sel = { row: visible[0].row.fileId, col: col.id };
        api.S.editing = false;
        api.S.draftShort = null;
        api.S.drafts = {};
      }
      render(api, { scrollActive: true });
      return true;
    }
    if (d.act === 'toggleVerification') { toggleVerification(api); return true; }
    if (d.act === 'cvConfirmNext') { confirmAndAdvance(api); return true; }
    if (d.act === 'cvNextUnverified') { jumpNextUnverified(api); return true; }
    if (d.act === 'cvPrev') { moveRow(api, -1); return true; }
    if (d.act === 'cvNext') { moveRow(api, 1); return true; }
    return false;
  }

  function handleChange(api, el, d) {
    if (d.cvcol != null) {
      api.S.colViewColId = el.value;
      api.S.editing = false;
      api.S.draftShort = null;
      api.S.drafts = {};
      const col = activeCol(api);
      if (col) {
        const all = columnEntries(api, col);
        const visible = filterEntries(all, api.S.colViewFilter || 'all');
        const curId = api.S.sel && api.S.sel.row;
        const keep = curId && visible.some((e) => e.row.fileId === curId) ? curId : null;
        const pick = keep || findNextUnverified(visible, null, false) || (visible[0] && visible[0].row.fileId);
        if (pick) api.S.sel = { row: pick, col: col.id };
      }
      render(api, { scrollActive: true });
      return true;
    }
    return false;
  }

  /** 处理单列审阅模式下的键盘流；返回 true 表示已消费 */
  function handleKeydown(api, e) {
    const S = api.S;
    if (S.phase !== 'grid' || S.viewMode !== 'column') return false;
    const k = e.key;
    if (k === 'Escape') {
      if (S.menu || S.editing || S.editQ || S.addingCol || S.renaming || S.panel) return false;
      if (api.isTyping() && e.target && e.target.closest && e.target.closest('.manual-editor')) {
        e.preventDefault();
        if (e.target.blur) e.target.blur();
        focusColumnView(api);
        return true;
      }
      e.preventDefault();
      exit(api);
      return true;
    }
    if (api.isTyping() || e.metaKey || e.ctrlKey || e.altKey) return false;
    if (e.target && e.target.closest && e.target.closest('#menu')) return false;
    if (k === 'ArrowDown') { e.preventDefault(); moveRow(api, 1); return true; }
    if (k === 'ArrowUp') { e.preventDefault(); moveRow(api, -1); return true; }
    if (k === 'ArrowLeft' || k === 'ArrowRight') return true;
    if (e.target && e.target.tagName === 'BUTTON' && !e.target.classList.contains('cv-item') && (k === 'Enter' || k === ' ')) return false;
    // 单列视图右栏已是聚焦详情，拦截 Space 避免误打开旧单元格侧栏导致错行写入
    if (k === ' ') { e.preventDefault(); return true; }
    if (k === 'Enter') {
      e.preventDefault();
      confirmAndAdvance(api);
      return true;
    }
    if (k === 'e' || k === 'E') {
      e.preventDefault();
      const cc = api.curCell();
      if (cc && api.M.isExplicitLocked(cc.info.rv)) { api.toast(api.t('panel.lock.lockedHint')); return true; }
      if (cc && api.M.isManualCol(cc.c)) {
        const el = api.slotEl() && api.slotEl().querySelector('#ed-v');
        if (el) el.focus();
        return true;
      }
      if (cc && cc.info.kind === 'answer') {
        S.editing = true;
        S.drafts = {};
        S.focusAfter = cc.c.type === 'yesno' ? '#ed-note' : '#ed-v';
        render(api);
      }
      return true;
    }
    if (k === 'o' || k === 'O') {
      const cc = api.curCell();
      const q = cc && cc.info.cell && cc.info.cell.quotes && cc.info.cell.quotes[0];
      if (q) { e.preventDefault(); api.openInDoc(q); }
      return true;
    }
    return false;
  }

  return {
    verifyClass,
    isUnverified,
    isVerified,
    statusBadge,
    activeCol,
    columnEntries,
    filterEntries,
    findNextUnverified,
    renderToolbarControls,
    loadVerificationPref,
    saveVerificationPref,
    toggleVerification,
    enter,
    exit,
    selectRow,
    moveRow,
    jumpNextUnverified,
    confirmAndAdvance,
    render,
    handleClick,
    handleChange,
    handleKeydown
  };
});
