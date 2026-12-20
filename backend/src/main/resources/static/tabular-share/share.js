// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// External Scoped Read-Only Share View (dev-board#2558).
// Zero innerHTML; strict CSP safe; read-only projection only.
(function () {
  'use strict';

  const L10N = window.AWD_TR_SHARE_L10N || {};
  const XLSX = window.AWD_TR_XLSX;
  const app = document.getElementById('app');

  function detectLocale() {
    const q = new URLSearchParams(window.location.search).get('lang');
    const cand = [q, navigator.language, ...(navigator.languages || [])].filter(Boolean);
    const avail = Object.keys(L10N);
    for (const raw of cand) {
      const s = String(raw).trim();
      if (L10N[s]) return s;
      const prefix = s.split('-')[0].toLowerCase();
      const hit = avail.find((k) => k.toLowerCase().startsWith(prefix + '-') || k.toLowerCase() === prefix);
      if (hit) return hit;
    }
    return L10N['zh-CN'] ? 'zh-CN' : 'en-US';
  }

  const locale = detectLocale();
  document.documentElement.lang = locale;
  document.documentElement.dir = locale === 'ar-SA' ? 'rtl' : 'ltr';
  if (window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches) {
    document.documentElement.setAttribute('data-theme', 'dark');
  }

  function t(key, params) {
    const hit = (L10N[locale] || {})[key] ?? (L10N['en-US'] || {})[key] ?? (L10N['zh-CN'] || {})[key] ?? key;
    return String(hit).replace(/\{(\w+)\}/g, (m, k) => (params && params[k] != null ? String(params[k]) : m));
  }

  function h(tag, opts, ...kids) {
    const el = document.createElement(tag);
    const o = opts || {};
    if (o.class) el.className = o.class;
    if (o.text != null) el.textContent = String(o.text);
    if (o.attrs) Object.keys(o.attrs).forEach((k) => { if (o.attrs[k] != null) el.setAttribute(k, String(o.attrs[k])); });
    if (o.on) Object.keys(o.on).forEach((k) => el.addEventListener(k, o.on[k]));
    if (o.value != null) el.value = String(o.value);
    if (o.disabled) el.disabled = true;
    kids.flat().forEach((c) => {
      if (c == null || c === false) return;
      el.appendChild(typeof c === 'string' || typeof c === 'number' ? document.createTextNode(String(c)) : c);
    });
    return el;
  }

  function extractToken() {
    const m = /\/share\/tabular\/([A-Za-z0-9_-]+)/.exec(window.location.pathname);
    return m ? m[1] : '';
  }

  const token = extractToken();
  const state = {
    phase: 'loading', // loading | passcode | error | ready
    errorCode: '',
    errorMsg: '',
    meta: null,
    data: null,
    search: '',
    sel: null, // { rowKey, colId }
    submitting: false,
    passcodeError: '',
    retryable: false
  };

  function formatDate(iso) {
    if (!iso) return '';
    const d = new Date(iso);
    if (isNaN(d)) return '';
    try { return new Intl.DateTimeFormat(locale, { year: 'numeric', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' }).format(d); }
    catch (e) { return d.toISOString().slice(0, 16); }
  }

  function displayValue(cell, col) {
    if (!cell) return '—';
    if (cell.status === 'not_stated' || cell.short === 'none') return t('panel.v.none');
    if (col && col.type === 'yesno' && cell.short) {
      if (cell.short === 'yes') return t('panel.v.yes');
      if (cell.short === 'no') return t('panel.v.no');
      if (cell.short === 'check') return t('panel.v.check');
    }
    return cell.value || '—';
  }

  function statusLabel(status) {
    if (status === 'verified') return t('panel.share.view.verified');
    if (status === 'stale') return t('panel.share.view.stale');
    if (status === 'not_stated') return t('panel.v.none');
    return t('panel.share.view.draft');
  }

  function reasonMessage(reason, fallback) {
    if (reason === 'SHARE_REVOKED') return t('panel.share.view.revoked');
    if (reason === 'SHARE_EXPIRED') return t('panel.share.view.expired');
    if (reason === 'SHARE_NOT_FOUND') return t('panel.share.view.notFound');
    if (reason === 'INVALID_PASSCODE') return t('panel.share.view.wrongPasscode');
    if (reason === 'PASSCODE_REQUIRED') return t('panel.share.view.passcodeRequired');
    if (reason === 'RATE_LIMITED') return t('panel.share.view.rateLimited');
    return fallback || t('panel.err.generic');
  }

  async function init() {
    if (!token) {
      state.phase = 'error';
      state.errorCode = 'SHARE_NOT_FOUND';
      state.errorMsg = reasonMessage('SHARE_NOT_FOUND');
      return render();
    }
    try {
      const res = await fetch('/api/public/tabular-share/' + encodeURIComponent(token) + '/meta', {
        method: 'GET',
        credentials: 'omit',
        cache: 'no-store'
      });
      const json = await res.json().catch(() => ({}));
      if (!res.ok || json.code !== 0) {
        state.phase = 'error';
        state.errorCode = json.reason || 'ERROR';
        state.errorMsg = reasonMessage(json.reason, json.message);
        return render();
      }
      state.meta = json.data;
      if (state.meta && state.meta.title) {
        document.title = state.meta.title + ' · AI WorkDeck';
      }
      if (state.meta && state.meta.requiresPasscode) {
        state.phase = 'passcode';
        return render();
      }
      await loadShareData('');
    } catch (e) {
      state.phase = 'error';
      state.errorMsg = t('panel.err.generic');
      state.retryable = true;
      render();
    }
  }

  async function loadShareData(passcode) {
    state.submitting = true;
    state.passcodeError = '';
    render();
    try {
      const res = await fetch('/api/public/tabular-share/' + encodeURIComponent(token) + '/access', {
        method: 'POST',
        credentials: 'omit',
        cache: 'no-store',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(passcode ? { passcode } : {})
      });
      const json = await res.json().catch(() => ({}));
      if (!res.ok || json.code !== 0) {
        state.submitting = false;
        if (res.status === 401 || res.status === 429) {
          state.phase = 'passcode';
          state.passcodeError = reasonMessage(json.reason, json.message);
        } else {
          state.phase = 'error';
          state.errorCode = json.reason || 'ERROR';
          state.errorMsg = reasonMessage(json.reason, json.message);
        }
        return render();
      }
      state.submitting = false;
      state.data = json.data;
      state.phase = 'ready';
      render();
    } catch (e) {
      state.submitting = false;
      if (state.meta && state.meta.requiresPasscode) {
        state.phase = 'passcode';
        state.passcodeError = t('panel.err.generic');
      } else {
        state.phase = 'error';
        state.errorCode = 'NETWORK_ERROR';
        state.errorMsg = t('panel.err.generic');
        state.retryable = true;
      }
      render();
    }
  }

  function downloadExcel() {
    if (!state.data || !state.data.share || !state.data.share.allowExport || !XLSX) return;
    const cols = state.data.columns || [];
    const rows = filteredRows();
    const head = [t('panel.export.file')];
    cols.forEach((c) => head.push(c.title));
    const main = [head];
    const src = [[t('panel.export.file'), t('panel.export.question'), t('panel.export.answer'), t('panel.export.where'), t('panel.export.quote')]];
    rows.forEach((r) => {
      const line = [r.documentName || ''];
      cols.forEach((c) => {
        const cell = (r.cells || {})[c.id];
        const val = displayValue(cell, c);
        line.push(val);
        if (state.data.share.includeQuotes && cell && Array.isArray(cell.quotes)) {
          cell.quotes.forEach((q) => {
            const whereParts = [];
            if (q.sourceFile) whereParts.push(q.sourceFile);
            if (q.page) whereParts.push(t('panel.src.page', { p: q.page }));
            src.push([r.documentName || '', c.title, val, whereParts.join(' · '), q.text || '']);
          });
        }
      });
      main.push(line);
    });
    const sheets = [{ name: t('panel.export.sheetMain'), rows: main, widths: [32].concat(cols.map(() => 34)) }];
    if (state.data.share.includeQuotes && src.length > 1) {
      sheets.push({ name: t('panel.export.sheetSrc'), rows: src, widths: [30, 18, 32, 14, 60] });
    }
    const bytes = XLSX.buildXlsx(sheets);
    const blob = new Blob([bytes], { type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    const safeTitle = String(state.data.share.title || 'review').replace(/[\\/:*?"<>|]+/g, ' ').trim().slice(0, 60) || 'review';
    a.download = safeTitle + '.xlsx';
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  function filteredRows() {
    const all = (state.data && state.data.rows) || [];
    const q = state.search.trim().toLowerCase();
    if (!q) return all;
    return all.filter((r) => String(r.documentName || '').toLowerCase().includes(q));
  }

  function toggleTheme() {
    const cur = document.documentElement.getAttribute('data-theme');
    if (cur === 'dark') document.documentElement.removeAttribute('data-theme');
    else document.documentElement.setAttribute('data-theme', 'dark');
  }

  function render() {
    app.textContent = '';
    if (state.phase === 'loading') {
      app.appendChild(h('div', { class: 'sv-center' },
        h('div', { class: 'sv-card' }, h('h1', { text: t('panel.title') }), h('p', { text: t('panel.share.view.loading') }))));
      return;
    }
    if (state.phase === 'error') {
      app.appendChild(h('div', { class: 'sv-center' },
        h('div', { class: 'sv-card', attrs: { role: 'alert' } },
          h('h1', { text: t('panel.share.view.unavailableTitle') }),
          h('p', { text: state.errorMsg }),
          state.retryable ? h('button', {
            class: 'sv-btn primary',
            on: { click: () => { state.retryable = false; state.phase = 'loading'; render(); init(); } },
            text: t('panel.btn.retry')
          }) : null)));
      return;
    }
    if (state.phase === 'passcode') {
      const inp = h('input', {
        class: 'sv-inp',
        attrs: { type: 'password', id: 'sv-pass', autocomplete: 'off', placeholder: t('panel.share.view.passcodePlaceholder') }
      });
      const form = h('form', {
        class: 'sv-form',
        on: {
          submit: (e) => {
            e.preventDefault();
            loadShareData(inp.value);
          }
        }
      },
      inp,
      state.passcodeError ? h('div', { class: 'sv-err', attrs: { role: 'alert' }, text: state.passcodeError }) : null,
      h('button', { class: 'sv-btn primary', disabled: state.submitting, attrs: { type: 'submit' }, text: t('panel.share.view.unlock') }));
      app.appendChild(h('div', { class: 'sv-center' },
        h('div', { class: 'sv-card' },
          h('h1', { text: (state.meta && state.meta.title) || t('panel.title') }),
          h('p', { text: t('panel.share.view.passcodePrompt') }),
          form)));
      setTimeout(() => inp.focus(), 0);
      return;
    }

    const share = state.data.share || {};
    const cols = state.data.columns || [];
    const rows = filteredRows();

    const top = h('header', { class: 'sv-top' },
      h('div', { class: 'sv-title-wrap' },
        h('h1', { class: 'sv-title', text: share.title || t('panel.title') }),
        h('span', { class: 'sv-badge', text: t('panel.share.view.readOnlyBadge') })),
      share.allowExport ? h('button', { class: 'sv-btn primary', on: { click: downloadExcel }, text: t('panel.share.view.downloadXlsx') }) : null,
      h('button', { class: 'sv-btn', on: { click: toggleTheme }, text: t('panel.share.view.toggleTheme') }));

    const searchInput = h('input', {
      class: 'sv-search',
      value: state.search,
      attrs: { type: 'search', placeholder: t('panel.count.search'), 'aria-label': t('panel.count.search') },
      on: {
        input: (e) => {
          state.search = e.target.value;
          render();
          const el = app.querySelector('.sv-search');
          if (el) { el.focus(); try { el.setSelectionRange(el.value.length, el.value.length); } catch (_) {} }
        }
      }
    });

    const meta = h('div', { class: 'sv-meta' },
      h('span', { class: 'sv-meta-stat', text: t('panel.count.files', { n: rows.length }) }),
      h('span', { text: '·' }),
      h('span', { text: t('panel.q.sub', { n: cols.length }) }),
      share.expiresAt ? h('span', { text: '· ' + t('panel.share.view.expires', { d: formatDate(share.expiresAt) }) }) : null,
      h('div', { class: 'sv-search-wrap' }, searchInput));

    const colgroup = h('colgroup', null,
      h('col', { class: 'sv-col-doc' }),
      cols.map(() => h('col', { class: 'sv-col-val' })));
    const thead = h('thead', null, h('tr', null,
      h('th', { class: 'sv-doc-col', text: t('panel.grid.file') }),
      cols.map((c) => h('th', { text: c.title }))));

    const tbody = h('tbody');
    rows.forEach((r) => {
      const tr = h('tr', null, h('td', { class: 'sv-doc-col', text: r.documentName || '' }));
      cols.forEach((c) => {
        const cell = (r.cells || {})[c.id];
        const isSel = state.sel && state.sel.rowKey === r.rowKey && state.sel.colId === c.id;
        const valText = displayValue(cell, c);
        const btn = h('button', {
          class: 'sv-cell-btn',
          on: { click: () => { state.sel = { rowKey: r.rowKey, colId: c.id }; render(); } }
        },
        h('div', { class: 'sv-val' + (!cell || cell.status === 'not_stated' ? ' muted' : '') },
          h('span', { text: valText }),
          cell && cell.status === 'verified' ? h('span', { class: 'sv-pill verified', text: statusLabel(cell.status) }) : null,
          cell && cell.status === 'stale' ? h('span', { class: 'sv-pill stale', text: statusLabel(cell.status) }) : null),
        cell && cell.reason ? h('div', { class: 'sv-reason', text: cell.reason }) : null);
        tr.appendChild(h('td', { class: isSel ? 'sel' : '' }, btn));
      });
      tbody.appendChild(tr);
    });

    const gridWrap = h('div', { class: 'sv-grid-wrap' },
      rows.length ? h('table', { class: 'sv-table' }, colgroup, thead, tbody)
        : h('div', { class: 'sv-empty', text: t('panel.grid.noRows') }));

    let drawer = null;
    if (state.sel) {
      const r = (state.data.rows || []).find((x) => x.rowKey === state.sel.rowKey);
      const c = cols.find((x) => x.id === state.sel.colId);
      if (r && c) {
        const cell = (r.cells || {})[c.id];
        const dBody = [
          h('div', { class: 'sv-drawer-val' },
            h('span', { text: displayValue(cell, c) }),
            cell && cell.status === 'stale' ? h('span', { class: 'sv-pill stale', text: statusLabel(cell.status) }) : null),
          cell && cell.reason ? h('div', { class: 'sv-drawer-reason', text: cell.reason }) : null
        ];
        if (share.includeQuotes) {
          const quotes = (cell && Array.isArray(cell.quotes)) ? cell.quotes : [];
          dBody.push(h('div', { class: 'sv-quote-h', text: quotes.length > 1 ? t('panel.side.srcN', { n: quotes.length }) : t('panel.side.src') }));
          if (!quotes.length) dBody.push(h('p', { class: 'sv-drawer-reason', text: t('panel.side.noQuote') }));
          quotes.forEach((q) => {
            const whereParts = [];
            if (q.sourceFile) whereParts.push(q.sourceFile);
            if (q.page) whereParts.push(t('panel.src.page', { p: q.page }));
            const whereText = whereParts.join(' · ');
            dBody.push(h('div', { class: 'sv-quote' },
              whereText ? h('div', { class: 'sv-quote-where', text: whereText }) : null,
              h('div', { text: q.text || '' })));
          });
        }
        drawer = h('aside', { class: 'sv-drawer' },
          h('div', { class: 'sv-drawer-head' },
            h('div', { class: 'tt' }, h('h3', { text: c.title }), h('p', { text: r.documentName || '' })),
            h('button', { class: 'sv-btn', on: { click: () => { state.sel = null; render(); } }, text: t('panel.side.close') })),
          h('div', { class: 'sv-drawer-body' }, dBody));
      }
    }

    app.appendChild(h('div', { class: 'sv-shell' }, top, meta, h('div', { class: 'sv-body' }, gridWrap, drawer)));
  }

  init();
})();
